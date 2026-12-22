package com.lognara.client.data

import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

const val SAVED_LOGS_LIMIT = 500

data class SavedLogFilter(
    val text: String = "",
    val service: String = "",
    val levels: Set<LogLevel> = LogLevel.entries.toSet(),
    val from: Instant? = null,
)

data class SavedLogEvent(val event: LogEvent, val snapshot: DataSnapshot)

/** [matched] и [searched] считают уникальные события, [events] содержит не больше [SAVED_LOGS_LIMIT] новейших. */
data class SavedLogResult(val events: List<SavedLogEvent>, val matched: Int, val searched: Int)

/** Поля ответов Dock, в которых встречаются события: страница поиска и трассы, сводка, детали проблемы. */
@Serializable
private data class ResponseWithLogs(
    val events: List<LogEvent> = emptyList(),
    val page: LogsPage? = null,
    val examples: List<LogEvent> = emptyList(),
)

@Serializable
private data class LogsPage(val events: List<LogEvent> = emptyList())

/** Принимает снимки по одному от новых к старым и держит в памяти только подходящие новейшие события. */
internal class SavedLogSearch(private val filter: SavedLogFilter) {
    private val terms = filter.text.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    private val service = filter.service.trim()
    private val seen = HashSet<String>()
    private var matched = 0
    private var newest = emptyList<Pair<Instant, SavedLogEvent>>()

    fun add(snapshot: DeviceResponseSnapshot) {
        val response = try {
            apiJson.decodeFromString<ResponseWithLogs>(snapshot.body)
        } catch (_: SerializationException) {
            return
        }
        val origin = dataSnapshot(snapshot.capturedAt, fromCache = true, requestBody = null)
        val found = (response.events + response.page?.events.orEmpty() + response.examples).mapNotNull { event ->
            if (!seen.add(event.id)) return@mapNotNull null
            val timestamp = runCatching { Instant.parse(event.timestamp) }.getOrDefault(Instant.MIN)
            if (matches(event, timestamp)) timestamp to SavedLogEvent(event, origin) else null
        }
        if (found.isEmpty()) return
        matched += found.size
        newest = (newest + found).sortedByDescending { it.first }.take(SAVED_LOGS_LIMIT)
    }

    fun result() = SavedLogResult(newest.map { it.second }, matched, seen.size)

    private fun matches(event: LogEvent, timestamp: Instant): Boolean =
        event.level in filter.levels &&
            (service.isEmpty() || event.service.equals(service, ignoreCase = true)) &&
            (filter.from == null || timestamp >= filter.from) &&
            terms.all { event.message.contains(it, ignoreCase = true) }
}
