package com.megamaced.crate.data.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

class OcsConverterFactoryTest {
    private lateinit var server: MockWebServer
    private lateinit var api: CrateApiService

    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()

        val retrofit =
            Retrofit
                .Builder()
                .baseUrl(server.url("/"))
                .addConverterFactory(OcsConverterFactory(json))
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()
        api = retrofit.create(CrateApiService::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getMe unwraps OCS envelope and parses MeDto`() =
        runTest {
            val body =
                """
                {
                    "ocs": {
                        "meta": {"status": "ok", "statuscode": 200, "message": "OK"},
                        "data": {
                            "userId": "alice",
                            "displayName": "Alice",
                            "avatarUrl": "/avatar/alice/64",
                            "hasDiscogsToken": true,
                            "marketCurrency": "GBP",
                            "autoFetchMarketRates": false,
                            "autoEnrichOnClick": true,
                            "autoEnrichOnImport": true
                        }
                    }
                }
                """.trimIndent()
            server.enqueue(MockResponse().setBody(body).setResponseCode(200))

            val me = api.getMe()

            assertEquals("alice", me.userId)
            assertEquals("Alice", me.displayName)
            assertEquals("GBP", me.marketCurrency)
            assertTrue(me.hasDiscogsToken)
            assertTrue(me.autoEnrichOnClick)

            val request = server.takeRequest()
            assertEquals("/ocs/v2.php/apps/crate/api/v1/me", request.path)
        }

    @Test
    fun `getCurrencies unwraps envelope around primitive list`() =
        runTest {
            val body =
                """
                {
                    "ocs": {
                        "meta": {"status": "ok", "statuscode": 200, "message": "OK"},
                        "data": ["GBP","USD","EUR"]
                    }
                }
                """.trimIndent()
            server.enqueue(MockResponse().setBody(body).setResponseCode(200))

            val currencies = api.getCurrencies()

            assertEquals(listOf("GBP", "USD", "EUR"), currencies)
        }

    @Test
    fun `getMedia parses paginated response`() =
        runTest {
            val body =
                """
                {
                    "ocs": {
                        "meta": {"status": "ok", "statuscode": 200},
                        "data": {
                            "items": [
                                {
                                    "id": 42,
                                    "title": "OK Computer",
                                    "artist": "Radiohead",
                                    "format": "LP",
                                    "year": 1997,
                                    "status": "owned",
                                    "category": "music"
                                }
                            ],
                            "total": 1,
                            "limit": 50,
                            "offset": 0
                        }
                    }
                }
                """.trimIndent()
            server.enqueue(MockResponse().setBody(body).setResponseCode(200))

            val page = api.getMedia(category = "music")

            assertEquals(1, page.total)
            assertEquals(50, page.limit)
            assertEquals(1, page.items.size)
            assertEquals("OK Computer", page.items[0].title)
            assertEquals("Radiohead", page.items[0].artist)
        }

    @Test
    fun `a failure envelope over HTTP 200 reports its own status, not a contract mismatch`() =
        runTest {
            // `data: []` doesn't fit MeDto; the failure the envelope states is
            // what matters (crate-android#102).
            val body = """{"ocs":{"meta":{"status":"failure","statuscode":998,"message":"Invalid query"},"data":[]}}"""
            server.enqueue(MockResponse().setBody(body).setResponseCode(200))

            try {
                api.getMe()
                fail("expected an OcsException")
            } catch (e: OcsException) {
                assertEquals(998, e.statusCode)
            }

            server.enqueue(MockResponse().setBody(body).setResponseCode(200))
            assertEquals(ApiResult.HttpError(CRATE_UNAVAILABLE_CODE, null), apiCall { api.getMe() })
        }

    @Test
    fun `a success envelope whose data doesn't fit is still a contract mismatch`() =
        runTest {
            val body = """{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":[]}}"""
            server.enqueue(MockResponse().setBody(body).setResponseCode(200))

            assertEquals(ApiResult.HttpError(MALFORMED_RESPONSE_CODE, null), apiCall { api.getMe() })
        }
}
