package com.lognara.client.ui.screens.live

import com.lognara.client.data.LogEvent
import com.lognara.client.data.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class LiveLogBufferTest {
    @Test
    fun deduplicatesByEventIdAndKeepsNewestFiveHundredRows() {
        val buffer = LiveLogBuffer()
        val batch = (0..LIVE_BUFFER_LIMIT).map(::event)

        val snapshot = buffer.append(batch + event(500))

        assertEquals(LIVE_BUFFER_LIMIT, snapshot.events.size)
        assertEquals("event-500", snapshot.events.first().id)
        assertFalse(snapshot.events.any { it.id == "event-0" })
        assertEquals(1, snapshot.events.count { it.id == "event-500" })
    }

    @Test
    fun pauseBuffersEventsAndResumePlacesThemBeforeVisibleRows() {
        val buffer = LiveLogBuffer()
        buffer.append(listOf(event(1)))
        buffer.setPaused(true)

        val paused = buffer.append(listOf(event(2), event(3)))

        assertTrue(paused.paused)
        assertEquals("event-1", paused.events.single().id)
        assertEquals(2, paused.pendingCount)

        val resumed = buffer.setPaused(false)

        assertFalse(resumed.paused)
        assertEquals(listOf("event-3", "event-2", "event-1"), resumed.events.map { it.id })
        assertEquals(0, resumed.pendingCount)
    }

    @Test
    fun restoredEventsTakeTheirPlaceByTimeWithoutDuplicates() {
        val buffer = LiveLogBuffer()
        buffer.append(listOf(timed(1), timed(2)))
        buffer.append(listOf(timed(6), timed(7)))

        val restored = buffer.restore(listOf(timed(6), timed(5), timed(4), timed(3), timed(2)))

        assertEquals((7 downTo 1).map { "event-$it" }, restored.events.map { it.id })
        assertEquals("event-8", buffer.append(listOf(timed(8))).events.first().id)
    }

    @Test
    fun eventsRestoredDuringPauseWaitForResume() {
        val buffer = LiveLogBuffer()
        buffer.append(listOf(timed(1), timed(5)))
        buffer.setPaused(true)
        buffer.append(listOf(timed(6)))

        val paused = buffer.restore(listOf(timed(4), timed(3)))
        assertEquals(listOf("event-5", "event-1"), paused.events.map { it.id })
        assertEquals(3, paused.pendingCount)
        assertEquals(listOf(6, 5, 4, 3, 1).map { "event-$it" }, buffer.setPaused(false).events.map { it.id })
    }

    @Test
    fun longRestoreKeepsLimitAndNeverRepeatsVisibleIds() {
        val buffer = LiveLogBuffer(capacity = 10)
        val visible = (101..110).map(::timed)
        buffer.append(visible)
        buffer.restore((1..60).map(::timed))
        buffer.setPaused(true)
        buffer.append((111..160).map(::timed))
        buffer.append(visible)

        val resumed = buffer.setPaused(false).events
        assertEquals((160 downTo 151).map { "event-$it" }, resumed.map { it.id })
        buffer.append(resumed)
        assertEquals(10, buffer.snapshot().events.map { it.id }.distinct().size)
    }

    private fun timed(second: Int) = event(second).copy(
        timestamp = Instant.parse("2026-11-17T12:00:00Z").plusSeconds(second.toLong()).toString(),
    )

    private fun event(id: Int) = LogEvent(
        id = "event-$id",
        timestamp = "2026-11-17T12:00:00Z",
        ingested_at = "2026-11-17T12:00:00Z",
        server = "node-1",
        backend = "http",
        service = "api",
        level = LogLevel.INFO,
        message = "message $id",
    )
}
