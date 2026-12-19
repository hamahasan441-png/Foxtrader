package com.foxtrader.app.feature.stronglevel.presentation

import com.foxtrader.app.data.alerts.StrongLevelAlertNotifier
import com.foxtrader.app.data.stronglevel.StrongLevelSettingsStore
import com.foxtrader.app.data.stronglevel.StrongLevelStorage
import com.foxtrader.app.di.IoDispatcher
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.stronglevel.BrokerOffset
import com.foxtrader.app.domain.usecase.stronglevel.ProvisionalTouch
import com.foxtrader.app.domain.usecase.stronglevel.RawM1Candle
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelController
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-side coordinator for Strong Level Breakout + POI.
 *
 * Candle source: [MarketRepository] M1 candles (already UTC epoch millis).
 * The repository exposes single-price candles, so bid is used everywhere and
 * the info panel shows "Bid price only (ask unavailable)".
 *
 * All work runs on the IO dispatcher. No order-execution component is used.
 */
@Singleton
class StrongLevelCoordinator
    @Inject
    constructor(
        private val marketRepository: MarketRepository,
        private val storage: StrongLevelStorage,
        private val notifier: StrongLevelAlertNotifier,
        private val settingsStore: StrongLevelSettingsStore,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + io)
        private val controller = StrongLevelController(
            snapshotStore = storage,
            signalStore = storage,
            notifier = notifier,
            settings = settingsStore.settings.value,
        )
        private val _state = MutableStateFlow(controller.view(StrongLevelViewStateDefault.SYMBOL))
        val state: StateFlow<StrongLevelViewState> = _state.asStateFlow()
        private val liveJobs = HashMap<String, Job>()
        private val lastSeen = HashMap<String, Long>()

        /** Keep controller settings in sync with the persisted user settings. */
        fun applySettings() {
            controller.settings = settingsStore.settings.value
        }

        /** Load up to 75 calendar days of M1 history, then follow live M1 closes. */
        fun start(symbol: String) {
            val key = symbol.uppercase()
            scope.launch {
                applySettings()
                marketRepository.refreshCandles(key, Timeframe.M1, HISTORY_BARS)
                val sourced = marketRepository.getSourcedCandles(key, Timeframe.M1)
                val real = realCandles(sourced)
                if (real.isNotEmpty()) {
                    controller.loadHistory(
                        symbol = key,
                        raw = real.map { it.toRaw() },
                        // Repository candles are already UTC epoch milliseconds.
                        brokerOffset = BrokerOffset.Fixed(0),
                        sourceClockIsUtc = true,
                    )
                    lastSeen[key] = real.last().timestamp
                }
                _state.value = controller.view(key)
                observeLive(key)
            }
        }

        /** Re-evaluate freshness (call from a periodic tick while the pane is visible). */
        fun tick(symbol: String) {
            scope.launch {
                _state.value = controller.refreshFeedState(symbol.uppercase())
            }
        }

        /** Re-publish the view after settings change. */
        fun refreshView(symbol: String) {
            scope.launch {
                applySettings()
                _state.value = controller.view(symbol.uppercase())
            }
        }

        fun refresh(symbol: String) {
            start(symbol)
        }

        fun provisionalTouch(symbol: String, livePrice: Double): ProvisionalTouch? =
            controller.provisionalTouch(symbol, livePrice)

        private fun observeLive(symbol: String) {
            liveJobs.remove(symbol)?.cancel()
            liveJobs[symbol] = scope.launch {
                marketRepository.observeSourcedCandles(symbol, Timeframe.M1).collect { sourced ->
                    if (sourced.isSynthetic) return@collect
                    val closed = closedCandles(sourced.candles)
                    if (closed.isEmpty()) return@collect
                    applySettings()
                    val last = lastSeen[symbol] ?: 0L
                    for (c in closed) {
                        if (c.timestamp <= last) continue
                        controller.onLiveCandle(
                            symbol = symbol,
                            raw = c.toRaw(),
                            brokerOffset = BrokerOffset.Fixed(0),
                            sourceClockIsUtc = true,
                            nowWallMs = System.currentTimeMillis(),
                        )
                        lastSeen[symbol] = c.timestamp
                    }
                    _state.value = controller.view(symbol)
                }
            }
        }

        /**
         * A candle is closed when a newer candle exists after it. The last element
         * of the observed series may still be forming, so it is not fed.
         */
        private fun closedCandles(candles: List<Candle>): List<Candle> {
            if (candles.size < 2) return emptyList()
            return candles.subList(0, candles.size - 1)
        }

        private fun realCandles(sourced: SourcedCandles): List<Candle> =
            if (sourced.isSynthetic) emptyList() else sourced.candles

        private fun Candle.toRaw(): RawM1Candle = RawM1Candle(
            timeMs = timestamp,
            openBid = open,
            highBid = high,
            lowBid = low,
            closeBid = close,
        )

        private companion object {
            /** 75 calendar days of M1 candles (full-history target). */
            const val HISTORY_BARS = 75 * 24 * 60
        }
    }

private object StrongLevelViewStateDefault {
    const val SYMBOL = "XAUUSD"
}
