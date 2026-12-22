package com.lognara.client.ui.screens.metrics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lognara.client.data.ApiException
import com.lognara.client.data.DeviceApiRoutes
import com.lognara.client.data.DeviceJsonResult
import com.lognara.client.data.DeviceSession
import com.lognara.client.data.MetricFavoritesResponse
import com.lognara.client.data.MetricKey
import com.lognara.client.data.MetricLookupRequest
import com.lognara.client.data.MetricSource
import com.lognara.client.data.MetricSourcesResponse
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.SeriesMetric
import com.lognara.client.data.SeriesMetricsResponse
import com.lognara.client.data.SeriesQuery
import com.lognara.client.data.SeriesReply
import com.lognara.client.data.apiJson
import com.lognara.client.ui.screens.data.DataLoadState
import com.lognara.client.ui.screens.data.DataRange
import com.lognara.client.ui.screens.data.TimeWindow
import com.lognara.client.ui.screens.data.failed
import com.lognara.client.ui.screens.data.loaded
import com.lognara.client.ui.screens.data.startLoading
import com.lognara.client.ui.screens.data.timeWindow
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.encodeToJsonElement

data class FavoriteMetric(val key: MetricKey, val metric: SeriesMetric?)

data class MetricsOverview(val favorites: List<FavoriteMetric>, val sources: List<MetricSource>)

/** [refreshKey] растёт при обновлении экрана, чтобы мини-графики обновились вместе с ним. */
data class MetricsUiState(val miniRange: DataRange = DataRange.TwentyFourHours, val refreshKey: Int = 0)

fun seriesStepSeconds(range: DataRange): Long = when (range) {
    DataRange.FifteenMinutes -> 10
    DataRange.OneHour -> 60
    DataRange.TwentyFourHours -> 1_800
    DataRange.SevenDays -> 3_600
}

fun buildSeriesQuery(
    metric: SeriesMetric,
    window: TimeWindow,
    range: DataRange,
    split: String = "none",
    environment: String = "",
): SeriesQuery = SeriesQuery(
    server = metric.server,
    origin = metric.origin,
    service = metric.service,
    name = metric.name,
    from = window.from,
    to = window.to,
    step_seconds = seriesStepSeconds(range),
    split = split,
    environment = environment.takeIf(String::isNotBlank),
)

data class ChartScale(val minimum: Double, val maximum: Double)

fun chartScale(values: List<Double?>): ChartScale? {
    val finite = values.filterNotNull().filter(Double::isFinite)
    if (finite.isEmpty()) return null
    val minimum = finite.minOrNull() ?: return null
    val maximum = finite.maxOrNull() ?: return null
    if (minimum != maximum) return ChartScale(minimum, maximum)
    val padding = if (minimum == 0.0) 1.0 else kotlin.math.abs(minimum) * 0.05
    return ChartScale(minimum - padding, maximum + padding)
}

class MetricsViewModel(private val api: LognaraApi, private val session: DeviceSession) : ViewModel() {
    private val _overview = MutableStateFlow<DataLoadState<MetricsOverview>>(DataLoadState.Loading)
    val overview = _overview.asStateFlow()

    private val _selectedSource = MutableStateFlow<MetricSource?>(null)
    val selectedSource = _selectedSource.asStateFlow()

    private val _catalog = MutableStateFlow<DataLoadState<List<SeriesMetric>>>(DataLoadState.Content(emptyList()))
    val catalog = _catalog.asStateFlow()

    private val _state = MutableStateFlow(MetricsUiState())
    val state = _state.asStateFlow()

    /** Метка держится до успешной загрузки, чтобы повторы не начинали отсчёт задержки заново. */
    private val _previewsAwaitingDock = MutableStateFlow<Set<String>>(emptySet())
    val previewsAwaitingDock = _previewsAwaitingDock.asStateFlow()

    private val previewSemaphore = Semaphore(2)
    private var overviewJob: Job? = null
    private var catalogJob: Job? = null

