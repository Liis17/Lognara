package com.lognara.client.ui.screens.live

import com.lognara.client.data.ApiException
import com.lognara.client.data.LogEvent
import com.lognara.client.data.LogLevel
import com.lognara.client.data.SearchRequest
import com.lognara.client.data.SearchResponse
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveGapLoaderTest {
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val since = now.minusSeconds(600)
    private val requests = mutableListOf<SearchRequest>()

    @Test
    fun windowOverlapsTheGapAndPagesShareIt() = runTest {
        val gap = loader { request ->
            if (request.cursor == null) response(now.minusSeconds(10), "next") else response(now.minusSeconds(300), null)
        }.load(since)

        assertEquals(LiveGapOutcome.Complete, gap.outcome)
        assertEquals(2, gap.events.size)
        assertEquals("2026-12-01T11:48:00Z", requests[0].from)
        assertEquals("2026-12-01T12:01:00Z", requests[0].to)
        assertEquals(requests[0].copy(cursor = "next"), requests[1])
    }

    @Test
    fun overlapIsLoadedToTheEndOfTheWindow() = runTest {
        val gap = loader {
            if (requests.size == 1) response(since.minusSeconds(1), "next") else response(since.minusSeconds(90), null)
        }.load(since)
        assertEquals(LiveGapOutcome.Complete, gap.outcome)
        assertEquals(2, gap.events.size)
    }

    @Test
    fun pageLimitInsideTheOverlapIsNotAnIncompleteGap() = runTest {
        val gap = loader { response(since.minusSeconds(requests.size.toLong()), "next") }.load(since)
        assertEquals(LiveGapOutcome.Complete, gap.outcome)
        assertEquals(5, requests.size)
    }

    @Test
    fun oversizedPagesAreRequestedInSmallerParts() = runTest {
        val gap = loader { request ->
            if (request.limit > 50) throw ApiException.TooLarge
            response(now, if (request.cursor == null) "next" else null)
        }.load(since)
        assertEquals(LiveGapOutcome.Complete, gap.outcome)
        assertEquals(2, gap.events.size)
        assertEquals(listOf(200, 100, 50, 50), requests.map { it.limit })
    }

    @Test
    fun largeGapIsLimitedByPagesAndKeepsLoadedEvents() = runTest {
        val gap = loader { response(now.minusSeconds(requests.size.toLong()), "next") }.load(since)
        assertEquals(LiveGapOutcome.Limited, gap.outcome)
        assertEquals(5, requests.size)
        assertEquals(5, gap.events.size)
    }

    @Test
    fun failureOnALaterPageKeepsEarlierPages() = runTest {
        for (failure in listOf(ApiException.Offline(), ApiException.TooLarge, SerializationException("bad"))) {
            requests.clear()
            val gap = loader { if (requests.size == 1) response(now, "next") else throw failure }.load(since)
            assertEquals(LiveGapOutcome.Failed, gap.outcome)
            assertEquals(1, gap.events.size)
        }
    }

    @Test
    fun slowDockIsLimitedByTime() = runTest {
        val gap = loader { if (requests.size == 1) response(now, "next") else awaitCancellation() }.load(since)
        assertEquals(LiveGapOutcome.Failed, gap.outcome)
        assertEquals(1, gap.events.size)
        assertEquals(20_000L, testScheduler.currentTime)
    }

    @Test
    fun cancellationIsNotReportedAsFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        var finished = false
        val job = launch {
            loader { started.complete(Unit); awaitCancellation() }.load(since)
            finished = true
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(!finished)
    }

    @Test
    fun phoneClockBehindServerExtendsTheWindow() = runTest {
        val serverNow = now.plusSeconds(3_600)
        val gap = loader { request ->
            val end = Instant.parse(request.to)
            SearchResponse(if (end > serverNow) listOf(event(serverNow)) else emptyList(), null, serverNow.toString())
        }.load(since)
        assertEquals(LiveGapOutcome.Complete, gap.outcome)
        assertEquals(1, gap.events.size)
        assertEquals("2026-12-01T13:01:00Z", requests.last().to)
    }

    private fun loader(fetch: suspend (SearchRequest) -> SearchResponse) = LiveGapLoader({ now }) { request ->
        requests += request
        fetch(request)
    }

    private fun response(timestamp: Instant, cursor: String?) = SearchResponse(listOf(event(timestamp)), cursor, now.toString())

    private fun event(timestamp: Instant) = LogEvent(
        id = "id-$timestamp-${requests.size}",
        timestamp = timestamp.toString(),
        ingested_at = timestamp.toString(),
        server = "node",
        backend = "http",
        service = "api",
        level = LogLevel.INFO,
        message = "message",
    )
}
