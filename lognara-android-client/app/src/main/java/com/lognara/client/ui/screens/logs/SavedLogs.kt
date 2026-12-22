package com.lognara.client.ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lognara.client.R
import com.lognara.client.data.DataSnapshot
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.LogEvent
import com.lognara.client.data.LogLevel
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.SAVED_LOGS_LIMIT
import com.lognara.client.data.SavedLogFilter
import com.lognara.client.data.SavedLogResult
import com.lognara.client.ui.components.EventCardListItem
import com.lognara.client.ui.components.LogEventRow
import com.lognara.client.ui.screens.data.DataRange
import com.lognara.client.ui.screens.data.localTimestamp
import com.lognara.client.ui.theme.LognaraPalette
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Поиск по событиям, уже сохранённым на устройстве; к Dock не обращается. */
class SavedLogsViewModel(private val api: LognaraApi, private val session: DeviceSession) : ViewModel() {
    /** `null`, пока идёт поиск. */
    private val _result = MutableStateFlow<SavedLogResult?>(null)
    val result = _result.asStateFlow()
    private var searchJob: Job? = null
    private var lastFilters: List<Any?>? = null

    /**
     * [range] отсчитывается от текущего времени, `null` ищет по всем сохранённым событиям.
     * Поиск повторяется и для прежних фильтров: кеш мог измениться или быть очищен. Прежний результат
     * остаётся на экране до готовности нового, только если фильтры те же.
     */
    fun search(text: String, service: String, levels: Set<LogLevel>, range: DataRange?) {
        val filters = listOf(text, service, levels, range)
        searchJob?.cancel()
        if (filters != lastFilters) _result.value = null
        lastFilters = filters
        val filter = SavedLogFilter(text, service, levels, range?.let { Instant.now().minusSeconds(it.seconds) })
        searchJob = viewModelScope.launch { _result.value = api.searchSavedLogs(session, filter) }
    }
}

internal fun LazyListScope.savedLogItems(result: SavedLogResult?, onOpenEvent: (LogEvent, DataSnapshot?) -> Unit) {
    if (result == null) {
        item(key = "saved-loading") { LogsStateCard(loading = true, text = stringResource(R.string.saved_logs_searching)) }
        return
    }
    item(key = "saved-summary") {
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                when {
                    result.searched == 0 -> stringResource(R.string.saved_logs_none)
                    result.matched == 0 -> stringResource(R.string.saved_logs_no_match, result.searched)
                    else -> stringResource(R.string.saved_logs_found, result.matched, result.searched)
                },
                fontSize = 14.sp,
                color = LognaraPalette.TextSecondary,
            )
            if (result.matched > result.events.size) {
                Text(stringResource(R.string.saved_logs_limited, SAVED_LOGS_LIMIT), fontSize = 12.sp, color = LognaraPalette.TextMuted)
            }
            Text(stringResource(R.string.saved_logs_scope), fontSize = 12.sp, color = LognaraPalette.TextMuted)
        }
    }
    itemsIndexed(result.events, key = { _, saved -> "saved-${saved.event.id}" }) { index, saved ->
        EventCardListItem(
            isFirst = index == 0,
            isLast = index == result.events.lastIndex,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            LogEventRow(
                level = saved.event.level,
                time = localTimestamp(saved.event.timestamp),
                service = saved.event.service,
                server = saved.event.server,
                message = saved.event.message,
                onClick = { onOpenEvent(saved.event, saved.snapshot) },
            )
        }
    }
}
