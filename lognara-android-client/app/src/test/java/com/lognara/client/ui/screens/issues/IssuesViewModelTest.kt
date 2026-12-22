package com.lognara.client.ui.screens.issues

import com.lognara.client.data.DeviceApiRoutes
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.GroupResponse
import com.lognara.client.data.IssueCounts
import com.lognara.client.data.IssueResponse
import com.lognara.client.data.LogGroup
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.apiJson
import com.lognara.client.ui.screens.data.DataLoadState
import com.lognara.client.ui.screens.data.awaitsDock
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IssuesViewModelTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lostServicesResponseKeepsTheShownListAndAwaitsDock() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val server = MockWebServer()
        server.start()
        var servicesUp = true
        try {
            val asOf = "2026-11-17T12:00:00Z"
            val api = LognaraApi(
                OkHttpClient.Builder().addInterceptor {
                    if (!servicesUp && it.request().url.encodedPath == DeviceApiRoutes.GROUP_BY) throw UnknownHostException()
                    it.proceed(it.request())
                }.build(),
            )
            val session = DeviceSession(server.url("/").toString().trimEnd('/'), "lgd_test", "device-1", "alice")
            server.enqueue(jsonResponse(apiJson.encodeToString(issues(asOf, open = 1))))
            server.enqueue(jsonResponse(apiJson.encodeToString(GroupResponse(listOf(LogGroup(mapOf("service" to "api"), 1)), asOf))))
            server.enqueue(jsonResponse(apiJson.encodeToString(issues(asOf, open = 2))))
            val viewModel = IssuesViewModel(api, session)
            assertEquals(listOf("api"), viewModel.awaitOpenIssues(1).value.services)

            servicesUp = false
            viewModel.reload()
            val refreshed = viewModel.awaitOpenIssues(2)
            assertEquals(listOf("api"), refreshed.value.services)
            assertEquals(listOf(false, true), refreshed.parts.map { it.fromCache })
            assertTrue(refreshed.awaitsDock)
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    /** Ждёт в реальном времени: виртуальные часы теста обогнали бы сеть. */
    private suspend fun IssuesViewModel.awaitOpenIssues(open: Long): DataLoadState.Content<IssuesPageData> =
        withContext(Dispatchers.Default) {
            withTimeout(5_000) {
                state.first { (it.result as? DataLoadState.Content)?.value?.response?.counts?.open == open }
            }
        }.result as DataLoadState.Content<IssuesPageData>

    private fun issues(asOf: String, open: Long) = IssueResponse(
        algorithm_version = 1,
        as_of = asOf,
        watermark = 1,
        core_watermark = 1,
        history_complete = true,
        counts = IssueCounts(open = open, regressed = 0, resolved = 0),
        status_events = 0,
        issues = emptyList(),
    )

    private fun jsonResponse(body: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
}
