package com.foxtrader.app.feature.sweephunter.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.foxtrader.app.data.highwin.HighWinSettingsStore
import com.foxtrader.app.data.sweephunter.SweepHunterStorage
import com.foxtrader.app.di.IoDispatcher
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.sweephunter.SweepAnalysis
import com.foxtrader.app.domain.usecase.sweephunter.SweepHunterEngine
import com.foxtrader.app.domain.usecase.sweephunter.SweepMode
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

data class SweepHunterState(
    val symbol: String = "",
    val analysis: SweepAnalysis = SweepAnalysis(),
    val m15: HighWinSource = HighWinSource(),
    val d1: HighWinSource = HighWinSource(),
)

/**
 * Loads its own M15 and D1 candles of the chart's symbol, whatever the chart
 * timeframe is, and judges every newly closed candle while the indicator is on.
 * Signals only: nothing here sends alerts or orders.
 */
@HiltViewModel
class SweepHunterViewModel
    @Inject
    constructor(
        private val repository: MarketRepository,
        private val storage: SweepHunterStorage,
        private val accountStore: HighWinSettingsStore,
        private val appPreferences: AppPreferences,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : ViewModel() {
        private val _state = MutableStateFlow(SweepHunterState())
        val state: StateFlow<SweepHunterState> = _state.asStateFlow()
        val modes: StateFlow<Set<SweepMode>> = storage.modes

        /** Balance, risk and spread are shared with High Win, so they are entered once. */
        val account: StateFlow<HighWinSettings> = accountStore.settings

        private var job: Job? = null
        private var symbol: String? = null

        fun start(newSymbol: String) {
            if (symbol == newSymbol && job?.isActive == true) return
            stop()
            symbol = newSymbol
            job = viewModelScope.launch(io) {
                appPreferences.dataProvider.collectLatest { provider -> run(newSymbol, provider) }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
        }

        fun setModes(modes: Set<SweepMode>) = storage.setModes(modes)

        fun updateAccount(transform: (HighWinSettings) -> HighWinSettings) = accountStore.update(transform)

        private suspend fun run(symbol: String, provider: DataProvider) = coroutineScope {
            // Recorded trades are on the chart at once, before any download.
            val recorded = SweepMode.entries.mapNotNull { mode -> storage.load(mode, symbol, provider)?.let { mode to it } }.toMap()
            _state.value = SweepHunterState(symbol, SweepAnalysis(recorded))
            val m15 = ClosedCandleFeed(repository, symbol, Timeframe.M15, SweepHunterEngine.MAX_CANDLES)
            val d1 = ClosedCandleFeed(repository, symbol, Timeframe.D1, HighWinEngine.MAX_DAYS)
            val lock = Mutex()
            suspend fun analyse() = lock.withLock {
                val old = _state.value.analysis.histories
                val new = SweepHunterEngine.analyse(m15.candles, d1.candles, old)
                new.histories.forEach { (mode, history) -> if (history != old[mode]) storage.save(mode, symbol, provider, history) }
                _state.update { it.copy(analysis = new) }
            }
            launch { m15.follow({ s -> _state.update { it.copy(m15 = s) } }) { analyse() } }
            launch { d1.follow({ s -> _state.update { it.copy(d1 = s) } }) { analyse() } }
        }
    }
