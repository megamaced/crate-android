package com.megamaced.crate.data.api

import com.megamaced.crate.data.auth.SessionSignals
import com.megamaced.crate.data.auth.SessionSnapshot
import com.megamaced.crate.data.auth.StoredAccount
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Attaches Nextcloud Basic Auth and OCS headers to requests addressed to the
 * user's Nextcloud instance, and reports to the session what their answers
 * say about it. Runs after [HostInterceptor], so by this point any placeholder
 * URL has already been rewritten to the user's host.
 *
 * Only an app-password session has credentials to attach. A Files-app
 * session's requests are signed by the Nextcloud Files app, which
 * [FilesAppInterceptor] hands them to further down the chain.
 *
 * Requests bound for any other host — third-party image URLs (Discogs, TMDB,
 * RAWG, ComicVine, Open Library) that Coil fetches directly through the
 * shared client — pass through unauthenticated so the user's credentials do
 * not leak to external services.
 */
@Singleton
class AuthInterceptor
    @Inject
    constructor(
        private val session: SessionSignals,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            // The session as the request found it when it started (see
            // HostInterceptor). A 401 can arrive long after the user has
            // signed out and back in, or after the Files app granted access
            // again, and acting on it then would sign the *next* session out
            // and wipe its database.
            val snapshot = original.tag(SessionSnapshot::class.java)
            val account = snapshot?.account
            // Match the full origin (scheme + host + port), not just the
            // hostname — the credential is bound to a specific origin, so the
            // header should never ride along to the same host on a different
            // scheme/port. HostInterceptor has already rewritten API requests
            // to exactly this origin by the time we run.
            val target = account?.host?.toHttpUrlOrNull()
            val isUserHost =
                target != null &&
                    original.url.host == target.host &&
                    original.url.port == target.port &&
                    original.url.scheme == target.scheme

            val request = if (account != null && isUserHost) {
                val builder = original
                    .newBuilder()
                    .header("OCS-APIRequest", "true")
                if (account is StoredAccount.AppPassword) {
                    val basic = "${account.loginName}:${account.appPassword}"
                        .encodeUtf8()
                        .base64()
                    builder.header("Authorization", "Basic $basic")
                }
                // OCS endpoints reply with XML by default; ask for JSON
                // explicitly. Skip for binary endpoints (artwork, export)
                // and for any caller that already set an Accept header
                // (e.g. Coil → image/*).
                if (original.url.encodedPath.contains("/ocs/v2.php/") &&
                    original.header("Accept") == null
                ) {
                    builder.header("Accept", "application/json")
                }
                builder.build()
            } else {
                original
            }

            // A cancelled call's outcome says nothing about the session: it
            // was cancelled because the session changed, or by its caller.
            val response =
                try {
                    chain.proceed(request)
                } catch (e: FilesAppException) {
                    if (snapshot != null && !chain.call().isCanceled()) session.onFilesAppProblem(snapshot, e.problem)
                    throw e
                }

            // Only a 401 from the Crate API itself, to a request this session
            // signed, proves the credentials are gone: a request made to the
            // API's own path under the account's base URL, answered on that
            // path, and still carrying exactly the credentials this session set
            // (none, for the Files app, which signs requests itself) after any
            // redirect. Coil fetches artwork and photos through this
            // same client, and a reverse proxy, WAF or SSO layer in front of
            // Nextcloud can answer 401 on unrelated paths, including other apps
            // on the same origin beside a Nextcloud in a subdirectory, or send
            // a redirect to its own sign-in page. OkHttp drops the credentials
            // on a redirect to another origin and doesn't add them back. Treating
            // any of those as terminal would sign the user out and wipe the
            // offline cache spuriously.
            val authorization = request.header("Authorization")
            val finalRequest = response.request
            if (snapshot != null &&
                response.code == 401 &&
                target != null &&
                original.url.pathBelow(target)?.startsWith(CRATE_API_PATH) == true &&
                finalRequest.url.pathBelow(target)?.startsWith(CRATE_API_PATH) == true &&
                finalRequest.header("Authorization") == authorization &&
                !chain.call().isCanceled()
            ) {
                session.onUnauthorised(snapshot)
            }

            return response
        }

        private companion object {
            const val CRATE_API_PATH = "/" + CrateApiService.API_BASE
        }
    }
