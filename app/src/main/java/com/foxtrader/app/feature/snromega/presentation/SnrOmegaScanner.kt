package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.di.DefaultDispatcher
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.snromega.SnrExecutionGate
import com.foxtrader.app.domain.usecase.snromega.SnrModelCard
import com.foxtrader.app.domain.usecase.snromega.SnrModelRegistry
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import com.foxtrader.app.domain.usecase.snromega.SnrScope
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * SNR OMEGA for the watchlist scanner: same engine, same history, same rules as
 * the chart. It reports only a setup whose bar has just closed and it neither
 * stores nor announces anything. That stays with the chart.
 */
class SnrOmegaScanner @Inject constructor(
    private val engine: SnrOmegaEngine,
    private val history: SnrOmegaHistoryProvider,
    private val preferences: AppPreferences,
    @DefaultDispatcher private val dispatcher: CoroutineDispatcher,
) {
    data class Hit(val signal: SnrSignal, val card: SnrModelCard)

    /** @return null when the indicator is off, history is missing, or there is no setup now. */
    suspend fun scan(symbol: String, timeframe: Timeframe, now: Long = System.currentTimeMillis()): Hit? {
        val config = preferences.snrOmegaConfig.value
        if (!config.enabled) return null
        val key = SnrSeriesKey(preferences.dataProvider.value.name, symbol, timeframe)
        // The scanner holds no candles of its own, so a scan always asks for the newest ones.
        history.load(key, now)
        val ready = history.current(key, emptyList(), now) as? SnrHistory.Ready ?: return null
        return withContext(dispatcher) {
            val analysis = engine.analyze(symbol, key.provider, timeframe, ready.candles, config, SnrScope.SCANNER) { ensureActive() }
            SnrExecutionGate.judge(analysis, timeframe, now, config).freshSignal?.let { signal ->
                Hit(
                    signal,
                    SnrModelRegistry.cardFor(symbol, timeframe, analysis.engineVersion, analysis.modelVersion, analysis.configVersion),
                )
            }
        }
    }
}
