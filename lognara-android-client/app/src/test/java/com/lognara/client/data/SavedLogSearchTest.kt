package com.lognara.client.data

import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedLogSearchTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val session = DeviceSession("https://dock.example", "lgd_secret", "device-1", "alice")
    private val start = Instant.parse("2026-12-01T00:00:00Z")

    @Test
    fun findsEventsInEveryKindOfResponseWithoutDuplicates() {
        val result = search(
            SavedLogFilter(),
            """{"events":[${event(1)},${event(2)}],"next_cursor":"c","as_of":"x"}""",
            """{"as_of":"x","total":2,"page":{"events":[${event(2)},${event(3)}],"as_of":"x"}}""",
            """{"as_of":"x","issue":{},"examples":[${event(4)}],"servers":[{"value":"a","count":1}]}""",
            """{"kind":"gauge","buckets":["x"],"series":[]}""",
            """{"events":"не список"}""",
            """[1,2]""",
        )
        assertEquals(listOf("id-4", "id-3", "id-2", "id-1"), result.events.map { it.event.id })
        assertEquals(4, result.matched)
        assertEquals(4, result.searched)
    }

    @Test
    fun appliesTextServiceLevelAndTimeTogether() {
        val body = """{"events":[
            ${event(1, message = "Payment Timeout for order", level = "error")},
            ${event(2, message = "timeout only", level = "error")},
            ${event(3, message = "payment timeout", level = "info")},
            ${event(4, message = "payment timeout", level = "error", service = "worker")},
            ${event(5, message = "TIMEOUT of payment", level = "error")}
        ]}"""
        val filter = SavedLogFilter("payment  timeout", " API ", setOf(LogLevel.ERROR))
        assertEquals(listOf("id-5", "id-1"), search(filter, body).events.map { it.event.id })
        assertEquals(listOf("id-5"), search(filter.copy(from = start.plusSeconds(5)), body).events.map { it.event.id })
        assertEquals(5, search(filter.copy(text = "missing"), body).searched)
        assertEquals(0, search(filter.copy(text = "missing"), body).matched)
    }

    @Test
    fun keepsOnlyTheNewestEventsAndReportsTheRealCount() {
        val pages = (0 until 12).map { page ->
            """{"events":[${(0 until 50).joinToString { event(page * 50 + it) }}]}"""
        }
        val result = search(SavedLogFilter(), *pages.toTypedArray())
        assertEquals(SAVED_LOGS_LIMIT, result.events.size)
        assertEquals("id-599", result.events.first().event.id)
        assertEquals("id-100", result.events.last().event.id)
        assertEquals(600, result.matched)
    }

    @Test
    fun cacheSearchIsLimitedToTheActiveSessionAndFreshSnapshots() = runBlocking {
        var clock = 1_000_000L
        var limits = CacheLimits()
        val cache = DeviceResponseCache(temporaryFolder.newFolder(), TestResponseCipher(), { clock }) { limits }
        cache.activate(session)
        cache.write(session, "old", DeviceResponseSnapshot("""{"events":[${event(1)}]}""", null, clock), cache.epoch)
        clock += 10_000
        cache.write(session, "new", DeviceResponseSnapshot("""{"events":[${event(1)},${event(2)}]}""", null, clock), cache.epoch)

        val found = cache.searchLogs(session, SavedLogFilter())
        assertEquals(listOf("id-2", "id-1"), found.events.map { it.event.id })
        assertTrue(found.events.all { it.snapshot == DataSnapshot(clock, fromCache = true) })
        assertEquals(0, cache.searchLogs(session.copy(token = "lgd_other"), SavedLogFilter()).searched)

        limits = CacheLimits(maxAgeMillis = 5_000)
        clock += 5_001
        assertEquals(0, cache.searchLogs(session, SavedLogFilter()).searched)
        assertEquals(0, cache.usage().entries)
    }

    private fun search(filter: SavedLogFilter, vararg bodies: String): SavedLogResult {
        val search = SavedLogSearch(filter)
        bodies.forEach { search.add(DeviceResponseSnapshot(it, null, 1)) }
        return search.result()
    }

    private fun event(index: Int, message: String = "message", level: String = "info", service: String = "api"): String =
        """{"id":"id-$index","timestamp":"${start.plusSeconds(index.toLong())}","ingested_at":"$start",
            "server":"node","backend":"http","service":"$service","level":"$level","message":"$message"}"""
}
