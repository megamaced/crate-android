package com.megamaced.crate.data.auth

import com.megamaced.crate.R
import com.megamaced.crate.data.api.FilesAppClient
import com.megamaced.crate.data.api.FilesAppException
import com.megamaced.crate.data.api.FilesAppInterceptor
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.data.api.OCS_NO_SUCH_ROUTE
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import timber.log.Timber
import java.io.IOException
import java.security.cert.CertificateException
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
data class LoginFlowInitResponse(
    val poll: PollEndpoint,
    val login: String,
)

@Serializable
data class PollEndpoint(
    val token: String,
    val endpoint: String,
)

@Serializable
data class LoginFlowResult(
    val server: String,
    val loginName: String,
    val appPassword: String,
)

sealed interface LoginFlowStatus {
    data class Success(
        val result: LoginFlowResult,
    ) : LoginFlowStatus

    data class Error(
        val reason: UiText,
    ) : LoginFlowStatus
}

/** Whether the Crate app answers on the server a sign-in just completed against. */
enum class CrateAvailability {
    Available,
    Missing,
    Unknown,
}

/** What signing in with an account picked from the Nextcloud Files app would meet. */
internal sealed interface FilesAccountCheck {
    /** Crate answered for the account. */
    data object Usable : FilesAccountCheck

    /** The server couldn't be asked; a sign-in doesn't wait for it. */
    data object Inconclusive : FilesAccountCheck

    data class Refused(
        val reason: UiText,
    ) : FilesAccountCheck
}

