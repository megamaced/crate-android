package com.megamaced.crate.data.api

import com.megamaced.crate.data.auth.SessionSnapshot
import com.megamaced.crate.data.auth.StoredAccount
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject

/** A request for the Nextcloud Files app to carry to the server. */
class FilesAppRequest(
    val method: String,
    /** Encoded path below the account's base URL, starting with "/". */
    val path: String,
    /** Decoded query parameters, in order. */
    val query: List<Pair<String, String>>,
    val headers: Map<String, List<String>>,
    val body: FilesAppBody?,
)

sealed interface FilesAppBody {
    class Text(
        val value: String,
    ) : FilesAppBody

    class Bytes(
        val value: ByteArray,
    ) : FilesAppBody
}

/** A 2xx answer. The status itself isn't passed on. */
class FilesAppResponse(
    val headers: List<Pair<String, String>>,
    val body: InputStream,
)

/**
 * The Nextcloud Files app, which carries a Files-app session's requests with
 * its own credentials for the account. [SsoFilesAppClient] in the app.
 */
interface FilesAppClient {
    /**
     * Carries [request] for [account], and only with a grant that is for it:
     * the same server, user and Files app. Blocking. [isCanceled] is looked
     * at until the Files app has the request, which can't be taken back.
     *
     * @throws FilesAppHttpException when the server answered outside 2xx
     * @throws FilesAppException when the Files app couldn't carry the request,
     * or this app holds no usable grant for [account]
     * @throws IOException when it failed on the way to the server, or was
     * cancelled before the Files app had it
     */
    fun execute(
        account: StoredAccount.FilesApp,
        request: FilesAppRequest,
        isCanceled: () -> Boolean,
    ): FilesAppResponse

    /** Whether this app holds a grant for [account] it can use: the same server, user and Files app. */
    fun holdsGrantFor(account: StoredAccount.FilesApp): Boolean

    /** Disconnects from the Files app and drops every token it granted this app. */
    fun forget()

    /** Drops the token the Files app granted this app for [account]'s name, and any connection made with it. */
    fun forget(account: StoredAccount.FilesApp)
}

/** Why the Files app couldn't carry a request. */
enum class FilesAppProblem {
    /** No Nextcloud Files app is installed. */
    NotInstalled,

    /** The Files app no longer has the account. */
    AccountMissing,

    /**
     * The Files app no longer accepts this app's grant for the account: it
     * was reinstalled or its data cleared, or the user declined access.
     */
    AccessRevoked,

    /** The Files app didn't connect in time, often because of battery restrictions. */
    NotResponding,

    /** The Files app is too old to carry the request. */
    Outdated,
}

/** A request the Files app couldn't carry, for a reason of its own rather than the network's. */
class FilesAppException(
    val problem: FilesAppProblem,
    cause: Throwable? = null,
) : IOException("Nextcloud Files couldn't carry the request: $problem", cause)

/** The server's answer outside 2xx, as the Files app passes it on. */
class FilesAppHttpException(
    val statusCode: Int,
    val body: String?,
) : IOException("HTTP $statusCode")

/**
 * Hands a Files-app session's requests to the Nextcloud Files app instead of
 * the network. It must be the last application interceptor: it answers the
 * requests it takes itself.
 *
 * The session is the one the request carries as its [SessionSnapshot] tag.
 * Only requests under its account's base URL are taken (same scheme, host and
 * port, and a path below the base). Anything else, a third-party cover image
 * included, goes on to the network as usual, and so does everything when the
 * session isn't a Files-app one.
 */
