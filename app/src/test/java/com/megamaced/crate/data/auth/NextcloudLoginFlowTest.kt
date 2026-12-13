package com.megamaced.crate.data.auth

import com.megamaced.crate.R
import com.megamaced.crate.testing.unimplemented
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class NextcloudLoginFlowTest {
    private lateinit var server: MockWebServer
    private lateinit var loginFlow: NextcloudLoginFlow

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        loginFlow = NextcloudLoginFlow(unimplemented())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun origin() = server.url("/").toString()

    @Test
    fun `initiate returns login URL and poll endpoint on success`() {
        val pollUrl = server.url("/login/v2/poll")
        val flowUrl = server.url("/login/v2/flow")
        val responseBody =
            """
            {
                "poll": {
                    "token": "test-token-123",
                    "endpoint": "$pollUrl"
                },
                "login": "$flowUrl"
            }
            """.trimIndent()

        server.enqueue(MockResponse().setBody(responseBody).setResponseCode(200))

        val result = loginFlow.initiate(origin())

        assertTrue(result.isSuccess)
        val initResponse = result.getOrThrow()
        assertEquals("test-token-123", initResponse.poll.token)
        assertTrue(initResponse.login.contains("/login/v2/flow"))
    }

    @Test
    fun `initiate returns failure on server error`() {
        server.enqueue(MockResponse().setResponseCode(500))

        val result = loginFlow.initiate(origin())

        assertTrue(result.isFailure)
    }

    @Test
    fun `initiate rejects a poll endpoint on a different origin`() {
        val responseBody =
            """
            {
                "poll": {
                    "token": "test-token-123",
                    "endpoint": "https://attacker.example/poll"
                },
                "login": "${server.url("/login/v2/flow")}"
            }
            """.trimIndent()

        server.enqueue(MockResponse().setBody(responseBody).setResponseCode(200))

        val result = loginFlow.initiate(origin())

        assertTrue(result.isFailure)
        assertEquals(
            UiText.Res(R.string.login_error_foreign_login_url),
            (result.exceptionOrNull() as LoginFlowException).reason,
        )
    }

    @Test
    fun `initiate rejects a login URL on a different origin`() {
        val responseBody =
            """
            {
                "poll": {
                    "token": "test-token-123",
                    "endpoint": "${server.url("/login/v2/poll")}"
                },
                "login": "https://attacker.example/flow"
            }
            """.trimIndent()

        server.enqueue(MockResponse().setBody(responseBody).setResponseCode(200))

        val result = loginFlow.initiate(origin())

        assertTrue(result.isFailure)
    }

    @Test
    fun `poll returns Success when server responds with credentials`() =
        runTest {
            val responseBody =
                """
                {
                    "server": "${origin().trimEnd('/')}",
                    "loginName": "testuser",
                    "appPassword": "secret-app-password"
                }
                """.trimIndent()

            server.enqueue(MockResponse().setBody(responseBody).setResponseCode(200))

            val status = loginFlow.poll(
                endpoint = server.url("/login/v2/poll").toString(),
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Success)
            val success = status as LoginFlowStatus.Success
            assertEquals("testuser", success.result.loginName)
            assertEquals("secret-app-password", success.result.appPassword)
        }

    @Test
    fun `poll returns Success after initial 404 responses`() =
        runTest {
            // First two attempts return 404 (not yet authorised)
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            // Third attempt succeeds
            server.enqueue(
                MockResponse()
                    .setBody(
                        """
                        {
                            "server": "${origin().trimEnd('/')}",
                            "loginName": "user",
                            "appPassword": "pass"
                        }
                        """.trimIndent(),
                    ).setResponseCode(200),
            )

            val status = loginFlow.poll(
                endpoint = server.url("/login/v2/poll").toString(),
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Success)
        }

    @Test
    fun `poll returns Error on unexpected status code`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(403))

            val status = loginFlow.poll(
                endpoint = server.url("/login/v2/poll").toString(),
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Error)
        }

    @Test
    fun `poll rejects credentials scoped to a different server`() =
        runTest {
            val responseBody =
                """
                {
                    "server": "https://attacker.example",
                    "loginName": "testuser",
                    "appPassword": "secret-app-password"
                }
                """.trimIndent()

            server.enqueue(MockResponse().setBody(responseBody).setResponseCode(200))

            val status = loginFlow.poll(
                endpoint = server.url("/login/v2/poll").toString(),
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Error)
            assertEquals(
                UiText.Res(R.string.login_error_foreign_credentials),
                (status as LoginFlowStatus.Error).reason,
            )
        }

    @Test
    fun `an untrusted certificate chain gets the certificate message`() {
        // The shape Conscrypt throws for a self-signed or private-CA server.
        val validator = CertPathValidatorException("Trust anchor for certification path not found.")
        val e = SSLHandshakeException(validator.toString()).apply {
            initCause(CertificateException(validator))
        }

        assertEquals(UiText.Res(R.string.login_error_untrusted_certificate), connectFailureReason(e))
    }

    @Test
    fun `a certificate that doesn't name the host gets the hostname message`() {
        val e = SSLPeerUnverifiedException("Hostname 192.168.1.10 not verified")

        assertEquals(UiText.Res(R.string.login_error_certificate_hostname), connectFailureReason(e))
    }

    @Test
    fun `a handshake failure unrelated to the certificate keeps the generic message`() {
        val e = SSLHandshakeException("Connection closed by peer")

        assertEquals(
            UiText.Res(R.string.login_error_connect_failed, listOf("Connection closed by peer")),
            connectFailureReason(e),
        )
    }

    @Test
    fun `poll refuses an endpoint on a different origin without making a request`() =
        runTest {
            val status = loginFlow.poll(
                endpoint = "https://attacker.example/poll",
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Error)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `poll refuses a 307 to another origin before the token goes there`() = assertForeignPollRedirectRefused(307)

    @Test
    fun `poll refuses a 308 to another origin before the token goes there`() = assertForeignPollRedirectRefused(308)

    private fun assertForeignPollRedirectRefused(code: Int) =
        runTest {
            val elsewhere = MockWebServer()
            elsewhere.start()
            try {
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", elsewhere.url("/steal").toString()))
                elsewhere.enqueue(MockResponse().setResponseCode(403))

                val status = loginFlow.poll(
                    endpoint = server.url("/login/v2/poll").toString(),
                    token = "review-only-token",
                    expectedOrigin = origin(),
                )

                assertEquals(LoginFlowStatus.Error(UiText.Res(R.string.login_error_foreign_login_url)), status)
                assertEquals(1, server.requestCount)
                assertEquals(0, elsewhere.requestCount)
            } finally {
                elsewhere.shutdown()
            }
        }

    @Test
    fun `poll follows a 307 within its own origin with the token`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/index.php/login/v2/poll"))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"server": "${origin().trimEnd('/')}", "loginName": "testuser", "appPassword": "pw"}""",
                ),
            )

            val status = loginFlow.poll(
                endpoint = server.url("/login/v2/poll").toString(),
                token = "test-token",
                expectedOrigin = origin(),
            )

            assertTrue(status is LoginFlowStatus.Success)
            server.takeRequest()
            val followed = server.takeRequest()
            assertEquals("POST", followed.method)
            assertEquals("/index.php/login/v2/poll", followed.path)
            assertEquals("token=test-token", followed.body.readUtf8())
        }

    @Test
    fun `initiate refuses a redirect to another origin`() {
        val elsewhere = MockWebServer()
        elsewhere.start()
        try {
            server.enqueue(MockResponse().setResponseCode(308).setHeader("Location", elsewhere.url("/login/v2").toString()))

            val result = loginFlow.initiate(origin())

            assertTrue(result.isFailure)
            assertEquals(
                UiText.Res(R.string.login_error_foreign_login_url),
                (result.exceptionOrNull() as LoginFlowException).reason,
            )
            assertEquals(0, elsewhere.requestCount)
        } finally {
            elsewhere.shutdown()
        }
    }

    private fun signedIn(at: MockWebServer = server) =
        LoginFlowResult(
            server = at.url("/").toString().trimEnd('/'),
            loginName = "alice",
            appPassword = "app-pass",
        )

    private val expectedAuth = "Basic " + "alice:app-pass".encodeUtf8().base64()

    @Test
    fun `a server where Crate answers lets the sign-in through`() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ocs":{"meta":{"statuscode":200},"data":{}}}"""))

            assertNull(loginFlow.refusalFor(signedIn()))

            val check = server.takeRequest()
            assertEquals("GET", check.method)
            assertEquals("/ocs/v2.php/apps/crate/api/v1/me", check.path)
            assertEquals(expectedAuth, check.getHeader("Authorization"))
            assertEquals("true", check.getHeader("OCS-APIRequest"))
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a server without Crate refuses the sign-in and revokes the new app password`() =
        runBlocking {
            // Nextcloud's reply to a route no app provides: what every Crate
            // call gets on a server without the Crate app (crate-android#102).
            server.enqueue(MockResponse().setResponseCode(404).setBody(NO_SUCH_ROUTE_BODY))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ocs":{"meta":{"statuscode":200},"data":[]}}"""))

            assertEquals(UiText.Res(R.string.login_error_crate_missing), loginFlow.refusalFor(signedIn()))

            server.takeRequest()
            val revoke = server.takeRequest()
            assertEquals("DELETE", revoke.method)
            assertEquals("/ocs/v2.php/core/apppassword", revoke.path)
            assertEquals(expectedAuth, revoke.getHeader("Authorization"))
            assertEquals("true", revoke.getHeader("OCS-APIRequest"))
        }

    @Test
    fun `an answer that isn't clearly 'no Crate' never blocks the sign-in`() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(500))
            assertNull(loginFlow.refusalFor(signedIn()))

            // A 404 that isn't Nextcloud's OCS reply, e.g. from a proxy in front.
            server.enqueue(MockResponse().setResponseCode(404).setBody("<html>Not Found</html>"))
            assertNull(loginFlow.refusalFor(signedIn()))

            // Two checks and nothing revoked.
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `a check that can't connect lets the sign-in through`() =
        runBlocking {
            val gone = MockWebServer()
            gone.start()
            val result = signedIn(gone)
            gone.shutdown()

            assertNull(loginFlow.refusalFor(result))
        }

    @Test
    fun `a no-route reply over HTTP 200 still refuses the sign-in`() =
        runBlocking {
            // OCS v1, or a proxy that rewrites the status: the body is what counts.
            server.enqueue(MockResponse().setResponseCode(200).setBody(NO_SUCH_ROUTE_BODY))
            server.enqueue(MockResponse().setResponseCode(200))

            assertEquals(UiText.Res(R.string.login_error_crate_missing), loginFlow.refusalFor(signedIn()))
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `auth and permission failures on the check never block the sign-in`() =
        runBlocking {
            for (code in listOf(401, 403, 412)) {
                server.enqueue(
                    MockResponse().setResponseCode(code).setBody("""{"ocs":{"meta":{"statuscode":$code},"data":[]}}"""),
                )
                assertNull("HTTP $code", loginFlow.refusalFor(signedIn()))
            }
            // Three checks and nothing revoked.
            assertEquals(3, server.requestCount)
        }

    @Test
    fun `a redirected check is unclear and never blocks the sign-in`() =
        runBlocking {
            val elsewhere = MockWebServer()
            elsewhere.start()
            try {
                elsewhere.enqueue(MockResponse().setResponseCode(404).setBody(NO_SUCH_ROUTE_BODY))
                server.enqueue(
                    MockResponse().setResponseCode(302).setHeader("Location", "/nextcloud/ocs/v2.php/apps/crate/api/v1/me"),
                )
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/me").toString()))

                // Same origin or not, a redirect isn't followed: the
                // credentials go nowhere else, and one deadline bounds the
                // whole check.
                assertNull(loginFlow.refusalFor(signedIn()))
                assertNull(loginFlow.refusalFor(signedIn()))
                assertEquals(2, server.requestCount)
                assertEquals(0, elsewhere.requestCount)
            } finally {
                elsewhere.shutdown()
            }
        }

    @Test
    fun `a redirect carrying a no-route body is still unclear`() =
        runBlocking {
            // The body belongs to whatever answered with the redirect, not to
            // Crate's route.
            server.enqueue(
                MockResponse().setResponseCode(302).setHeader("Location", "/login").setBody(NO_SUCH_ROUTE_BODY),
            )

            assertNull(loginFlow.refusalFor(signedIn()))
            // The check alone: nothing revoked.
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `cancelling the sign-in abandons a check the server never answers`() =
        runBlocking {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val check = async(Dispatchers.Default) { loginFlow.refusalFor(signedIn()) }
            // The check is in flight, and the server won't reply.
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

            // Nothing waits on the stalled call: the deadline works the same
            // way, by cancelling the wait.
            val cancelled = withTimeoutOrNull(2_000) { check.cancelAndJoin() }
            assertNotNull(cancelled)
            assertTrue(check.isCancelled)
        }

    @Test
    fun `cancelling the sign-in doesn't abandon a revocation in flight`() =
        runBlocking {
            val revocationReceived = CountDownLatch(1)
            val releaseReply = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.method == "DELETE") {
                            revocationReceived.countDown()
                            releaseReply.await(5, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"ocs":{"meta":{"statuscode":200},"data":[]}}""")
                        } else {
                            MockResponse().setResponseCode(404).setBody(NO_SUCH_ROUTE_BODY)
                        }
                }
            val actedOnRefusal = AtomicBoolean(false)
            val signIn =
                async(Dispatchers.Default) {
                    loginFlow.refusalFor(signedIn())
                    actedOnRefusal.set(true)
                }
            assertTrue(revocationReceived.await(5, TimeUnit.SECONDS))

            signIn.cancel()
            // The server is holding its reply, so a revocation that runs on
            // can't have finished: the cancelled sign-in still waits for it.
            assertNull(withTimeoutOrNull(300) { signIn.join() })

            releaseReply.countDown()
            assertNotNull(withTimeoutOrNull(5_000) { signIn.join() })
            // Cancelled, the sign-in doesn't go on to act on the refusal.
            assertFalse(actedOnRefusal.get())
        }

    @Test
    fun `a failed revocation still refuses the sign-in`() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(404).setBody(NO_SUCH_ROUTE_BODY))
            server.enqueue(MockResponse().setResponseCode(500))

            assertEquals(UiText.Res(R.string.login_error_crate_missing), loginFlow.refusalFor(signedIn()))
        }

    @Test
    fun `revocation never follows a redirect`() =
        runBlocking {
            // Followed, a 302 would turn the DELETE into a GET that "succeeds"
            // without revoking anything.
            server.enqueue(MockResponse().setResponseCode(404).setBody(NO_SUCH_ROUTE_BODY))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/login"))
            server.enqueue(MockResponse().setResponseCode(200))

            assertEquals(UiText.Res(R.string.login_error_crate_missing), loginFlow.refusalFor(signedIn()))
            assertEquals(2, server.requestCount)
        }

    private companion object {
        const val NO_SUCH_ROUTE_BODY =
            """{"ocs":{"meta":{"status":"failure","statuscode":998,"message":"Invalid query, please check the syntax."},"data":[]}}"""
    }
}