    init {
        reload()
    }

    fun setMiniRange(range: DataRange) {
        _state.value = _state.value.copy(miniRange = range)
    }

    fun selectSource(source: MetricSource?) {
        val sameSource = _selectedSource.value == source
        _selectedSource.value = source
        if (source == null) {
            catalogJob?.cancel()
            _catalog.value = DataLoadState.Content(emptyList())
        } else {
            loadCatalog(source, sameSource)
        }
    }

    fun setPreviewAwaitingDock(metric: String, awaiting: Boolean) {
        _previewsAwaitingDock.update { if (awaiting) it + metric else it - metric }
    }

    fun reload() {
        overviewJob?.cancel()
        _overview.value = _overview.value.startLoading(sameRequest = true)
        _state.value = _state.value.copy(refreshKey = _state.value.refreshKey + 1)
        reloadCatalog()
        overviewJob = viewModelScope.launch {
            try {
                val favoritesResult = api.authenticatedJsonWithRequest<MetricFavoritesResponse>(
                    session,
                    "GET",
                    DeviceApiRoutes.FAVORITES,
                )
                val favorites = favoritesResult.value.keys
                val foundResult = if (favorites.isEmpty()) {
                    null
                } else {
                    api.authenticatedJsonWithRequest<SeriesMetricsResponse>(
                        session,
                        "POST",
                        DeviceApiRoutes.SERIES_LOOKUP,
                        apiJson.encodeToJsonElement(MetricLookupRequest.serializer(), MetricLookupRequest(favorites)),
                        rollingWindow = false,
                    )
                }
                val found = foundResult?.value?.metrics.orEmpty().associateBy(::metricIdentity)
                val sourcesResult = api.authenticatedJsonWithRequest<MetricSourcesResponse>(
                    session,
                    "GET",
                    DeviceApiRoutes.SERIES_SOURCES,
                )
                val sources = sourcesResult.value.sources
                _overview.value = _overview.value.loaded(
                    MetricsOverview(
                        favorites = favorites.map { key -> FavoriteMetric(key, found[metricIdentity(key)]) },
                        sources = sources.sortedWith(compareBy(MetricSource::server, MetricSource::service)),
                    ),
                    listOfNotNull(favoritesResult.snapshot, foundResult?.snapshot, sourcesResult.snapshot),
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: ApiException.Unauthorized) {
                return@launch
            } catch (exception: Exception) {
                _overview.value = _overview.value.failed(exception)
            }
        }
    }

    fun reloadCatalog() {
        _selectedSource.value?.let { loadCatalog(it, sameSource = true) }
    }

    internal suspend fun loadPreview(metric: SeriesMetric, range: DataRange): DeviceJsonResult<SeriesReply> = previewSemaphore.withPermit {
        val window = timeWindow(range)
        val query = buildSeriesQuery(metric, window, range)
        api.authenticatedJsonWithRequest(
            session,
            "POST",
            DeviceApiRoutes.SERIES_QUERY,
            apiJson.encodeToJsonElement(SeriesQuery.serializer(), query),
        )
    }

    private fun loadCatalog(source: MetricSource, sameSource: Boolean) {
        catalogJob?.cancel()
        _catalog.value = _catalog.value.startLoading(sameSource)
        catalogJob = viewModelScope.launch {
            try {
                val response = api.authenticatedJsonWithRequest<SeriesMetricsResponse>(
                    session,
                    "GET",
                    DeviceApiRoutes.seriesList(source.server, source.service),
                )
                _catalog.value = _catalog.value.loaded(response.value.metrics, listOf(response.snapshot))
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: ApiException.Unauthorized) {
                return@launch
            } catch (exception: Exception) {
                _catalog.value = _catalog.value.failed(exception)
            }
        }
    }
}

internal fun metricIdentity(metric: MetricKey): String = "${metric.server}\u0000${metric.service}\u0000${metric.name}\u0000${metric.origin}"
internal fun metricIdentity(metric: SeriesMetric): String = "${metric.server}\u0000${metric.service}\u0000${metric.name}\u0000${metric.origin}"

data class MetricDetailsUiState(
    val metric: DataLoadState<SeriesMetric?> = DataLoadState.Loading,
    val chart: DataLoadState<SeriesReply> = DataLoadState.Loading,
    val range: DataRange = DataRange.TwentyFourHours,
    val split: String = "none",
    val environment: String = "",
)

class MetricDetailsViewModel(
    private val api: LognaraApi,
    private val session: DeviceSession,
    private val key: MetricKey,
) : ViewModel() {
    private val _state = MutableStateFlow(MetricDetailsUiState())
    val state = _state.asStateFlow()
    private var loadedChart: Triple<DataRange, String, String>? = null
    private var metricJob: Job? = null
    private var chartJob: Job? = null

    init {
        loadMetric()
    }

    fun retryMetric() = loadMetric()

    fun retryChart() {
        val metric = (_state.value.metric as? DataLoadState.Content)?.value ?: return
        loadChart(metric)
    }

    fun setRange(range: DataRange) {
        if (_state.value.range == range) return
        _state.value = _state.value.copy(range = range)
        reloadForCurrentMetric()
    }

    fun setSplit(split: String) {
        if (_state.value.split == split) return
        _state.value = _state.value.copy(split = split)
        reloadForCurrentMetric()
    }

    fun setEnvironment(environment: String) {
        if (_state.value.environment == environment) return
        _state.value = _state.value.copy(environment = environment)
        reloadForCurrentMetric()
    }

    private fun reloadForCurrentMetric() {
        val metric = (_state.value.metric as? DataLoadState.Content)?.value
        if (metric != null) loadChart(metric)
    }

    private fun loadMetric() {
        metricJob?.cancel()
        chartJob?.cancel()
        _state.value = _state.value.copy(metric = _state.value.metric.startLoading(sameRequest = true))
        metricJob = viewModelScope.launch {
            try {
                val response = api.authenticatedJsonWithRequest<SeriesMetricsResponse>(
                    session,
                    "POST",
                    DeviceApiRoutes.SERIES_LOOKUP,
                    apiJson.encodeToJsonElement(MetricLookupRequest.serializer(), MetricLookupRequest(listOf(key))),
                    rollingWindow = false,
                )
                val metric = response.value.metrics.singleOrNull {
                    it.server == key.server && it.service == key.service && it.name == key.name && it.origin == key.origin
                }
                _state.value = _state.value.copy(metric = _state.value.metric.loaded(metric, listOf(response.snapshot)))
                reloadForCurrentMetric()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: ApiException.Unauthorized) {
                return@launch
            } catch (exception: Exception) {
                _state.value = _state.value.copy(metric = _state.value.metric.failed(exception))
                reloadForCurrentMetric()
            }
        }
    }

    private fun loadChart(metric: SeriesMetric) {
        chartJob?.cancel()
        val current = _state.value
        val request = buildSeriesQuery(
            metric,
            timeWindow(current.range),
            current.range,
            split = current.split,
            environment = current.environment,
        )
        val chartQuery = Triple(current.range, current.split, current.environment)
        _state.value = current.copy(chart = current.chart.startLoading(chartQuery == loadedChart))
        loadedChart = chartQuery
        chartJob = viewModelScope.launch {
            try {
                val chart = api.authenticatedJsonWithRequest<SeriesReply>(
                    session,
                    "POST",
                    DeviceApiRoutes.SERIES_QUERY,
                    apiJson.encodeToJsonElement(SeriesQuery.serializer(), request),
                )
                _state.value = _state.value.copy(chart = _state.value.chart.loaded(chart.value, listOf(chart.snapshot)))
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: ApiException.Unauthorized) {
                return@launch
            } catch (exception: Exception) {
                _state.value = _state.value.copy(chart = _state.value.chart.failed(exception))
            }
        }
    }
}