class FilesAppInterceptor
    @Inject
    constructor(
        private val client: FilesAppClient,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val account =
                request.tag(SessionSnapshot::class.java)?.account as? StoredAccount.FilesApp
                    ?: return chain.proceed(request)
            val base = account.host.toHttpUrlOrNull() ?: return chain.proceed(request)
            val path = request.url.pathBelow(base) ?: return chain.proceed(request)

            // OkHttp runs a queued call's application interceptors once it
            // gets a slot, even if the call was cancelled meanwhile: only the
            // network stage notices, and this one never reaches it. Nothing
            // can stop the Files app once it has the request, so look before
            // the body is read, again before handing it over, and let the
            // client look as late as it can.
            chain.throwIfCanceled()
            val filesAppRequest = request.toFilesAppRequest(path)
            chain.throwIfCanceled()
            val call = chain.call()
            val response =
                try {
                    client.execute(account, filesAppRequest, call::isCanceled)
                } catch (e: FilesAppHttpException) {
                    return request.answer(e.statusCode, Headers.headersOf(), (e.body ?: "").toResponseBody())
                }
            // A call cancelled while the Files app carried it only drops the answer.
            if (chain.call().isCanceled()) {
                response.body.close()
                throw IOException("Canceled")
            }
            val headers =
                Headers
                    .Builder()
                    .apply {
                        // A header OkHttp won't hold is dropped rather than thrown:
                        // nothing may escape an interceptor on OkHttp's threads.
                        response.headers.forEach { (name, value) -> runCatching { addUnsafeNonAscii(name, value) } }
                    }.build()
            val body = response.body
                .source()
                .buffer()
                .asResponseBody(headers["Content-Type"]?.toMediaTypeOrNull())
            return request.answer(HTTP_OK, headers, body)
        }

        private fun Request.answer(
            code: Int,
            headers: Headers,
            body: ResponseBody,
        ): Response =
            Response
                .Builder()
                .request(this)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .headers(headers)
                .body(body)
                .build()

        private companion object {
            const val HTTP_OK = 200
        }
    }

/**
 * This URL's encoded path below [base], starting with "/", or null when it
 * isn't under [base]: another origin, or a path outside the base path.
 */
internal fun HttpUrl.pathBelow(base: HttpUrl): String? {
    if (scheme != base.scheme || host != base.host || port != base.port) return null
    val basePath = base.encodedPath.trimEnd('/')
    return when {
        basePath.isEmpty() -> encodedPath
        encodedPath == basePath -> "/"
        encodedPath.startsWith("$basePath/") -> encodedPath.removePrefix(basePath)
        else -> null
    }
}

/**
 * This request as the Files app takes it. The Files app signs it and adds
 * `OCS-APIRequest` itself, refusing a request that already has one, so
 * credentials and that header are dropped, along with the headers that only
 * make sense on this app's own connection.
 */
internal fun Request.toFilesAppRequest(path: String): FilesAppRequest {
    val headers = linkedMapOf<String, MutableList<String>>()
    for ((name, value) in this.headers) {
        if (DROPPED_HEADERS.any { it.equals(name, ignoreCase = true) }) continue
        headers.getOrPut(name) { mutableListOf() } += value
    }
    // OkHttp sends a body's type as a header only once on the network.
    val contentType = body?.contentType()
    if (contentType != null && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
        headers["Content-Type"] = mutableListOf(contentType.toString())
    }
    return FilesAppRequest(
        method = method,
        path = path,
        query = (0 until url.querySize).map { url.queryParameterName(it) to (url.queryParameterValue(it) ?: "") },
        headers = headers,
        body = body?.let { body ->
            val buffer = Buffer().also(body::writeTo)
            if (contentType.isText()) {
                FilesAppBody.Text(buffer.readString(contentType?.charset() ?: Charsets.UTF_8))
            } else {
                FilesAppBody.Bytes(buffer.readByteArray())
            }
        },
    )
}

private fun Interceptor.Chain.throwIfCanceled() {
    if (call().isCanceled()) throw IOException("Canceled")
}

private val DROPPED_HEADERS = listOf("Authorization", "OCS-APIRequest", "Host", "Content-Length", "Accept-Encoding")

/** True for a body the Files app can take as a string: none declared, or a textual type. */
private fun MediaType?.isText(): Boolean =
    this == null ||
        type == "text" ||
        subtype in setOf("json", "xml", "x-www-form-urlencoded") ||
        subtype.endsWith("+json") ||
        subtype.endsWith("+xml")
