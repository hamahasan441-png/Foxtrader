package com.foxtrader.app.domain.usecase.stronglevel

import kotlin.math.abs

/** Signals recorded by earlier chart scans and the span of candles those scans already judged. */
data class StrongLevelScanHistory(
    val signals: List<StrongLevelSignal>,
    val coveredFromUtcMs: Long,
    val coveredUntilUtcMs: Long,
)

/** Result of running the strategy over the chart's own candles. */
data class StrongLevelChartScan(
    val symbol: String,
    val barMinutes: Int,
    val candleCount: Int,
    val levels: List<StrongLevel>,
    val pois: List<StrongLevelPoi>,
    val history: StrongLevelScanHistory,
    val currentAtr: Double,
    val lastPrice: Double,
    val v2: StrongLevelV2Result = StrongLevelV2Result(),
)

/** Measured result of the closed trades on the chart. Gross: spread and costs are not included. */
data class StrongLevelTradeStats(val closed: Int, val wins: Int, val netR: Double) {
    val winPercent: Double get() = if (closed == 0) 0.0 else 100.0 * wins / closed

    companion object {
        fun of(signals: List<StrongLevelSignal>): StrongLevelTradeStats {
            val results = signals.filter { it.status == SignalStatus.OK && it.taken }.mapNotNull { it.rGross }
            return StrongLevelTradeStats(results.size, results.count { it > 0.0 }, results.sum())
        }
    }
}

/**
 * Runs the unchanged Strong Level rules over the last [MAX_CANDLES] closed
 * chart candles.
 *
 * The M1 study needs at least 15 days of M1 history and reaches back 75 days.
 * The scan needs neither: it gives levels, zones and trades as soon as the
 * chart has candles, and on longer timeframes it reaches much further back.
 * It sees less detail inside each candle, so where the M1 study has judged a
 * period its signals are used instead (see [merge]). Scans never send alerts.
 */
object StrongLevelChartScanner {
    const val MAX_CANDLES = 5_000

    /**
     * @param candles closed candles of [barMinutes] minutes, oldest first.
     * @param previous what earlier scans recorded. Those signals are kept even
     *   after their candles leave the window, and the span they covered is not
     *   judged again: only outcomes that were still missing are added.
     */
    fun scan(
        symbol: String,
        barMinutes: Int,
        candles: List<RawM1Candle>,
        previous: StrongLevelScanHistory? = null,
        previousV2: StrongLevelV2Result = StrongLevelV2Result(),
    ): StrongLevelChartScan? {
        val config = StrongLevelConfig.forBars(barMinutes)
        val valid = StrongLevelCandleAdapter.adapt(
            symbol = symbol,
            raw = candles.takeLast(MAX_CANDLES),
            brokerOffset = BrokerOffset.Fixed(0),
            sourceClockIsUtc = true,
        ).candles
        if (valid.size < 2) return null
        val engine = StrongLevelEngine(symbol, config)
        engine.feedClosedCandles(valid)

        val from = valid.first().timeUtcMs
        // The engine judges a candle when the next one closes, so the newest is still pending.
        val until = valid[valid.size - 2].timeUtcMs
        val found = engine.signals().map { it.copy(barMinutes = barMinutes) }
        val kept = previous?.signals.orEmpty().map { closeIfHit(it, valid, config) }
        val added = found.filter {
            previous == null || it.timeUtcMs > previous.coveredUntilUtcMs || it.timeUtcMs < previous.coveredFromUtcMs
        }
        val history = StrongLevelScanHistory(
            signals = StrongLevelSignalHistory.merge(kept, added),
            coveredFromUtcMs = minOf(from, previous?.coveredFromUtcMs ?: from),
            coveredUntilUtcMs = maxOf(until, previous?.coveredUntilUtcMs ?: until),
        )
        return StrongLevelChartScan(
            symbol = symbol,
            barMinutes = barMinutes,
            candleCount = valid.size,
            levels = engine.levels(),
            pois = engine.pois(),
            history = history,
            currentAtr = engine.currentAtr,
            lastPrice = engine.lastClose,
            v2 = StrongLevelV2.analyse(barMinutes, valid, history.signals, previousV2),
        )
    }

    /** Close a recorded open trade with its own frozen SL and TP and the engine's exit rule. */
    internal fun closeIfHit(
        signal: StrongLevelSignal,
        candles: List<M1Candle>,
        config: StrongLevelConfig,
    ): StrongLevelSignal {
        if (!signal.isOpen) return signal
        for (candle in candles) {
            if (candle.timeUtcMs <= signal.timeUtcMs) continue
            val exit = StrongLevelEngine.exitOnCandle(
                side = signal.side,
                signalTimeUtcMs = signal.timeUtcMs,
                sl = signal.sl,
                tp = signal.tp,
                candle = candle,
                afterEntryCandle = true,
                maxHoldMinutes = config.maxHoldMinutes,
            ) ?: continue
            val d = if (signal.side == SignalSide.BUY) 1.0 else -1.0
            return signal.copy(
                exitTimeUtcMs = candle.timeUtcMs,
                exitPrice = exit.price,
                exitReason = exit.reason,
                rGross = d * (exit.price - signal.entry) / abs(signal.entry - signal.sl),
            )
        }
        return signal
    }

    /**
     * Adds a chart scan to the M1 study's view. The M1 study wins for every
     * period it can judge: from its first candle plus its 15-day warm-up. The
     * scan supplies the trades before that, or everything while M1 is not ready.
     */
    fun merge(view: StrongLevelViewState, scan: StrongLevelChartScan?): StrongLevelViewState {
        if (scan == null || !view.supportedSymbol || !scan.symbol.equals(view.symbol, ignoreCase = true)) return view
        val barMs = scan.barMinutes * StrongLevelEngine.MINUTE_MS
        val m1From = view.historyFromUtcMs?.takeIf { !view.insufficientData }
            ?.plus(StrongLevelConfig.STRATEGY_DEFAULTS.minHistoryDays * DAY_MS)
        val recorded = view.signals.mapTo(HashSet()) { Math.floorDiv(it.timeUtcMs, barMs) to it.side }
        val older = scan.history.signals.filter {
            (m1From == null || it.timeUtcMs < m1From) && (Math.floorDiv(it.timeUtcMs, barMs) to it.side) !in recorded
        }
        val merged = view.copy(
            signals = StrongLevelSignalHistory.merge(view.signals, older),
            scanCandles = scan.candleCount,
            scanBarMinutes = scan.barMinutes,
        )
        if (!view.insufficientData) return merged
        return merged.copy(
            levels = scan.levels,
            pois = scan.pois,
            openSignal = view.openSignal ?: merged.signals.lastOrNull { it.isOpen },
            currentAtr = scan.currentAtr,
            lastPrice = scan.lastPrice.takeIf { it.isFinite() } ?: view.lastPrice,
        )
    }

    private const val DAY_MS = 86_400_000L
}
