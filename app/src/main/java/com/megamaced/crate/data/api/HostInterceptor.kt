package com.megamaced.crate.data.api

import com.megamaced.crate.data.auth.SessionSignals
import com.megamaced.crate.data.auth.SessionSnapshot
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Retrofit needs a static base URL at construction time, so the client is
 * pointed at [PlaceholderHost.HOST] and every outgoing request matching that
 * host is rewritten to the user's real Nextcloud instance by
 * [HostInterceptor]. Image URLs (Coil → third-party CDNs) and any other
 * absolute URLs pass through unchanged.
 */
object PlaceholderHost {
    const val HOST = "placeholder.invalid"
    const val BASE_URL = "https://$HOST/"

    fun urlPath(path: String): String = "$BASE_URL${path.trimStart('/')}"
}

/**
 * Also the first interceptor, so the one place a request reads the session:
 * it tags the request with a [SessionSnapshot], and everything after it
 * (credentials, the Files app account, what the answer reports) uses that.
 * A session that changes while the request is on its way can't mix with it.
 */
@Singleton
class HostInterceptor
    @Inject
    constructor(
        private val session: SessionSignals,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val snapshot = session.snapshot()
            val request = original.newBuilder().tag(SessionSnapshot::class.java, snapshot)
            val target = snapshot.account?.host?.toHttpUrlOrNull()
            if (original.url.host == PlaceholderHost.HOST && target != null) {
                // Carry the stored host's base path across too. Nextcloud can be
                // served from a subdirectory (https://example.com/nextcloud), which
                // the login flow returns verbatim in `server`; dropping it here
                // would send every API call to the domain root instead.
                val basePath = target.encodedPath.trimEnd('/')
                request.url(
                    original.url
                        .newBuilder()
                        .scheme(target.scheme)
                        .host(target.host)
                        .port(target.port)
                        .encodedPath(basePath + original.url.encodedPath)
                        .build(),
                )
            }
            return chain.proceed(request.build())
        }
    }
