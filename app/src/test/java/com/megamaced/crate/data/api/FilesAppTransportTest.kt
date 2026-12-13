package com.megamaced.crate.data.api

import com.megamaced.crate.data.auth.SessionSignals
import com.megamaced.crate.data.auth.SessionSnapshot
import com.megamaced.crate.data.auth.StoredAccount
import com.megamaced.crate.data.auth.TokenStore
import com.megamaced.crate.di.NetworkModule
import com.megamaced.crate.testing.FakeFilesAppClient
import com.megamaced.crate.testing.InMemorySharedPreferences
import com.megamaced.crate.testing.filesAccount
import com.megamaced.crate.testing.filesAppAnswer
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FilesAppTransportTest {
    private val server = MockWebServer().apply { start() }
    private val tokenStore = TokenStore { InMemorySharedPreferences() }
    private val session = RecordingSessionSignals(tokenStore)
    private val files = FakeFilesAppClient()

    // The app's own wiring: Host → Auth → (debug logging) → Files app.
    private val client: OkHttpClient =
        NetworkModule.provideOkHttpClient(
            NetworkModule.provideDispatcher(),
            HostInterceptor(session),
            AuthInterceptor(session),
            FilesAppInterceptor(files),
        )
    private val retrofit = NetworkModule.provideRetrofit(client, NetworkModule.provideJson())
    private val api = retrofit.create(CrateApiService::class.java)
    private val binary = retrofit.create(CrateBinaryService::class.java)

    private val filesAccount = filesAccount()
    private val meUrl = "${filesAccount.host}/ocs/v2.php/apps/crate/api/v1/me"
    private val mediaUrl = "${filesAccount.host}/ocs/v2.php/apps/crate/api/v1/media"

    @After
    fun tearDown() {
        server.shutdown()
    }

    // --- Routing ---

    @Test
    fun `a Files-app session's API requests go to the Files app, never the network`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = { filesAppAnswer(ME_BODY, "Content-Type" to "application/json; charset=utf-8") }

            val result = apiCall { api.getMe() }

            assertEquals("alice", (result as ApiResult.Success).value.userId)
            val (account, request) = files.requests.single()
            assertEquals(filesAccount, account)
            assertEquals("GET", request.method)
            // Below the account's base URL, which includes its subdirectory.
            assertEquals("/ocs/v2.php/apps/crate/api/v1/me", request.path)
            assertEquals(listOf("application/json"), request.headers["Accept"])
            // The Files app signs the request and adds OCS-APIRequest itself.
            assertTrue(request.headers.keys.none { it.equals("Authorization", true) || it.equals("OCS-APIRequest", true) })
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a request outside a Files-app account's base URL goes to the network without credentials`() =
        runBlocking {
            tokenStore.save(filesAccount.copy(host = server.url("/nextcloud").toString()))
            repeat(2) { server.enqueue(MockResponse().setBody("cover")) }

            // A third-party cover image (whose path happens to be under the
            // base path), a sibling path, and a path that only starts with the
            // base path's name.
            val elsewhere = MockWebServer().apply { start() }
            elsewhere.enqueue(MockResponse().setBody("cover"))
            try {
                fetch(elsewhere.url("/nextcloud/covers/1.jpg").toString())
                assertNull(elsewhere.arrived().getHeader("Authorization"))
            } finally {
                elsewhere.shutdown()
            }
            fetch(server.url("/other/1.jpg").toString())
            fetch(server.url("/nextcloudish/1.jpg").toString())
            repeat(2) { assertNull(server.arrived().getHeader("Authorization")) }

            // Under the base path, it's the Files app's again.
            fetch(server.url("/nextcloud/apps/crate/artwork/3").toString())
            assertEquals(
                "/apps/crate/artwork/3",
                files.requests
                    .single()
                    .second.path,
            )
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `an app-password session goes to the network with its credentials, not to the Files app`() =
        runBlocking {
            tokenStore.save(StoredAccount.AppPassword(server.url("/").toString().trimEnd('/'), "alice", "app-pass"))
            server.enqueue(MockResponse().setBody(ME_BODY))

            val result = apiCall { api.getMe() }

            assertTrue(result is ApiResult.Success)
            val request = server.arrived()
            assertEquals("Basic " + "alice:app-pass".encodeUtf8().base64(), request.getHeader("Authorization"))
            assertEquals("true", request.getHeader("OCS-APIRequest"))
            assertTrue(files.requests.isEmpty())
        }

    @Test
    fun `a path is below a base URL only on the same origin, under the base path`() {
        val base = "https://cloud.example.com/nextcloud".toHttpUrl()
        assertEquals("/ocs/v2.php/x", "https://cloud.example.com/nextcloud/ocs/v2.php/x".toHttpUrl().pathBelow(base))
        assertEquals("/a%20b", "https://cloud.example.com/nextcloud/a%20b".toHttpUrl().pathBelow(base))
        assertNull("https://cloud.example.com/nextcloudish/x".toHttpUrl().pathBelow(base))
        assertNull("https://cloud.example.com/x".toHttpUrl().pathBelow(base))
        assertNull("http://cloud.example.com/nextcloud/x".toHttpUrl().pathBelow(base))
        assertNull("https://cloud.example.com:8443/nextcloud/x".toHttpUrl().pathBelow(base))
        assertNull("https://other.example.com/nextcloud/x".toHttpUrl().pathBelow(base))

        val root = "https://cloud.example.com/".toHttpUrl()
        assertEquals("/ocs/v2.php/x", "https://cloud.example.com/ocs/v2.php/x".toHttpUrl().pathBelow(root))
    }

    // --- Request conversion ---

    @Test
    fun `credentials and connection headers are dropped, the rest kept`() {
        val request =
            Request
                .Builder()
                .url("https://cloud.example.com/ocs/v2.php/apps/crate/api/v1/media?status=owned&q=a%20b&status=wanted")
                .header("Authorization", "Basic c2VjcmV0")
                .header("ocs-apirequest", "true")
                .header("Host", "cloud.example.com")
                .header("Content-Length", "2")
                .header("Accept-Encoding", "gzip")
                .header("Accept", "application/json")
                .header("X-Requested-With", "Crate")
                .build()

        val converted = request.toFilesAppRequest("/ocs/v2.php/apps/crate/api/v1/media")

        assertEquals(
            mapOf("Accept" to listOf("application/json"), "X-Requested-With" to listOf("Crate")),
            converted.headers,
        )
        assertEquals(listOf("status" to "owned", "q" to "a b", "status" to "wanted"), converted.query)
        assertNull(converted.body)
    }

    @Test
    fun `JSON and form bodies go as text, with their content type`() {
        val json =
            post("""{"token":"t"}""".toRequestBody("application/json; charset=utf-8".toMediaType()))
                .toFilesAppRequest("/x")
        assertEquals("""{"token":"t"}""", (json.body as FilesAppBody.Text).value)
        assertEquals(listOf("application/json; charset=utf-8"), json.headers["Content-Type"])

        val form =
            post(
                FormBody
                    .Builder()
                    .add("a", "1")
                    .add("b", "x y")
                    .build(),
            ).toFilesAppRequest("/x")
        assertEquals("a=1&b=x+y", (form.body as FilesAppBody.Text).value)
        assertEquals(listOf("application/x-www-form-urlencoded"), form.headers["Content-Type"])

        // Retrofit's body for a POST without one.
        val empty = post(ByteArray(0).toRequestBody()).toFilesAppRequest("/x")
        assertEquals("", (empty.body as FilesAppBody.Text).value)
    }

    @Test
    fun `a multipart upload goes as bytes, with its boundary`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = { filesAppAnswer("") }
            val image = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x7F)

            binary.uploadArtwork(
                3,
                MultipartBody.Part.createFormData("file", "a.jpg", image.toRequestBody("image/jpeg".toMediaType())),
            )

            val request = files.requests.single().second
            assertEquals("POST", request.method)
            assertEquals("/apps/crate/artwork/3", request.path)
            val contentType = request.headers.getValue("Content-Type").single()
            assertTrue(contentType, contentType.startsWith("multipart/form-data; boundary="))
            val body = (request.body as FilesAppBody.Bytes).value
            val boundary = contentType.substringAfter("boundary=")
            assertTrue(String(body, Charsets.ISO_8859_1).contains("--$boundary"))
            // The image's bytes arrive intact, not decoded as text.
            assertTrue(body.toList().windowed(image.size).any { it == image.toList() })
        }

    // --- Response mapping ---

    @Test
    fun `an answer keeps its headers and streams its body`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = { filesAppAnswer("jpeg bytes", "Content-Type" to "image/jpeg", "ETag" to "\"1\"") }

            val response = client.newCall(Request.Builder().url("${filesAccount.host}/apps/crate/artwork/3").build()).execute()

            response.use {
                assertEquals(200, it.code)
                assertEquals("\"1\"", it.header("ETag"))
                assertEquals("image/jpeg", it.body.contentType().toString())
                assertArrayEquals("jpeg bytes".toByteArray(), it.body.bytes())
            }
        }

    @Test
    fun `the server's error passes through with its OCS body`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = { throw FilesAppHttpException(404, NO_SUCH_ROUTE_BODY) }

            assertEquals(ApiResult.HttpError(CRATE_UNAVAILABLE_CODE, null), apiCall { api.getMe() })

            files.answer = { throw FilesAppHttpException(400, """{"ocs":{"meta":{"statuscode":400},"data":{"error":"No title"}}}""") }
            assertEquals(ApiResult.HttpError(400, "No title"), apiCall { api.getMe() })
            assertTrue(session.unauthorised.isEmpty())
        }

    @Test
    fun `a 401 from the Crate API through the Files app ends the session it was made for`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = { throw FilesAppHttpException(401, null) }

            assertEquals(ApiResult.Unauthorised, apiCall { api.getMe() })
            assertEquals(listOf(SessionSnapshot(filesAccount, EPOCH, GRANT)), session.unauthorised)

            // Not from an image, which a proxy in front can answer 401 for.
            session.unauthorised.clear()
            client.newCall(Request.Builder().url("${filesAccount.host}/apps/crate/artwork/3").build()).execute().close()
            assertTrue(session.unauthorised.isEmpty())
        }

    @Test
    fun `each Files-app problem reaches the session and reads as its own error`() =
        runBlocking {
            tokenStore.save(filesAccount)
            val expected =
                mapOf(
                    FilesAppProblem.NotResponding to ApiResult.HttpError(FILES_APP_NOT_RESPONDING_CODE, null),
                    FilesAppProblem.Outdated to ApiResult.HttpError(FILES_APP_OUTDATED_CODE, null),
                    FilesAppProblem.NotInstalled to ApiResult.Unauthorised,
                    FilesAppProblem.AccountMissing to ApiResult.Unauthorised,
                    FilesAppProblem.AccessRevoked to ApiResult.Unauthorised,
                )
            for ((problem, result) in expected) {
                files.answer = { throw FilesAppException(problem) }
                assertEquals(problem.name, result, apiCall { api.getMe() })
            }
            assertEquals(expected.keys.map { SessionSnapshot(filesAccount, EPOCH, GRANT) to it }, session.problems)

            // A failure on the way is the network's.
            files.answer = { throw IOException("Connection reset") }
            assertEquals(ApiResult.NetworkError, apiCall { api.getMe() })
            assertEquals(expected.size, session.problems.size)
        }

    // --- The session a request belongs to ---

    @Test
    fun `a request reads the session once, and reports what it read`() =
        runBlocking {
            tokenStore.save(filesAccount)
            files.answer = {
                // The session moves on while the Files app carries the request.
                session.epoch = EPOCH + 1
                tokenStore.save(StoredAccount.AppPassword(filesAccount.host, "bob", "app-pass"))
                throw FilesAppHttpException(401, null)
            }

            assertEquals(ApiResult.Unauthorised, apiCall { api.getMe() })

            assertEquals(1, session.snapshots.get())
            assertEquals(filesAccount, files.requests.single().first)
            assertEquals(listOf(SessionSnapshot(filesAccount, EPOCH, GRANT)), session.unauthorised)
        }

    @Test
    fun `a mutation cancelled while queued never reaches the Files app`() {
        tokenStore.save(filesAccount)
        val carrying = CountDownLatch(1)
        val release = CountDownLatch(1)
        files.answer = { request ->
            if (request.method == "GET") {
                carrying.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            filesAppAnswer(ME_BODY)
        }
        val oneAtATime = client.newBuilder().dispatcher(Dispatcher().apply { maxRequests = 1 }).build()

        val busy = oneAtATime.newCall(Request.Builder().url(meUrl).build()).enqueued()
        assertTrue(carrying.await(5, TimeUnit.SECONDS))
        val bodyReads = AtomicInteger()
        val mutationCall = oneAtATime.newCall(
            Request
                .Builder()
                .url(mediaUrl)
                .post(WatchedBody { bodyReads.incrementAndGet() })
                .build(),
        )
        val mutation = mutationCall.enqueued()
        mutationCall.cancel()
        release.countDown()

        assertTrue(mutation.get(5, TimeUnit.SECONDS) is IOException)
        assertTrue(busy.get(5, TimeUnit.SECONDS) is Response)
        assertEquals(listOf("GET"), files.requests.map { it.second.method })
        // Not even read for it.
        assertEquals(0, bodyReads.get())
        assertTrue(session.problems.isEmpty())
    }

    @Test
    fun `a call cancelled while its body is read never reaches the Files app`() {
        tokenStore.save(filesAccount)
        lateinit var call: Call
        call = client.newCall(
            Request
                .Builder()
                .url(mediaUrl)
                .post(WatchedBody { call.cancel() })
                .build(),
        )

        assertThrows(IOException::class.java) { call.execute() }

        assertTrue(files.requests.isEmpty())
    }

    @Test
    fun `the Files app client sees the call cancelled`() {
        tokenStore.save(filesAccount)
        lateinit var call: Call
        val seen = CopyOnWriteArrayList<Boolean>()
        files.answer = {
            seen += files.isCanceled()
            call.cancel()
            seen += files.isCanceled()
            filesAppAnswer(ME_BODY)
        }
        call = client.newCall(Request.Builder().url(meUrl).build())

        runCatching { call.execute().close() }

        assertEquals(listOf(false, true), seen)
    }

    @Test
    fun `a cancelled call reports nothing about the session`() {
        tokenStore.save(filesAccount)
        lateinit var call: Call
        val answers =
            listOf<() -> Nothing>(
                { throw FilesAppException(FilesAppProblem.AccessRevoked) },
                { throw FilesAppHttpException(401, null) },
            )
        for (answer in answers) {
            files.answer = {
                call.cancel()
                answer()
            }
            call = client.newCall(Request.Builder().url(meUrl).build())
            runCatching { call.execute().close() }
        }

        assertEquals(2, files.requests.size)
        assertTrue(session.problems.isEmpty())
        assertTrue(session.unauthorised.isEmpty())
    }

    @Test
    fun `only the Crate API under the account's base URL can end the session with a 401`() =
        runBlocking {
            val base = server.url("/nextcloud").toString().trimEnd('/')
            repeat(5) { server.enqueue(MockResponse().setResponseCode(401)) }

            // A Login Flow session, whose requests go to the network.
            tokenStore.save(StoredAccount.AppPassword(base, "alice", "app-pass"))
            // Another app beside Nextcloud on the same origin, and another
            // path under it that merely contains the API's.
            fetch(server.url("/other/ocs/v2.php/apps/crate/api/v1/me").toString())
            fetch(server.url("/nextcloud/apps/x/ocs/v2.php/apps/crate/api/v1/me").toString())
            assertTrue(session.unauthorised.isEmpty())
            fetch(server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me").toString())
            assertEquals(1, session.unauthorised.size)

            // A Files-app session: the app beside Nextcloud is on the network.
            session.unauthorised.clear()
            tokenStore.save(filesAccount.copy(host = base))
            fetch(server.url("/other/ocs/v2.php/apps/crate/api/v1/me").toString())
            assertTrue(session.unauthorised.isEmpty())
            files.answer = { throw FilesAppHttpException(401, null) }
            fetch(server.url("/nextcloud/apps/x/ocs/v2.php/apps/crate/api/v1/me").toString())
            assertTrue(session.unauthorised.isEmpty())
            fetch(server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me").toString())
            assertEquals(1, session.unauthorised.size)
            assertEquals(4, server.requestCount)
        }

    @Test
    fun `a 401 from a page a Crate API request was redirected to doesn't end the session`() =
        runBlocking {
            val base = server.url("/nextcloud").toString().trimEnd('/')
            tokenStore.save(StoredAccount.AppPassword(base, "alice", "app-pass"))
            // A proxy in front of Nextcloud sends the request to its own sign-in page.
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/login"))
            server.enqueue(MockResponse().setResponseCode(401))

            fetch(server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me").toString())

            assertEquals(2, server.requestCount)
            assertTrue(session.unauthorised.isEmpty())
        }

    @Test
    fun `a 401 from the Crate API after a redirect within it ends the session`() =
        runBlocking {
            val base = server.url("/nextcloud").toString().trimEnd('/')
            tokenStore.save(StoredAccount.AppPassword(base, "alice", "app-pass"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/nextcloud/ocs/v2.php/apps/crate/api/v1/me/"))
            server.enqueue(MockResponse().setResponseCode(401))

            fetch(server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me").toString())

            // Both hops carried the session's credentials.
            val credentials = Credentials.basic("alice", "app-pass")
            assertEquals(credentials, server.arrived().getHeader("Authorization"))
            assertEquals(credentials, server.arrived().getHeader("Authorization"))
            assertEquals(1, session.unauthorised.size)
        }

    @Test
    fun `a 401 from the Crate API to a redirect that lost the credentials, or began elsewhere, doesn't end the session`() =
        runBlocking {
            val base = server.url("/nextcloud").toString().trimEnd('/')
            val api = server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me")
            val otherHost = MockWebServer().apply { start() }
            try {
                tokenStore.save(StoredAccount.AppPassword(base, "alice", "app-pass"))
                // Out to another origin and back: the credentials stay behind.
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", otherHost.url("/bounce")))
                otherHost.enqueue(MockResponse().setResponseCode(302).setHeader("Location", api))
                server.enqueue(MockResponse().setResponseCode(401))
                fetch(api.toString())
                server.arrived()
                assertNull(server.arrived().getHeader("Authorization"))

                // Artwork on the same origin, which the session signs, sent on to the API.
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", api))
                server.enqueue(MockResponse().setResponseCode(401))
                fetch(server.url("/nextcloud/apps/crate/artwork/3").toString())

                assertTrue(session.unauthorised.isEmpty())
            } finally {
                otherHost.shutdown()
            }
        }

    @Test
    fun `a 401 to a request redirected into the Crate API from elsewhere doesn't end the session`() =
        runBlocking {
            val base = server.url("/nextcloud").toString().trimEnd('/')
            val coverHost = MockWebServer().apply { start() }
            try {
                for (account in listOf(StoredAccount.AppPassword(base, "alice", "app-pass"), filesAccount.copy(host = base))) {
                    tokenStore.save(account)
                    coverHost.enqueue(
                        MockResponse().setResponseCode(302).setHeader("Location", server.url("/nextcloud/ocs/v2.php/apps/crate/api/v1/me")),
                    )
                    server.enqueue(MockResponse().setResponseCode(401))

                    fetch(coverHost.url("/cover.jpg").toString())

                    // It reached the API without the session's credentials.
                    assertNull(account.toString(), server.arrived().getHeader("Authorization"))
                }
                assertTrue(session.unauthorised.isEmpty())
                assertTrue(files.requests.isEmpty())
            } finally {
                coverHost.shutdown()
            }
        }

    /** Enqueues this call; completes with its response or its failure. */
    private fun Call.enqueued(): CompletableFuture<Any> {
        val outcome = CompletableFuture<Any>()
        enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    outcome.complete(e)
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    response.close()
                    outcome.complete(response)
                }
            },
        )
        return outcome
    }

    /** The next request [this] received; fails rather than waits for one that went elsewhere. */
    private fun MockWebServer.arrived(): RecordedRequest =
        takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("No request reached ${url("/")}")

    private fun fetch(url: String) {
        client.newCall(Request.Builder().url(url).build()).execute().close()
    }

    private fun post(body: okhttp3.RequestBody) =
        Request
            .Builder()
            .url("https://cloud.example.com/x")
            .post(body)
            .build()

    private companion object {
        const val ME_BODY = """{"ocs":{"meta":{"statuscode":200},"data":{"userId":"alice","displayName":"Alice"}}}"""
        const val NO_SUCH_ROUTE_BODY =
            """{"ocs":{"meta":{"status":"failure","statuscode":998,"message":"Invalid query, please check the syntax."},"data":[]}}"""
    }
}

/** A JSON body that runs [onRead] whenever it is read. */
private class WatchedBody(
    private val onRead: () -> Unit,
) : RequestBody() {
    override fun contentType() = "application/json".toMediaType()

    override fun writeTo(sink: BufferedSink) {
        onRead()
        sink.writeUtf8("{}")
    }
}

private const val EPOCH = 7
private const val GRANT = 3

/** The session in [tokenStore], recording the snapshots taken of it and what requests reported. */
class RecordingSessionSignals(
    private val tokenStore: TokenStore,
) : SessionSignals {
    val snapshots = AtomicInteger()
    val unauthorised = CopyOnWriteArrayList<SessionSnapshot>()
    val problems = CopyOnWriteArrayList<Pair<SessionSnapshot, FilesAppProblem>>()

    @Volatile var epoch = EPOCH

    override fun snapshot(): SessionSnapshot {
        snapshots.incrementAndGet()
        return SessionSnapshot(tokenStore.getAccount(), epoch, GRANT)
    }

    override fun onUnauthorised(session: SessionSnapshot) {
        unauthorised += session
    }

    override fun onFilesAppProblem(
        session: SessionSnapshot,
        problem: FilesAppProblem,
    ) {
        problems += session to problem
    }
}
