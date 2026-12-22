package com.lognara.client.ui.screens.logs

import com.lognara.client.data.DeviceResponseCache
import com.lognara.client.data.DeviceResponseSnapshot
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.LogEvent
import com.lognara.client.data.TestResponseCipher
import com.lognara.client.data.LogLevel
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.SearchRequest
import com.lognara.client.data.SearchResponse
import com.lognara.client.data.SummaryResponse
import com.lognara.client.data.DurationStats
import com.lognara.client.data.LevelCounts
import com.lognara.client.data.SummaryRequest
import com.lognara.client.data.apiJson
import com.lognara.client.ui.screens.data.DataRange
import com.lognara.client.ui.screens.data.DataLoadState
import com.lognara.client.ui.screens.data.TimeWindow
import com.lognara.client.ui.screens.data.awaitsDock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class LogsViewModelTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun buildsSummaryRequestWithTextLevelsAndFiftyEventPage() {
        val request = buildSummaryRequest(
            window = TimeWindow("2026-11-17T11:00:00Z", "2026-11-17T12:00:00Z"),
            range = DataRange.OneHour,
            query = "timeout",
            service = "api",
            levels = setOf(LogLevel.ERROR, LogLevel.WARN),
        )
        val body = apiJson.encodeToJsonElement(SummaryRequest.serializer(), request).jsonObject

        assertEquals("timeout", request.text?.query)
        assertEquals(mapOf("level" to listOf("error", "warn"), "service" to listOf("api")), request.filters)
        assertEquals(60L, request.interval_seconds)
        assertEquals(50, request.search_limit)
        assertEquals(
            setOf("from", "to", "filters", "text", "interval_seconds", "search_limit"),
            body.keys,
        )
        assertNotNull(body["text"])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cursorPageUsesTheWindowFiltersAndTextFromSummaryRequest() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val server = MockWebServer()
        server.start()
        try {
            val asOf = "2026-11-17T12:00:00Z"
            server.enqueue(jsonResponse(apiJson.encodeToString(summaryResponse(asOf, null))))
            server.enqueue(jsonResponse(apiJson.encodeToString(summaryResponse(asOf, "next-cursor"))))
            server.enqueue(jsonResponse(apiJson.encodeToString(SearchResponse(emptyList(), null, asOf))))

            val session = DeviceSession(server.url("/").toString().trimEnd('/'), "lgd_test", "device-1", "alice")
            val viewModel = LogsViewModel(LognaraApi(OkHttpClient()), session)

            val initialContent = async { viewModel.state.first { it.result is DataLoadState.Content } }
            withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
            initialContent.await()

            viewModel.search(" timeout ", " api ")
            val summaryContent = async { viewModel.state.first { it.result is DataLoadState.Content } }
            val summaryHttpRequest = requireNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
            summaryContent.await()

            viewModel.loadNextPage()
            val nextPageContent = async {
                viewModel.state.first {
                    val data = (it.result as? DataLoadState.Content)?.value
                    data?.nextCursor == null && !it.loadingMore
                }
            }
            val pageHttpRequest = requireNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
            nextPageContent.await()

            val summary = apiJson.decodeFromString<SummaryRequest>(summaryHttpRequest.body!!.utf8())
            val page = apiJson.decodeFromString<SearchRequest>(pageHttpRequest.body!!.utf8())
            assertTrue(summaryHttpRequest.requestLine.startsWith("POST /api/stats/summary "))
            assertTrue(pageHttpRequest.requestLine.startsWith("POST /api/logs/search "))
            assertEquals(summary.from, page.from)
            assertEquals(summary.to, page.to)
            assertEquals(summary.filters, page.filters)
            assertEquals(summary.text, page.text)
            assertEquals("next-cursor", page.cursor)
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun offlineRefreshKeepsLoadedPagesButNewFiltersDoNotShowThem() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val server = MockWebServer()
        server.start()
        var dockUp = true
        try {
            val asOf = "2026-11-17T12:00:00Z"
            val api = LognaraApi(
                OkHttpClient.Builder().addInterceptor {
                    if (!dockUp) throw UnknownHostException("Dock is down")
                    it.proceed(it.request())
                }.build(),
                DeviceResponseCache(temporaryFolder.newFolder(), TestResponseCipher()),
            )
            val session = DeviceSession(server.url("/").toString().trimEnd('/'), "lgd_test", "device-1", "alice")
            api.activateSession(session)
            server.enqueue(jsonResponse(apiJson.encodeToString(summaryResponse(asOf, "next-cursor"))))
            server.enqueue(jsonResponse(apiJson.encodeToString(SearchResponse(listOf(logEvent("page-2")), null, asOf))))
            val viewModel = LogsViewModel(api, session)
            viewModel.awaitContent { it.value.nextCursor != null }
            viewModel.loadNextPage()
            viewModel.awaitContent { it.value.events.size == 1 }

            dockUp = false
            viewModel.reload()
            val kept = viewModel.awaitContent { it.failure != null }
            assertEquals(listOf("page-2"), kept.value.events.map { it.id })
            assertEquals(2, kept.parts.size)
            assertTrue(kept.awaitsDock)

            viewModel.search("", "worker")
            val missing = withContext(Dispatchers.Default) { viewModel.state.first { it.result is DataLoadState.Error } }
            assertEquals(DataLoadState.Error(offline = true), missing.result)

            // Прежние фильтры снова доступны из снимка с исходным окном и курсором.
            viewModel.search("", "")
            val cached = viewModel.awaitContent { true }
            assertEquals("next-cursor", cached.value.nextCursor)
            assertTrue(cached.parts.single().fromCache)
            assertEquals(cached.value.summaryRequest?.from, cached.parts.single().from)
            viewModel.loadNextPage()
            val cachedPage = viewModel.awaitContent { it.value.events.isNotEmpty() }
            assertEquals("page-2", cachedPage.value.events.single().id)
            assertEquals(cachedPage.parts[1], cachedPage.value.pageSnapshots["page-2"])
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedSearchWithTheSameFiltersForgetsClearedEvents() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val cache = DeviceResponseCache(temporaryFolder.newFolder(), TestResponseCipher())
            val session = DeviceSession("https://dock.example", "lgd_test", "device-1", "alice")
            val api = LognaraApi(OkHttpClient(), cache)
            api.activateSession(session)
            val body = apiJson.encodeToString(SearchResponse(listOf(logEvent("saved")), null, "2026-11-17T12:00:00Z"))
            cache.write(session, "logs", DeviceResponseSnapshot(body, null, 1), cache.epoch)
            val viewModel = SavedLogsViewModel(api, session)
            val levels = LogLevel.entries.toSet()

            viewModel.search("", "", levels, null)
            withContext(Dispatchers.Default) { withTimeout(5_000) { viewModel.result.first { it?.matched == 1 } } }
            cache.clear()
            viewModel.search("", "", levels, null)
            withContext(Dispatchers.Default) { withTimeout(5_000) { viewModel.result.first { it?.searched == 0 } } }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Ждёт в реальном времени: виртуальные часы теста обогнали бы сеть. */
    private suspend fun LogsViewModel.awaitContent(
        predicate: (DataLoadState.Content<LogPageData>) -> Boolean,
    ): DataLoadState.Content<LogPageData> = withContext(Dispatchers.Default) {
        withTimeout(10_000) {
            state.first { state ->
                val content = state.result as? DataLoadState.Content
                content != null && !content.refreshing && !state.loadingMore && predicate(content)
            }.result as DataLoadState.Content
        }
    }

    private fun logEvent(id: String) = LogEvent(
        id = id,
        timestamp = "2026-11-17T11:59:00Z",
        ingested_at = "2026-11-17T11:59:00Z",
        server = "node-1",
        backend = "http",
        service = "api",
        level = LogLevel.INFO,
        message = id,
    )

    private fun summaryResponse(asOf: String, cursor: String?): SummaryResponse = SummaryResponse(
        as_of = asOf,
        total = 0,
        buckets = emptyList(),
        levels = LevelCounts(0, 0, 0, 0, 0, 0, 0),
        error_services = emptyList(),
        duration = DurationStats(measured = 0, coverage = 0.0, method = "test"),
        actions = emptyList(),
        page = cursor?.let { SearchResponse(emptyList(), it, asOf) },
    )

    private fun jsonResponse(body: String) = MockResponse.Builder()
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()
}
