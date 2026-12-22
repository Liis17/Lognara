package com.lognara.client.ui.screens.live

import com.lognara.client.data.LogEvent
import java.time.Instant

const val LIVE_BUFFER_LIMIT = 500

data class LiveBufferSnapshot(
    val events: List<LogEvent>,
    val paused: Boolean,
    val pendingCount: Int,
)

class LiveLogBuffer(private val capacity: Int = LIVE_BUFFER_LIMIT) {
    private val seen = linkedSetOf<String>()
    private var events = emptyList<LogEvent>()
    private var pending = emptyList<LogEvent>()
    private var paused = false
    private var restoredWhilePaused = false

    fun append(batch: List<LogEvent>): LiveBufferSnapshot {
        val fresh = remember(batch)
        if (paused) {
            pending = (fresh.asReversed() + pending).take(capacity)
        } else {
            events = (fresh.asReversed() + events).take(capacity)
        }
        return snapshot()
    }

    /** Вставляет дозагруженные события по времени между прежними и уже пришедшими после обрыва. */
    fun restore(batch: List<LogEvent>): LiveBufferSnapshot {
        val fresh = remember(batch)
        if (fresh.isEmpty()) return snapshot()
        if (paused) {
            pending = newestFirst(pending + fresh)
            restoredWhilePaused = true
        } else {
            events = newestFirst(events + fresh)
        }
        return snapshot()
    }

    fun setPaused(value: Boolean): LiveBufferSnapshot {
        if (paused == value) return snapshot()
        paused = value
        if (!paused) {
            events = if (restoredWhilePaused) newestFirst(pending + events) else (pending + events).take(capacity)
            pending = emptyList()
            restoredWhilePaused = false
        }
        return snapshot()
    }

    fun snapshot(): LiveBufferSnapshot = LiveBufferSnapshot(events, paused, pending.size)

    fun newestTimestamp(): Instant? = (events + pending).mapNotNull { instant(it.timestamp) }.maxOrNull()

    private fun newestFirst(items: List<LogEvent>): List<LogEvent> =
        items.map { (instant(it.timestamp) ?: Instant.MIN) to it }
            .sortedByDescending { it.first }
            .take(capacity)
            .map { it.second }

    /** Возвращает новые события. Id событий из буфера не вытесняются, иначе возможны дубли на экране. */
    private fun remember(batch: List<LogEvent>): List<LogEvent> {
        val fresh = batch.filter { seen.add(it.id) }
        if (seen.size > capacity * 2) {
            val held = HashSet<String>()
            events.mapTo(held) { it.id }
            pending.mapTo(held) { it.id }
            val iterator = seen.iterator()
            var excess = seen.size - capacity * 2
            while (excess > 0 && iterator.hasNext()) {
                if (iterator.next() in held) continue
                iterator.remove()
                excess--
            }
        }
        return fresh
    }
}
