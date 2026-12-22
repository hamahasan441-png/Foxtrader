package com.foxtrader.app.feature.stronglevel.presentation

import androidx.lifecycle.ViewModel
import com.foxtrader.app.data.stronglevel.StrongLevelSettingsStore
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class StrongLevelViewModel
    @Inject
    constructor(
        private val coordinator: StrongLevelCoordinator,
        private val settingsStore: StrongLevelSettingsStore,
    ) : ViewModel() {
        val state: StateFlow<StrongLevelViewState> = coordinator.state
        val settings: StateFlow<StrongLevelSettings> = settingsStore.settings

        private var loadedSymbol: String? = null

        fun load(symbol: String, timeframe: Timeframe) {
            coordinator.setChartTimeframe(timeframe)
            val key = symbol.uppercase()
            if (loadedSymbol == key) return
            loadedSymbol = key
            coordinator.start(key)
        }

        fun tick(symbol: String) = coordinator.tick(symbol)

        fun updateSettings(transform: (StrongLevelSettings) -> StrongLevelSettings) {
            settingsStore.update(transform)
            coordinator.applySettings()
            loadedSymbol?.let { coordinator.refreshView(it) }
        }

        fun toggleSymbol(symbol: StrongLevelSymbol) = updateSettings { s ->
            val next = if (symbol in s.symbols) s.symbols - symbol else s.symbols + symbol
            // XAUUSD stays the default; an empty symbol set would silently disable everything.
            s.copy(symbols = next.ifEmpty { setOf(StrongLevelSymbol.XAUUSD) })
        }
    }
