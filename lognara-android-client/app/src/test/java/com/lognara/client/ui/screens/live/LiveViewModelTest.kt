package com.lognara.client.ui.screens.live

import com.lognara.client.data.DeviceResponseCache
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.LogEvent
import com.lognara.client.data.LogLevel
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.SearchResponse
import com.lognara.client.data.TestResponseCipher
import com.lognara.client.data.apiJson
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class LiveViewModelTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val main = newSingleThreadContext("main")
    private val server = MockWebServer()
    private val start = Instant.now().minusSeconds(60)
    private val streams = AtomicInteger()
    private val searches = AtomicInteger()

    @Volatile
    private var searchStatus = 200

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                // Первый поток обрывается сразу после событий, следующие остаются открытыми.
                "/api/logs/stream" -> if (streams.incrementAndGet() == 1) {
                    stream(listOf(event(1), event(2))).build()
                } else {
                    // Хвост комментария задерживается, поэтому поток остаётся открытым.
                    stream(listOf(event(2), event(6)), tail = ":".repeat(2_000)).throttleBody(1_000, 30, TimeUnit.SECONDS).build()
                }
                "/api/me" -> MockResponse.Builder().body("""{"username":"alice","passkeys":0}""").build()
                "/api/logs/search" -> {
                    searches.incrementAndGet()
                    MockResponse.Builder().code(searchStatus)
                        .body(apiJson.encodeToString(SearchResponse(listOf(5, 4, 3, 2, 1).map(::event), null, Instant.now().toString())))
                        .build()
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        Dispatchers.resetMain()
        main.close()
    }

    @Test
    fun brokenStreamRestoresMissedEventsInOrderWithoutCachingThem() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val viewModel = viewModel(directory)
        withContext(Dispatchers.Main) { viewModel.start() }

        val restored = viewModel.await { !it.restoringGap && it.events.size == 6 }

        assertEquals((6 downTo 1).map { "event-$it" }, restored.events.map { it.id })
        assertFalse(restored.gapIncomplete)
        assertEquals(1, searches.get())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        withContext(Dispatchers.Main) { viewModel.stop() }
    }

    @Test
    fun failedRestoreIsReportedAndRepeatedAfterReturningToTheScreen() = runBlocking {
        searchStatus = 503
        val viewModel = viewModel(temporaryFolder.newFolder())
        withContext(Dispatchers.Main) { viewModel.start() }
        val failed = viewModel.await { it.gapIncomplete }
        assertFalse(failed.restoringGap)

        searchStatus = 200
        withContext(Dispatchers.Main) {
            viewModel.stop()
            viewModel.start()
        }
        val restored = viewModel.await { !it.gapIncomplete && !it.restoringGap && it.events.size == 6 }
        assertEquals((6 downTo 1).map { "event-$it" }, restored.events.map { it.id })

        // Уход с целого потока пропуском не считается.
        withContext(Dispatchers.Main) {
            viewModel.stop()
            viewModel.start()
        }
        viewModel.await { it.status == LiveStatus.Connected }
        assertEquals(2, searches.get())
        withContext(Dispatchers.Main) { viewModel.stop() }
    }

    private suspend fun viewModel(directory: java.io.File): LiveViewModel {
        val session = DeviceSession(server.url("/").toString().trimEnd('/'), "lgd_test", "device-1", "alice")
        val api = LognaraApi(OkHttpClient(), DeviceResponseCache(directory, TestResponseCipher()))
        api.activateSession(session)
        return withContext(Dispatchers.Main) { LiveViewModel(api, session) }
    }

    private suspend fun LiveViewModel.await(predicate: (LiveUiState) -> Boolean): LiveUiState =
        withTimeout(15_000) { state.first(predicate) }

    private fun stream(events: List<LogEvent>, tail: String = "") = MockResponse.Builder()
        .addHeader("Content-Type", "text/event-stream")
        .body("event: logs\ndata: ${apiJson.encodeToString(events)}\n\n$tail")

    private fun event(index: Int) = LogEvent(
        id = "event-$index",
        timestamp = start.plusSeconds(index.toLong()).toString(),
        ingested_at = start.toString(),
        server = "node",
        backend = "http",
        service = "api",
        level = LogLevel.INFO,
        message = "message $index",
    )
}
