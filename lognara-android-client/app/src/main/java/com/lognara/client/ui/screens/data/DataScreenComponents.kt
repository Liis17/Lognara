package com.lognara.client.ui.screens.data

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lognara.client.R
import com.lognara.client.ui.components.SegmentedSelector
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class DataRange(val seconds: Long, val label: Int) {
    FifteenMinutes(900, R.string.range_15m),
    OneHour(3_600, R.string.range_1h),
    TwentyFourHours(86_400, R.string.range_24h),
    SevenDays(604_800, R.string.range_7d),
}

data class TimeWindow(val from: String, val to: String)

fun timeWindow(range: DataRange, now: Instant = Instant.now()): TimeWindow = TimeWindow(
    from = DateTimeFormatter.ISO_INSTANT.format(now.minusSeconds(range.seconds)),
    to = DateTimeFormatter.ISO_INSTANT.format(now),
)

fun intervalSeconds(range: DataRange): Long = (range.seconds / 60).coerceAtLeast(1)

fun localTimestamp(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("dd.MM HH:mm:ss", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .format(Instant.parse(value))
}.getOrDefault(value)

fun formatDataNumber(value: Number, locale: Locale): String =
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }.format(value)

private val snapshotTimeFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.forLanguageTag("ru"))

fun snapshotTime(capturedAt: Long): String =
    snapshotTimeFormat.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(capturedAt))

/** Диапазон снимка датами: относительный период к сохранённым данным не относится. */
fun snapshotPeriod(from: String?, to: String?): String? {
    if (from == null || to == null) return null
    return runCatching {
        val format = snapshotTimeFormat.withZone(ZoneId.systemDefault())
        "${format.format(Instant.parse(from))} – ${format.format(Instant.parse(to))}"
    }.getOrNull()
}

/** Dock недоступен для текущей сессии: данные на экране больше не обновляются. */
val LocalDockUnreachable = staticCompositionLocalOf { false }

/** Название периода: относительное для текущих данных, точное для сохранённых. */
@Composable
fun periodLabel(range: DataRange, state: DataLoadState<*>): String {
    val age = (state as? DataLoadState.Content)?.snapshotAge(LocalDockUnreachable.current)
    return age?.let { snapshotPeriod(it.from, it.to) } ?: stringResource(range.label)
}

/** Есть ли что показать в [SnapshotNotice]: пустой элемент списка оставил бы лишний отступ. */
@Composable
fun hasSnapshotNotice(state: DataLoadState<*>): Boolean =
    state is DataLoadState.Content && (state.refreshing || state.snapshotAge(LocalDockUnreachable.current) != null)

@Composable
fun SnapshotNotice(
    state: DataLoadState<*>,
    modifier: Modifier = Modifier,
    showProgress: Boolean = true,
    onRetry: (() -> Unit)? = null,
) {
    val content = state as? DataLoadState.Content ?: return
    if (showProgress && content.refreshing) LinearProgressIndicator(modifier.fillMaxWidth().height(2.dp))
    val age = content.snapshotAge(LocalDockUnreachable.current) ?: return
    val oldest = snapshotTime(age.oldest)
    val newest = snapshotTime(age.newest)
    val saved = when {
        oldest != newest -> stringResource(R.string.snapshot_mixed, oldest, newest)
        age.partial -> stringResource(R.string.snapshot_partial, oldest)
        else -> stringResource(R.string.snapshot_saved, oldest)
    }
    val period = snapshotPeriod(age.from, age.to)?.let { stringResource(R.string.snapshot_period, it) }
    Row(modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (age.refreshFailed) {
                Text(
                    stringResource(R.string.snapshot_refresh_failed),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                listOfNotNull(saved, period).joinToString("\n"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (onRetry != null) TextButton(onClick = onRetry, enabled = !content.refreshing) { Text(stringResource(R.string.retry)) }
    }
}

@Composable
fun loadErrorText(error: DataLoadState.Error): String =
    stringResource(if (error.offline) R.string.data_offline_missing else R.string.data_load_error)

@Composable
fun RangeSelector(
    selected: DataRange,
    onSelect: (DataRange) -> Unit,
    modifier: Modifier = Modifier,
    ranges: List<DataRange> = DataRange.entries,
) {
    SegmentedSelector(
        options = ranges,
        selected = selected,
        label = { stringResource(it.label) },
        onSelect = onSelect,
        modifier = modifier,
    )
}

@Composable
fun <T> DataStateContent(
    state: DataLoadState<T>,
    isEmpty: (T) -> Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    emptyText: String? = null,
    content: @Composable (T) -> Unit,
) {
    when (state) {
        DataLoadState.Loading -> Column(
            modifier = modifier.fillMaxWidth().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text(stringResource(R.string.data_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        is DataLoadState.Error -> Column(
            modifier = modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(loadErrorText(state), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
        }
        is DataLoadState.Content -> if (isEmpty(state.value)) {
            Column(modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = emptyText ?: stringResource(R.string.data_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SnapshotNotice(state)
            }
        } else {
            Box(modifier = modifier) {
                content(state.value)
            }
        }
    }
}
