package com.lognara.client.ui.screens.data

import com.lognara.client.data.ApiException
import com.lognara.client.data.DataSnapshot

enum class RefreshFailure { Offline, Dock }

sealed interface DataLoadState<out T> {
    data object Loading : DataLoadState<Nothing>
    data class Error(val offline: Boolean = false) : DataLoadState<Nothing>

    /** [parts] описывает ответы, из которых собран экран: первый ответ основной. */
    data class Content<T>(
        val value: T,
        val parts: List<DataSnapshot> = emptyList(),
        val refreshing: Boolean = false,
        val failure: RefreshFailure? = null,
    ) : DataLoadState<T>
}

val DataLoadState<*>.isLoading: Boolean
    get() = this is DataLoadState.Loading || (this is DataLoadState.Content && refreshing)

/** Экран показывает не текущие данные, потому что Dock не ответил на последний запрос. */
val DataLoadState<*>.awaitsDock: Boolean
    get() = when (this) {
        DataLoadState.Loading -> false
        is DataLoadState.Error -> offline
        is DataLoadState.Content -> !refreshing &&
            (failure == RefreshFailure.Offline || (failure == null && parts.any(DataSnapshot::fromCache)))
    }

/** Повтор того же запроса оставляет данные на экране, новый запрос их убирает. */
fun <T> DataLoadState<T>.startLoading(sameRequest: Boolean): DataLoadState<T> =
    if (sameRequest && this is DataLoadState.Content) copy(refreshing = true) else DataLoadState.Loading

fun <T> DataLoadState<T>.loaded(value: T, parts: List<DataSnapshot>): DataLoadState<T> {
    // Кеш не новее показанного: оставляем экран вместе с уже догруженными страницами.
    if (this is DataLoadState.Content && this.parts.isNotEmpty() && parts.all(DataSnapshot::fromCache) &&
        this.parts.first().capturedAt >= parts.first().capturedAt
    ) {
        return copy(refreshing = false, failure = RefreshFailure.Offline)
    }
    return DataLoadState.Content(value, parts)
}

fun <T> DataLoadState<T>.failed(exception: Exception): DataLoadState<T> {
    val offline = exception is ApiException.Offline
    return if (this is DataLoadState.Content) {
        copy(refreshing = false, failure = if (offline) RefreshFailure.Offline else RefreshFailure.Dock)
    } else {
        DataLoadState.Error(offline)
    }
}

/** Что сообщить о возрасте данных; `null`, если экран актуален. */
data class SnapshotAge(
    val oldest: Long,
    val newest: Long,
    val partial: Boolean,
    val refreshFailed: Boolean,
    val from: String?,
    val to: String?,
)

fun DataLoadState.Content<*>.snapshotAge(dockUnreachable: Boolean): SnapshotAge? {
    val outdated = if (failure != null || dockUnreachable) parts else parts.filter(DataSnapshot::fromCache)
    if (outdated.isEmpty()) return null
    val period = parts.first()
    return SnapshotAge(
        oldest = outdated.minOf(DataSnapshot::capturedAt),
        newest = outdated.maxOf(DataSnapshot::capturedAt),
        partial = outdated.size < parts.size,
        refreshFailed = failure == RefreshFailure.Dock,
        from = period.from,
        to = period.to,
    )
}
