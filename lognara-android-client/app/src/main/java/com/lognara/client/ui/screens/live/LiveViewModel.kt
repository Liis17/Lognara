package com.lognara.client.ui.screens.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lognara.client.data.DeviceApiRoutes
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.LogEvent
import com.lognara.client.data.LogLevel
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.SearchRequest
import com.lognara.client.data.SearchResponse
import com.lognara.client.data.apiJson
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.encodeToJsonElement

enum class LiveNotice { Lagged, CoreUnavailable, InvalidData }

data class LiveUiState(
    val status: LiveStatus = LiveStatus.Disconnected,
    val events: List<LogEvent> = emptyList(),
    val paused: Boolean = false,
    val pendingCount: Int = 0,
    val skippedBatches: Long = 0,
    val levels: Set<LogLevel> = LogLevel.entries.toSet(),
    val service: String = "",
    val notice: LiveNotice? = null,
    val restoringGap: Boolean = false,
    val gapIncomplete: Boolean = false,
)

class LiveViewModel(private val api: LognaraApi, private val session: DeviceSession) : ViewModel() {
    private val _state = MutableStateFlow(LiveUiState())
    val state = _state.asStateFlow()
    private val buffer = LiveLogBuffer()
    private val controller = LiveStreamController(
        scope = viewModelScope,
        openStream = { listener -> api.openLogsStream(session, listener) },
        checkSession = { api.getMe(session).let { } },
        onStatus = { status ->
            _state.update { it.copy(status = status) }
            viewModelScope.launch(Dispatchers.Main.immediate) { trackGap(status) }
        },
        onEvent = { type, data ->
            viewModelScope.launch(Dispatchers.Main.immediate) { handleEvent(type, data) }
        },
    )

    private val gapLoader = LiveGapLoader { request ->
        // Страницы пропуска не сохраняются и не читаются из кеша: нужны только текущие данные Dock.
        val body = api.authenticated(
            session,
            "POST",
            DeviceApiRoutes.LOG_SEARCH,
            apiJson.encodeToJsonElement(SearchRequest.serializer(), request),
        )
        withContext(Dispatchers.Default) { apiJson.decodeFromString<SearchResponse>(body) }
    }
    private var gapJob: Job? = null
    private var gapSince: Instant? = null
    private var gapLimited = false
    private var streamOpen = false
    private var networkJob: Job? = null

    fun start() {
        controller.start()
        if (networkJob?.isActive == true || api.isLoopback(session)) return
        networkJob = viewModelScope.launch { api.networkChanges.collect { controller.reconnectNow() } }
    }

    fun stop() {
        networkJob?.cancel()
        // Осознанный уход с экрана пропуском не считается.
        streamOpen = false
        controller.stop()
    }

    fun dismissGapNotice() {
        gapLimited = false
        _state.update { it.copy(gapIncomplete = false) }
    }

    fun retry() {
        markGap()
        controller.stop()
        controller.start()
    }

    fun togglePaused() {
        updateBuffer(buffer.setPaused(!_state.value.paused))
    }

    fun setLevel(level: LogLevel, selected: Boolean) {
        _state.update { current ->
            current.copy(levels = if (selected) current.levels + level else current.levels - level)
        }
    }

    fun setService(service: String) {
        _state.update { it.copy(service = service) }
    }

    private fun trackGap(status: LiveStatus) {
        when (status) {
            // Сообщение пришло из потока OkHttp: экран мог уже закрыться.
            LiveStatus.Connected -> if (_state.value.status == LiveStatus.Connected) {
                streamOpen = true
                gapSince?.let(::restoreGap)
            }
            LiveStatus.Reconnecting, LiveStatus.Disconnected -> {
                markGap()
                cancelGapRestore()
            }
            LiveStatus.Connecting, LiveStatus.CoreError -> Unit
        }
    }

    /** Незакрытый пропуск сохраняет исходное начало, даже если связь обрывалась несколько раз. */
    private fun markGap() {
        if (streamOpen && gapSince == null) {
            val now = Instant.now()
            gapSince = minOf(buffer.newestTimestamp() ?: now, now)
        }
        streamOpen = false
    }

    private fun cancelGapRestore() {
        gapJob?.cancel()
        _state.update { it.copy(restoringGap = false) }
    }

    private fun restoreGap(since: Instant) {
        gapJob?.cancel()
        _state.update { it.copy(restoringGap = true) }
        gapJob = viewModelScope.launch {
            val gap = gapLoader.load(since)
            updateBuffer(buffer.restore(gap.events))
            if (gap.outcome != LiveGapOutcome.Failed) gapSince = null
            if (gap.outcome == LiveGapOutcome.Limited) gapLimited = true
            _state.update {
                it.copy(restoringGap = false, gapIncomplete = gapLimited || gap.outcome == LiveGapOutcome.Failed)
            }
        }
    }

    private fun handleEvent(type: String?, data: String) {
        when (val event = parseLiveEvent(type, data)) {
            is ParsedLiveEvent.Logs -> updateBuffer(buffer.append(event.events))
            is ParsedLiveEvent.Lagged -> _state.update {
                it.copy(notice = LiveNotice.Lagged, skippedBatches = event.skippedBatches)
            }
            ParsedLiveEvent.CoreError -> _state.update { it.copy(status = LiveStatus.CoreError, notice = LiveNotice.CoreUnavailable) }
            ParsedLiveEvent.CoreOk -> _state.update { it.copy(status = LiveStatus.Connected, notice = null) }
            ParsedLiveEvent.Invalid -> _state.update { it.copy(notice = LiveNotice.InvalidData) }
            null -> Unit
        }
    }

    private fun updateBuffer(snapshot: LiveBufferSnapshot) {
        _state.update {
            it.copy(events = snapshot.events, paused = snapshot.paused, pendingCount = snapshot.pendingCount)
        }
    }
}
