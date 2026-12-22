package com.lognara.client.data

import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LognaraApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: LognaraApi
    private lateinit var session: DeviceSession
    private val cipher = TestResponseCipher()
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = LognaraApi(OkHttpClient.Builder().build())
        session = DeviceSession(server.url("/").toString().trimEnd('/'), "lgd_test", "device-1", "alice")
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun unauthorizedResponseCallsCommonHandler() = runBlocking {
        server.enqueue(MockResponse.Builder().code(401).body("""{"error":"unauthorized"}""").build())
        var loggedOut = false
        api.onUnauthorized = { loggedOut = true }

        val failure = runCatching { api.authenticated(session, "GET", DeviceApiRoutes.ME) }.exceptionOrNull()

        assertTrue(failure is ApiException.Unauthorized)
        assertTrue(loggedOut)
        assertEquals("Bearer lgd_test", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun redirectsAreRejectedWithoutFollowingThem() = runBlocking {
        server.enqueue(MockResponse.Builder().code(302).setHeader("Location", "/api/me").build())

        val failure = runCatching { api.authenticated(session, "GET", DeviceApiRoutes.ME) }.exceptionOrNull()

        assertTrue(failure is ApiException.Redirect)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun chunkedResponseIsLimitedEvenWithoutContentLength() = runBlocking {
        server.enqueue(MockResponse.Builder().chunkedBody("x".repeat(4 * 1024 * 1024 + 1), 16 * 1024).build())

        val failure = runCatching { api.authenticated(session, "GET", DeviceApiRoutes.INFRASTRUCTURE) }.exceptionOrNull()

        assertEquals(ApiException.TooLarge, failure)
    }

    @Test
    fun authResponseRetainsOneMebibyteLimit() = runBlocking {
        server.enqueue(MockResponse.Builder().body("x".repeat(1024 * 1024 + 1)).build())

        val failure = runCatching { api.getMe(session) }.exceptionOrNull()

        assertEquals(ApiException.TooLarge, failure)
    }

    @Test
    fun readReturnsLastSuccessfulResponseWhenNetworkDisappears() = runBlocking {
        val directory = temporaryFolder.newFolder()
        api = LognaraApi(responseCache = DeviceResponseCache(directory, cipher))
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())

        val online = api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        val offlineApi = LognaraApi(unreachableClient(), DeviceResponseCache(directory, cipher))
        offlineApi.activateSession(session)

        assertEquals(online, offlineApi.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES))
        assertEquals(session, offlineApi.unreachableSession.value)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rollingWindowRetainsOriginalRequestAndMatchesOnlyTheSameFiltersAndDuration() = runBlocking {
        val directory = temporaryFolder.newFolder()
        api = LognaraApi(responseCache = DeviceResponseCache(directory, cipher))
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"total":42}""").build())
        val initial = logQuery("2026-01-01T00:00:00Z", "2026-01-01T01:00:00Z")
        val latest = logQuery("2026-01-02T00:00:00Z", "2026-01-02T01:00:00Z")
        val online = api.authenticatedJsonWithRequest<JsonObject>(session, "POST", DeviceApiRoutes.SUMMARY, initial)
        val offlineApi = LognaraApi(unreachableClient(), DeviceResponseCache(directory, cipher))
        offlineApi.activateSession(session)

        val cached = offlineApi.authenticatedJsonWithRequest<JsonObject>(session, "POST", DeviceApiRoutes.SUMMARY, latest)
        assertEquals(online.value, cached.value)
        assertEquals(initial, cached.requestBody)
        assertEquals(online.snapshot.copy(fromCache = true), cached.snapshot)
        assertEquals("2026-01-01T00:00:00Z", cached.snapshot.from)
        assertEquals("2026-01-01T01:00:00Z", cached.snapshot.to)
        val differentQueries = listOf(
            logQuery("2026-01-02T00:00:00Z", "2026-01-02T02:00:00Z"),
            logQuery("2026-01-02T00:00:00Z", "2026-01-02T01:00:00Z", "other"),
        )
        for (query in differentQueries) {
            val result = runCatching {
                offlineApi.authenticatedJsonWithRequest<JsonObject>(session, "POST", DeviceApiRoutes.SUMMARY, query)
            }
            assertTrue(result.exceptionOrNull() is ApiException.Offline)
        }
    }

    @Test
    fun unrelatedSessionAndSignedOutSessionCannotReadOrRepopulateCache() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val cache = DeviceResponseCache(directory, cipher)
        val offlineApi = LognaraApi(unreachableClient(), cache)
        api = LognaraApi(responseCache = cache)
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)

        val other = session.copy(token = "lgd_other")
        assertTrue(runCatching {
            offlineApi.authenticatedJson<MetricFavoritesResponse>(other, "GET", DeviceApiRoutes.FAVORITES)
        }.exceptionOrNull() is ApiException.Offline)

        api.activateSession(null)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun unauthorizedAndTlsErrorsDoNotReturnCachedData() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val cache = DeviceResponseCache(directory, cipher)
        api = LognaraApi(responseCache = cache)
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        val tlsApi = LognaraApi(
            OkHttpClient.Builder().addInterceptor { throw SSLHandshakeException("Untrusted Dock") }.build(),
            cache,
        )
        assertTrue(runCatching {
            tlsApi.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        }.exceptionOrNull() is SSLHandshakeException)

        var unauthorized = false
        api.onUnauthorized = { unauthorized = true }
        server.enqueue(MockResponse.Builder().code(401).build())
        assertEquals(ApiException.Unauthorized, runCatching {
            api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        }.exceptionOrNull())
        assertTrue(unauthorized)
    }

    @Test
    fun corruptSnapshotAndOfflineMutationAreHandledAsCacheMisses() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val cache = DeviceResponseCache(directory, cipher)
        api = LognaraApi(responseCache = cache)
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        server.enqueue(MockResponse.Builder().body("""{"ok":true}""").build())
        api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        val resolve = DeviceApiRoutes.issueResolve("issue")
        api.authenticatedJson<JsonObject>(session, "POST", resolve)
        directory.listFiles().orEmpty().single().writeText("broken")

        val offlineApi = LognaraApi(unreachableClient(), cache)
        assertTrue(runCatching {
            offlineApi.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        }.exceptionOrNull() is ApiException.Offline)
        assertTrue(runCatching {
            offlineApi.authenticatedJson<JsonObject>(session, "POST", resolve)
        }.exceptionOrNull() is ApiException.Offline)
    }

    @Test
    fun serverErrorIsNotReplacedWithSnapshot() = runBlocking {
        val cache = DeviceResponseCache(temporaryFolder.newFolder(), cipher)
        api = LognaraApi(responseCache = cache)
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)

        server.enqueue(MockResponse.Builder().code(503).body("""{"error":"core_unavailable"}""").build())
        val failure = runCatching {
            api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        }.exceptionOrNull()

        assertEquals(ApiException.Server(503, "core_unavailable"), failure)
    }

    @Test
    fun responseRequestedBeforeSignOutIsNotStoredForTheNextSession() = runBlocking {
        val directory = temporaryFolder.newFolder()
        api = LognaraApi(responseCache = DeviceResponseCache(directory, cipher))
        api.activateSession(session)
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").headersDelay(500, TimeUnit.MILLISECONDS).build())
        val request = launch(Dispatchers.IO) {
            api.authenticatedJson<MetricFavoritesResponse>(session, "GET", DeviceApiRoutes.FAVORITES)
        }
        withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) }
        api.activateSession(null)
        api.activateSession(session)
        request.join()

        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    private fun unreachableClient() = OkHttpClient.Builder()
        .addInterceptor { throw UnknownHostException("Dock is unreachable") }
        .build()

    private fun logQuery(from: String, to: String, service: String = "worker"): JsonObject =
        apiJson.decodeFromString("""{"from":"$from","to":"$to","filters":{"service":["$service"]}}""")

    @Test
    fun cancellingCoroutineCancelsTheOkHttpCall() = runBlocking {
        server.enqueue(MockResponse.Builder().body("{\"ok\":true}").bodyDelay(10, TimeUnit.SECONDS).build())
        val request = launch { api.authenticated(session, "GET", DeviceApiRoutes.ME) }

        val observed = withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) }
        assertNotNull(observed)
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
    }
}