@Singleton
class NextcloudLoginFlow
    @Inject
    constructor(
        private val filesAppClient: FilesAppClient,
    ) {
        // Redirects are followed by hand (executeWithinOrigin), never by
        // OkHttp: a 307 or 308 re-sends the POST body, and the poll's body is
        // the flow token, which can be exchanged once for an app password.
        private val client =
            OkHttpClient
                .Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

        // For the Files-app account check: requests the Files app carries.
        private val viaFilesApp by lazy {
            client
                .newBuilder()
                .addInterceptor(FilesAppInterceptor(filesAppClient))
                .build()
        }

        private val json = Json { ignoreUnknownKeys = true }

        fun initiate(host: String): Result<LoginFlowInitResponse> {
            val url = "${host.trimEnd('/')}/index.php/login/v2"
            val origin = url.toHttpUrlOrNull()
                ?: return Result.failure(LoginFlowException(UiText.Res(R.string.login_error_invalid_address)))
            val request = Request
                .Builder()
                .url(url)
                .post(FormBody.Builder().build())
                .header("User-Agent", USER_AGENT)
                .build()

            return try {
                // use{}: only a consumed body closes itself, so an unsuccessful
                // response left unread holds its connection until the pool
                // evicts it. The poll below repeats this up to 60 times.
                val body = executeWithinOrigin(request, origin).use { response ->
                    if (!response.isSuccessful) {
                        return Result.failure(
                            LoginFlowException(
                                UiText.Res(R.string.login_error_server_returned, listOf(response.code)),
                            ),
                        )
                    }
                    response.body?.string()
                } ?: return Result.failure(LoginFlowException(UiText.Res(R.string.login_error_empty_response)))
                val initResponse = json.decodeFromString<LoginFlowInitResponse>(body)
                // Both URLs come from the response body, so a hostile or
                // compromised server could point them at an origin the user
                // never typed — relaying the flow token to a third party, or
                // steering the browser somewhere else entirely. Neither is
                // used unless it belongs to the origin we just POSTed to.
                if (!isSameOrigin(origin, initResponse.poll.endpoint) ||
                    !isSameOrigin(origin, initResponse.login)
                ) {
                    return Result.failure(
                        LoginFlowException(UiText.Res(R.string.login_error_foreign_login_url)),
                    )
                }
                Result.success(initResponse)
            } catch (e: ForeignRedirectException) {
                Timber.w(e, "Login flow initiation redirected off its origin")
                Result.failure(LoginFlowException(UiText.Res(R.string.login_error_foreign_login_url), e))
            } catch (e: Exception) {
                Timber.e(e, "Login flow initiation failed")
                Result.failure(LoginFlowException(connectFailureReason(e), e))
            }
        }

        /**
         * Polls until the browser half of the flow completes. [expectedOrigin]
         * is the address the user typed; the returned credentials are refused
         * unless the `server` they are scoped to is that same origin, so a
         * server cannot hand back an app password bound to somewhere else.
         */
        suspend fun poll(
            endpoint: String,
            token: String,
            expectedOrigin: String,
        ): LoginFlowStatus {
            val origin = expectedOrigin.toHttpUrlOrNull()
                ?: return LoginFlowStatus.Error(UiText.Res(R.string.login_error_invalid_address))
            if (!isSameOrigin(origin, endpoint)) {
                return LoginFlowStatus.Error(UiText.Res(R.string.login_error_foreign_login_url))
            }
            val body = FormBody
                .Builder()
                .add("token", token)
                .build()
            val request = Request
                .Builder()
                .url(endpoint)
                .post(body)
                .header("User-Agent", USER_AGENT)
                .build()

            repeat(MAX_POLL_ATTEMPTS) {
                try {
                    // Every attempt is closed, including the 404 that means
                    // "not authorised yet" — the normal case, and the one that
                    // repeats. Leaking those exhausts connections and file
                    // descriptors over a single login.
                    executeWithinOrigin(request, origin).use { response ->
                        when (response.code) {
                            200 -> {
                                val responseBody = response.body?.string()
                                    ?: return LoginFlowStatus.Error(UiText.Res(R.string.login_error_empty_response))
                                val result = json.decodeFromString<LoginFlowResult>(responseBody)
                                // The app password is about to be bound to whatever
                                // `server` says. Refuse an origin the user never
                                // typed: otherwise a hostile server can point the
                                // whole session — every later API call, with the
                                // Basic header attached — somewhere else.
                                if (!isSameOrigin(origin, result.server)) {
                                    return LoginFlowStatus.Error(
                                        UiText.Res(R.string.login_error_foreign_credentials),
                                    )
                                }
                                return LoginFlowStatus.Success(result)
                            }

                            404 -> {
                                // Not yet authorized, keep polling
                            }

                            else -> {
                                return LoginFlowStatus.Error(
                                    UiText.Res(R.string.login_error_server_returned, listOf(response.code)),
                                )
                            }
                        }
                    }
                } catch (e: ForeignRedirectException) {
                    // Refused before anything was sent there; asking again
                    // would only be redirected again.
                    Timber.w(e, "Poll redirected off its origin")
                    return LoginFlowStatus.Error(UiText.Res(R.string.login_error_foreign_login_url))
                } catch (e: Exception) {
                    Timber.w(e, "Poll attempt failed")
                }
                delay(POLL_INTERVAL_MS)
            }
            return LoginFlowStatus.Error(UiText.Res(R.string.login_error_timed_out))
        }

        /**
         * Why the credentials the flow returned should not be kept, or null
         * when the sign-in can go ahead. Crate for Android is only a client:
         * on a server without the Crate app, every screen would fail. Such a
         * sign-in is refused up front, and the app password it minted is
         * revoked so it doesn't linger on the server. Main-safe: the requests
         * run on OkHttp's threads. Cancelling stops the check, but once the
         * revocation has started it runs to its own deadline, so leaving the
         * login screen can't strand the app password.
         */
        suspend fun refusalFor(result: LoginFlowResult): UiText? {
            if (checkCrate(result) != CrateAvailability.Missing) return null
            withContext(NonCancellable) { revokeAppPassword(result) }
            // withContext doesn't check for cancellation on its way out when
            // it stays on the same dispatcher: a sign-in cancelled during the
            // revocation stops here rather than acting on the refusal.
            currentCoroutineContext().ensureActive()
            return UiText.Res(R.string.login_error_crate_missing)
        }

        /**
         * Whether Crate answers for the account the flow just signed in.
         * Nextcloud replies to a route no app provides with OCS status
         * [OCS_NO_SUCH_ROUTE] (over HTTP 404 on v2, but the body is what
         * counts), and that reply to Crate's lightweight `me` endpoint is
         * [CrateAvailability.Missing]. Anything that isn't a clear answer (no
         * connection, a timeout, a redirect, a 401 or 5xx, a body that isn't
         * OCS) is [CrateAvailability.Unknown], so a flaky network never blocks
         * a sign-in. The API layer still names a missing Crate later
         * ([com.megamaced.crate.data.api.CRATE_UNAVAILABLE_CODE]).
         */
        internal suspend fun checkCrate(result: LoginFlowResult): CrateAvailability {
            val request = ocsRequest(result, CRATE_ME_PATH)
                ?.get()
                ?.build()
                ?: return CrateAvailability.Unknown
            return try {
                client.newCall(request).awaitWithinDeadline { response ->
                    when {
                        // A redirect's body belongs to whatever sent it, not
                        // to Crate's route, so it can't say Crate is missing.
                        response.isRedirect -> CrateAvailability.Unknown

                        ocsStatusCode(response.body.string()) == OCS_NO_SUCH_ROUTE -> CrateAvailability.Missing

                        response.isSuccessful -> CrateAvailability.Available

                        else -> CrateAvailability.Unknown
                    }
                } ?: CrateAvailability.Unknown.also { Timber.w("Crate availability check timed out") }
            } catch (e: IOException) {
                Timber.w(e, "Crate availability check failed")
                CrateAvailability.Unknown
            }
        }

        /**
         * Why an account picked from the Nextcloud Files app should not be
         * signed in, or null when it can be (see [checkFilesAccount]).
         * Main-safe, like [refusalFor].
         */
        suspend fun refusalFor(account: StoredAccount.FilesApp): UiText? =
            (checkFilesAccount(account) as? FilesAccountCheck.Refused)?.reason

        /**
         * Whether [account] can sign in: over HTTPS only, and with Crate's
         * `me` endpoint, asked through the Files app as the account, giving a
         * valid OCS answer. Nothing less shows that the Files app's grant
         * works and that Crate is there: anything in front of the server can
         * answer 2xx, a proxy's sign-in page included. What the server or the
         * Files app refuses is [FilesAccountCheck.Refused]. Only a check that
         * couldn't be made (the Files app not responding, no network, a 5xx
         * from the server, the deadline passing) is
         * [FilesAccountCheck.Inconclusive], which doesn't hold up the sign-in.
         */
        internal suspend fun checkFilesAccount(account: StoredAccount.FilesApp): FilesAccountCheck {
            val url = "${account.host.trimEnd('/')}$CRATE_ME_PATH".toHttpUrlOrNull()
            if (url?.isHttps != true) return FilesAccountCheck.Refused(UiText.Res(R.string.login_error_files_account_not_https))
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .tag(SessionSnapshot::class.java, SessionSnapshot.beforeSignIn(account))
                    .build()
            return try {
                viaFilesApp.newCall(request).awaitWithinDeadline { response ->
                    filesAccountCheck(response.code, response.body.string())
                } ?: FilesAccountCheck.Inconclusive.also { Timber.w("Files account check timed out") }
            } catch (e: FilesAppException) {
                Timber.w(e, "Files account check refused")
                when (e.problem) {
                    FilesAppProblem.NotResponding -> {
                        FilesAccountCheck.Inconclusive
                    }

                    FilesAppProblem.Outdated -> {
                        FilesAccountCheck.Refused(UiText.Res(R.string.error_files_app_outdated))
                    }

                    FilesAppProblem.NotInstalled,
                    FilesAppProblem.AccountMissing,
                    FilesAppProblem.AccessRevoked,
                    -> {
                        FilesAccountCheck.Refused(UiText.Res(R.string.login_error_files_access_refused))
                    }
                }
            } catch (e: IOException) {
                Timber.w(e, "Files account check failed")
                FilesAccountCheck.Inconclusive
            }
        }

        private fun filesAccountCheck(
            code: Int,
            body: String,
        ): FilesAccountCheck {
            val status = ocsStatusCode(body)
            return when {
                code in HTTP_SUCCESS && status in OCS_SUCCESS -> {
                    FilesAccountCheck.Usable
                }

                status == OCS_NO_SUCH_ROUTE -> {
                    FilesAccountCheck.Refused(UiText.Res(R.string.login_error_crate_missing))
                }

                code == HTTP_UNAUTHORIZED -> {
                    FilesAccountCheck.Refused(UiText.Res(R.string.login_error_files_account_unauthorised))
                }

                // Nextcloud Files doesn't follow redirects; Login Flow sign-in does.
                code in HTTP_REDIRECT -> {
                    FilesAccountCheck.Refused(UiText.Res(R.string.login_error_files_redirected))
                }

                // Down for maintenance, or failing: no answer about the account.
                code in HTTP_SERVER_ERROR -> {
                    FilesAccountCheck.Inconclusive
                }

                code in HTTP_SUCCESS -> {
                    FilesAccountCheck.Refused(UiText.Res(R.string.error_unexpected_response))
                }

                else -> {
                    FilesAccountCheck.Refused(UiText.Res(R.string.login_error_server_returned, listOf(code)))
                }
            }
        }

        /**
         * Deletes the app password in [result] from the server, best effort.
         * Redirects aren't followed: one would turn the DELETE into a GET that
         * can "succeed" without revoking anything, so it counts as a failure,
         * as does a reply without an OCS success status (an OCS failure inside
         * an HTTP 200, or a page that isn't OCS at all). A failure is only
         * logged: the user can still remove the app password under Security in
         * their Nextcloud settings.
         */
        internal suspend fun revokeAppPassword(result: LoginFlowResult) {
            val request = ocsRequest(result, "/ocs/v2.php/core/apppassword")
                ?.delete()
                ?.build()
                ?: return
            try {
                val revoked =
                    client.newCall(request).awaitWithinDeadline { response ->
                        val status = ocsStatusCode(response.body.string())
                        val ok = response.isSuccessful && status != null && status in 200..299
                        if (!ok) Timber.w("App password revocation returned HTTP %d, OCS %s", response.code, status)
                        ok
                    }
                if (revoked == null) Timber.w("App password revocation timed out")
            } catch (e: IOException) {
                Timber.w(e, "App password revocation failed")
            }
        }

        /**
         * Runs this call on OkHttp's threads and hands the response to [read]
         * there, giving the whole exchange [CHECK_TIMEOUT_SECONDS]. These calls
         * run while the login screen waits, and a blocking execute() can
         * outlast OkHttp's own call timeout (a DNS lookup isn't interruptible),
         * so the deadline is the coroutine's: when it passes, or the caller is
         * cancelled, the call is cancelled and nothing waits on it. Null when
         * the deadline passed; a failed exchange, or anything [read] throws,
         * surfaces as an IOException.
         */
        private suspend fun <T : Any> Call.awaitWithinDeadline(read: (Response) -> T): T? =
            withTimeoutOrNull(CHECK_TIMEOUT_SECONDS * 1_000) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { cancel() }
                    enqueue(
                        object : Callback {
                            override fun onFailure(
                                call: Call,
                                e: IOException,
                            ) {
                                continuation.resumeWithException(e)
                            }

                            override fun onResponse(
                                call: Call,
                                response: Response,
                            ) {
                                // Nothing may escape this callback: OkHttp
                                // rethrows on its own thread, which would
                                // crash the app. A body that can't be read
                                // (Okio can throw unchecked exceptions on a
                                // corrupt gzip stream) is a failed exchange.
                                val value =
                                    try {
                                        response.use(read)
                                    } catch (e: Exception) {
                                        continuation.resumeWithException(e as? IOException ?: IOException(e))
                                        return
                                    }
                                continuation.resume(value)
                            }
                        },
                    )
                }
            }

        /**
         * An OCS request to [path] under the server in [result], with its
         * credentials attached the way AuthInterceptor attaches them for the
         * signed-in session. Null when that server address doesn't parse.
         */
        private fun ocsRequest(
            result: LoginFlowResult,
            path: String,
        ): Request.Builder? {
            val url = "${result.server.trimEnd('/')}$path".toHttpUrlOrNull() ?: return null
            val basic = "${result.loginName}:${result.appPassword}".encodeUtf8().base64()
            return Request
                .Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Authorization", "Basic $basic")
                .header("OCS-APIRequest", "true")
                .header("Accept", "application/json")
        }

        private fun ocsStatusCode(body: String?): Int? =
            body?.let {
                runCatching {
                    val meta = json
                        .parseToJsonElement(it)
                        .jsonObject["ocs"]
                        ?.jsonObject
                        ?.get("meta") as? JsonObject
                    (meta?.get("statuscode") as? JsonPrimitive)?.intOrNull
                }.getOrNull()
            }

        /**
         * Executes [request], following a redirect only while it stays on
         * [origin]: same scheme, host and port, checked before the next request
         * is made. A 307 or 308 keeps the method and body — the poll's body is
         * the flow token — so a redirect elsewhere is refused rather than
         * followed; a 301, 302 or 303 continues as a GET without a body, as
         * OkHttp itself would.
         *
         * @throws ForeignRedirectException when a redirect leaves [origin]
         */
        private fun executeWithinOrigin(
            request: Request,
            origin: HttpUrl,
        ): Response {
            var current = request
            repeat(MAX_REDIRECTS + 1) {
                val response = client.newCall(current).execute()
                if (!response.isRedirect) return response
                val target = response.header("Location")?.let { current.url.resolve(it) }
                val code = response.code
                response.close()
                if (target == null || !isSameOrigin(origin, target.toString())) {
                    throw ForeignRedirectException(current.url.redact(), target?.redact())
                }
                current =
                    if (code == HTTP_TEMPORARY_REDIRECT || code == HTTP_PERMANENT_REDIRECT) {
                        current.newBuilder().url(target).build()
                    } else {
                        current
                            .newBuilder()
                            .url(target)
                            .get()
                            .build()
                    }
            }
            throw IOException("Too many redirects from ${request.url.redact()}")
        }

        /**
         * True when [candidate] parses and shares [expected]'s scheme, host and
         * port. Path is deliberately not compared — a subdirectory install
         * returns its own base path in these URLs.
         */
        private fun isSameOrigin(
            expected: HttpUrl,
            candidate: String,
        ): Boolean {
            val url = candidate.toHttpUrlOrNull() ?: return false
            return url.scheme == expected.scheme &&
                url.host == expected.host &&
                url.port == expected.port
        }

        companion object {
            private const val USER_AGENT = "Crate Android"
            private const val POLL_INTERVAL_MS = 5_000L
            private const val MAX_POLL_ATTEMPTS = 60 // 5 minutes total
            private const val MAX_REDIRECTS = 5
            private const val HTTP_TEMPORARY_REDIRECT = 307
            private const val HTTP_PERMANENT_REDIRECT = 308
            private const val CHECK_TIMEOUT_SECONDS = 10L
            private const val CRATE_ME_PATH = "/ocs/v2.php/apps/crate/api/v1/me"
            private const val HTTP_UNAUTHORIZED = 401
            private val HTTP_SUCCESS = 200..299
            private val HTTP_REDIRECT = 300..399
            private val HTTP_SERVER_ERROR = 500..599

            // OCS v1 and v2 success codes.
            private val OCS_SUCCESS = setOf(100, 200)
        }
    }

