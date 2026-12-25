package com.foxtrader.app.feature.deepnumerology.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.foxtrader.app.data.deepnumerology.DeepNumerologyStorage
import com.foxtrader.app.di.IoDispatcher
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyAnalysis
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyArchive
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyEngine
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologySettings
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyResearch
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyResearchLoop
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologySpec
import com.foxtrader.app.domain.usecase.deepnumerology.ResearchReport
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.feature.highwin.presentation.ClosedCandleFeed
import com.foxtrader.app.feature.highwin.presentation.HighWinSource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

data class DeepNumerologyState(
    val symbol: String = "",
    val timeframe: String = "",
    val analysis: DeepNumerologyAnalysis? = null,
    val source: HighWinSource = HighWinSource(),
    val research: ResearchReport? = null,
    val researchRuns: Int = 0,
    /** Length of one bar of the analysed timeframe, in milliseconds. */
    val barMs: Long = 0L,
) {
    /** True only while the feed reports LIVE data; stale or cached data never shows actionable signals. */
    val actionable: Boolean get() = source.actionable && source.error == null
}

/**
 * Loads closed candles of the chart's symbol and timeframe, runs the Deep
 * Numerology V3 scan on them while the study is on, and stores every record.
 *
 * - The feed reports the freshness state before the scan, so a scan of stale
 *   data is never tagged LIVE.
 * - The archive is parsed once per symbol/timeframe/provider run and written
 *   only when its content key changes (no full-file rewrite on every bar).
 * - Research (engines 19 and 20) runs on the IO dispatcher only when enabled,
 *   inside its budget, and never feeds live signals. Rejected candidates are
 *   added to the persistent Negative Knowledge Registry.
 * Signals only: nothing here can place an order or send an alert.
 */
@HiltViewModel
class DeepNumerologyViewModel
    @Inject
    constructor(
        private val repository: MarketRepository,
        private val storage: DeepNumerologyStorage,
        private val appPreferences: AppPreferences,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : ViewModel() {
        private val _state = MutableStateFlow(DeepNumerologyState())
        val state: StateFlow<DeepNumerologyState> = _state.asStateFlow()
        val settings: StateFlow<DeepNumerologySettings> = storage.settings

        private var job: Job? = null
        private var key: String? = null
        private var researchRuns = 0
        private var lastResearchKey: String? = null
        private val researchTrigger = MutableStateFlow(0)
        private var researchReset = false

        fun start(newSymbol: String, newTimeframe: Timeframe) {
            val newKey = "$newSymbol|${newTimeframe.name}"
            if (key == newKey && job?.isActive == true) return
            stop()
            key = newKey
            job = viewModelScope.launch(io) {
                appPreferences.dataProvider.collectLatest { provider -> run(newSymbol, newTimeframe, provider) }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
        }

        fun updateSettings(transform: (DeepNumerologySettings) -> DeepNumerologySettings) {
            storage.updateSettings(transform)
        }

        /** Run one extra research experiment now, inside the same session budget rules. */
        fun runResearchNow() {
            researchReset = true
            researchTrigger.value = researchTrigger.value + 1
        }

        private suspend fun run(symbol: String, timeframe: Timeframe, provider: DataProvider) = coroutineScope {
            val tf = timeframe.label
            if (timeframe !in SUPPORTED) {
                _state.value = DeepNumerologyState(
                    symbol = symbol,
                    timeframe = tf,
                    source = HighWinSource(loading = false, error = "Deep Numerology works on M1 to D1 time bars."),
                    barMs = 0L,
                )
                return@coroutineScope
            }
            val barMs = timeframe.minutes * 60_000L
            val cachedResearch = storage.loadResearch(symbol, tf, provider)
            _state.value = DeepNumerologyState(symbol = symbol, timeframe = tf, research = cachedResearch, barMs = barMs)
            val feed = ClosedCandleFeed(repository, symbol, timeframe, NumerologySpec.MAX_BARS)
            val lock = Mutex()
            // Loaded once per run; later scans merge into memory and only write when something changed.
            var previousArchive = storage.load(symbol, tf, provider)
            var lastSavedArchiveKey: String? = null

            suspend fun analyseNow() = lock.withLock {
                val candles = feed.candles
                if (candles.size < NumerologySpec.MIN_BARS) return@withLock
                val cfg = storage.settings.value.sanitized()
                if (researchReset) {
                    researchReset = false
                    lastResearchKey = null
                    researchRuns = 0
                }
                var research = _state.value.research
                if (cfg.researchEnabled && researchRuns < cfg.budget.maxRunsPerSession) {
                    val researchKey = listOf(
                        provider.name, symbol, tf, candles.size.toString(), candles.last().timestamp.toString(),
                        cfg.budget.seed.toString(), cfg.budget.maxDatasetBars.toString(), cfg.budget.maxEvaluations.toString(),
                    ).joinToString("|")
                    if (researchKey != lastResearchKey) {
                        research = NumerologyResearch.run(candles, cfg)
                        lastResearchKey = researchKey
                        researchRuns++
                        storage.saveResearch(symbol, tf, provider, research)
                        val registry = NumerologyResearchLoop.registerRejected(
                            research,
                            storage.loadNegativeKnowledge(symbol, tf, provider),
                        )
                        storage.saveNegativeKnowledge(symbol, tf, provider, registry)
                    }
                } else if (!cfg.researchEnabled) {
                    research = null
                    lastResearchKey = null
                }
                val researchNow = research
                val liveActionable = _state.value.actionable
                val analysis = DeepNumerologyEngine.analyse(
                    symbol = symbol,
                    timeframeLabel = tf,
                    provider = provider.name,
                    candles = candles,
                    barMs = barMs,
                    settings = cfg,
                    previous = previousArchive,
                    // Stale or cached data can only add historical records, never LIVE ones.
                    preferLiveKind = liveActionable,
                    research = researchNow,
                )
                val merged = DeepNumerologyArchive(analysis.signals, analysis.forecasts)
                previousArchive = merged
                val archiveKey = archiveKey(merged)
                if (archiveKey != lastSavedArchiveKey) {
                    storage.save(symbol, tf, provider, merged)
                    lastSavedArchiveKey = archiveKey
                }
                _state.update { it.copy(analysis = analysis, research = researchNow, researchRuns = researchRuns) }
            }

            launch { feed.follow({ s -> _state.update { it.copy(source = s) } }) { analyseNow() } }
            // A settings change recomputes from the cached candles at once.
            launch { storage.settings.drop(1).collectLatest { analyseNow() } }
            launch { researchTrigger.drop(1).collectLatest { analyseNow() } }
        }

        private fun archiveKey(archive: DeepNumerologyArchive): String {
            val lastSignal = archive.signals.lastOrNull()
            val open = archive.signals.count { it.isOpen }
            val lastForecast = archive.forecasts.lastOrNull()
            return listOf(
                archive.signals.size, open, lastSignal?.id, lastSignal?.outcome, lastSignal?.resolvedAtMs,
                archive.forecasts.size, lastForecast?.id, lastForecast?.resolved,
            ).joinToString("|")
        }

        private companion object {
            val SUPPORTED = setOf(Timeframe.M1, Timeframe.M5, Timeframe.M15, Timeframe.M30, Timeframe.H1, Timeframe.H4, Timeframe.D1)
        }
    }
