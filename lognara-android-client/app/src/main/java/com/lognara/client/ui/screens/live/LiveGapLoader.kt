package com.lognara.client.ui.screens.live

import com.lognara.client.data.ApiException
import com.lognara.client.data.LogEvent
import com.lognara.client.data.SearchRequest
import com.lognara.client.data.SearchResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** [Limited] не исправит повтор: пропуск больше допустимого объёма. [Failed] можно повторить. */
enum class LiveGapOutcome { Complete, Limited, Failed }

data class LiveGap(val events: List<LogEvent>, val outcome: LiveGapOutcome)

/** Дозагружает события, прошедшие мимо оборванного потока, через обычный поиск логов. */
internal class LiveGapLoader(
    private val now: () -> Instant = Instant::now,
    private val fetch: suspend (SearchRequest) -> SearchResponse,
) {
    /** [since] - время последнего события, которое точно получено до обрыва. */
    suspend fun load(since: Instant): LiveGap {
        val events = mutableListOf<LogEvent>()
        val outcome = try {
            withTimeoutOrNull(TIME_LIMIT_MILLIS) { loadPages(since, events) } ?: LiveGapOutcome.Failed
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            LiveGapOutcome.Failed
        }
        return LiveGap(events, outcome)
    }

    private suspend fun loadPages(since: Instant, events: MutableList<LogEvent>): LiveGapOutcome {
        var request = SearchRequest(
            from = since.minus(OVERLAP).toString(),
            to = maxOf(now(), since).plus(FUTURE_SKEW).toString(),
            limit = PAGE_SIZE,
        )
        var reachedReceived = false
        repeat(MAX_PAGES) { page ->
            val response = fetchPage(request) { request = it }
            events += response.events
            val serverTime = instant(response.as_of)
            if (page == 0 && serverTime != null && serverTime >= Instant.parse(request.to)) {
                // Часы телефона отстают от сервера: первое окно закончилось раньше свежих событий.
                request = request.copy(to = serverTime.plus(FUTURE_SKEW).toString())
                return@repeat
            }
            val cursor = response.next_cursor ?: return LiveGapOutcome.Complete
            // Страницы идут от новых к старым: дальше только перекрытие с запоздавшими событиями.
            val oldest = response.events.lastOrNull()?.let { instant(it.timestamp) }
            if (oldest != null && oldest < since) reachedReceived = true
            request = request.copy(cursor = cursor)
        }
        return if (reachedReceived) LiveGapOutcome.Complete else LiveGapOutcome.Limited
    }

    /** Страница с крупными событиями может превысить допустимый размер ответа, тогда она уменьшается. */
    private suspend fun fetchPage(request: SearchRequest, onReduced: (SearchRequest) -> Unit): SearchResponse {
        var attempt = request
        while (true) {
            try {
                return fetch(attempt)
            } catch (exception: ApiException.TooLarge) {
                if (attempt.limit <= 1) throw exception
                attempt = attempt.copy(limit = attempt.limit / 2)
                onReduced(attempt)
            }
        }
    }

    private companion object {
        const val PAGE_SIZE = 200
        const val MAX_PAGES = 5
        const val TIME_LIMIT_MILLIS = 20_000L

        /** Обрыв замечается не сразу, а relay может доставить событие с опозданием. */
        val OVERLAP: Duration = Duration.ofMinutes(2)
        val FUTURE_SKEW: Duration = Duration.ofMinutes(1)
    }
}

internal fun instant(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()