/** A login request redirected off the origin the user typed; nothing was sent there. */
class ForeignRedirectException(
    from: String,
    to: String?,
) : IOException("Redirect from $from to ${to ?: "an unreadable location"} leaves the login origin")

/**
 * What the login screen says when the server can't be reached. Certificate
 * failures get their own wording: the raw exception text ("Trust anchor for
 * certification path not found") doesn't tell a self-hosted user that the
 * fix is their certificate, or installing it on the device.
 *
 * An untrusted chain surfaces as an [SSLHandshakeException] caused by a
 * [CertificateException]; other handshake failures (no shared protocol or
 * cipher) keep the generic message. A trusted certificate that doesn't name
 * the host is OkHttp's [SSLPeerUnverifiedException], which a self-signed
 * certificate for an IP address hits when the IP is only in its CN.
 */
internal fun connectFailureReason(e: Exception): UiText =
    when {
        e is SSLPeerUnverifiedException -> {
            UiText.Res(R.string.login_error_certificate_hostname)
        }

        e is SSLHandshakeException &&
            generateSequence<Throwable>(e) { it.cause }.any { it is CertificateException } -> {
            UiText.Res(R.string.login_error_untrusted_certificate)
        }

        else -> {
            UiText.Res(R.string.login_error_connect_failed, listOf(e.message.toString()))
        }
    }

/**
 * A login attempt that could not complete. [reason] is what the login screen
 * shows: the flow runs without a Context, so it names the wording rather than
 * spelling it out.
 */
class LoginFlowException(
    val reason: UiText,
    cause: Throwable? = null,
) : Exception(cause)
