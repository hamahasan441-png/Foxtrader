package com.foxtrader.app.domain.usecase.stronglevel

import kotlin.math.abs

/** Which rule set opened a trade. */
enum class StrongLevelStrategy(val label: String) {
    /** The original strategy. The only one that sends alerts. */
    V1("V1"),

    /** V1 entry, only with the H4 trend and without a divergence against the break. */
    V2_TREND("V2"),

    /** LiT: accepted break, sweep of the inducement (IDM) pullback, then entry with the break. Only with the H1 trend. */
    V2_LIT("LiT"),

    /** V1 entry with the H4 and H1 trend and no H4 divergence against it, a stop sized by the M5 ATR and a short holding time. */
    V2_SCALP("Scalp"),

    /** V1 entry with only the M15 trend and no M15 divergence against it. M1 ATR stop with a minimum size. */
    V2_M1("M1"),
}

/** The steps that led to a LiT entry, for drawing. */
data class StrongLevelLitMarks(
    /** Close of the M15 candle that accepted the break (BOS). */
    val breakTimeUtcMs: Long,
    val idmTimeUtcMs: Long,
    val idmPrice: Double,
    /** M5 candle with the extreme of the IDM sweep. */
    val sweepTimeUtcMs: Long,
)

/** A level that was poked through and closed back. A mark only: tested as an entry it loses money. */
data class StrongLevelSweep(
    val timeUtcMs: Long,
    /** Close of the M15 candle that confirmed it. */
    val confirmedUtcMs: Long,
    val level: Double,
    val extreme: Double,
    /** Side of the failed break. */
    val side: SignalSide,
)

/** Trend of one timeframe at the last closed candle: +1 up, -1 down, 0 unclear. */
data class StrongLevelTrend(val timeframe: PoiTimeframe, val direction: Int)

/** V2 trades recorded so far, one history per strategy, and the sweeps in the analysed window. */
data class StrongLevelV2Result(
    val trend: StrongLevelScanHistory? = null,
    val lit: StrongLevelScanHistory? = null,
    val scalp: StrongLevelScanHistory? = null,
    val m1: StrongLevelScanHistory? = null,
    val sweeps: List<StrongLevelSweep> = emptyList(),
    /** M15, H1 and H4. Timeframes without enough history are left out. */
    val trends: List<StrongLevelTrend> = emptyList(),
)

/**
 * V2 of the Strong Level strategy. It runs beside V1 on the level touches V1
 * found, changes nothing in V1 and never sends alerts.
 *
 * Every decision at a time uses only candles closed by then. Recorded trades
 * are kept as first shown; later runs only add missing outcomes and new trades.
 */
object StrongLevelV2 {
    const val INFO: String =
        "V2, LiT, Scalp and M1 are experimental and send no alerts. Tested on XAUUSD M1 with \$0.30 cost per trade, " +
            "2015–2021 and 2023–2025. " +
            "V1: 38% winners, +0.10R average and 43%, +0.37R. " +
            "V2 (H4 trend, no divergence against the break): 41%, +0.23R and 46%, +0.48R. " +
            "LiT (H1 trend, break, IDM sweep, entry, 1.5R target): 54%, +0.23R and 59%, +0.41R, with far fewer trades. " +
            "Scalp (H4 and H1 trend, no H4 divergence against it, M5 stop, at most 6 hours): 41%, +0.17R and 39%, +0.26R. " +
            "Scalp stops are small, so costs matter most: at \$0.80 per trade it lost money in 2015–2021. " +
            "M1 (M15 trend only, M1 stop of at least \$5, at most 6 hours): 46%, +0.06R and 42%, +0.31R. " +
            "Without that minimum stop M1 lost money, because the cost was too large a part of the risk. " +
            "V1, V2, Scalp and M1 often enter on the same touch, so taking several multiplies the risk. " +
            "Many variants were compared on the same data, so live results will probably be lower."

    private const val MINUTE_MS = 60_000L
    private const val MAX_ENTRY_DELAY_MS = 60 * MINUTE_MS

    private const val RSI_PERIOD = 14
    private const val TREND_FAST = 20
    private const val TREND_SLOW = 100
    private const val SWING = 3
    private const val DIVERGENCE_LOOKBACK = 60

    private const val ACCEPT_BARS_M15 = 9
    private const val ACCEPT_ATR = 0.2
    private const val IDM_WINDOW_M5 = 144
    private const val RECLAIM_WINDOW_M5 = 24
    private const val FAILED_BREAK_ATR = 1.5
    private const val LIT_STOP_ATR = 1.0
    private const val LIT_TARGET_R = 1.5
    private const val SCALP_MAX_HOLD_MINUTES = 360

    /** Smallest M1 stop, so that spread stays a small part of the risk. The EURUSD value is untested. */
    private const val MIN_M1_STOP_XAUUSD = 5.0
    private const val MIN_M1_STOP_EURUSD = 0.0010

    /**
     * @param candles closed candles of [barMinutes] minutes, oldest first.
     * @param base V1 signals found on the same candles, including skipped ones.
     * V2 needs candles of at most M15, LiT and Scalp at most M5, M1 needs M1 candles;
     * longer candles return [previous] with open trades followed up.
     */
    fun analyse(
        barMinutes: Int,
        candles: List<M1Candle>,
        base: List<StrongLevelSignal>,
        previous: StrongLevelV2Result = StrongLevelV2Result(),
    ): StrongLevelV2Result {
        if (candles.size < 2) return previous
        val run = Run(barMinutes, candles, base.sortedBy { it.timeUtcMs })
        return StrongLevelV2Result(
            trend = record(previous.trend, run.trendFromUtcMs, candles, run.config) { run.trendTrades() },
            lit = record(previous.lit, run.litFromUtcMs, candles, run.config) { run.litTrades() },
            scalp = record(previous.scalp, run.scalpFromUtcMs, candles, run.scalpConfig) { run.scalpTrades() },
            m1 = record(previous.m1, run.m1FromUtcMs, candles, run.scalpConfig) { run.m1Trades() },
            sweeps = if (barMinutes <= PoiTimeframe.M15.minutes) run.sweeps() else emptyList(),
            trends = run.trends(),
        )
    }

    /** Adds V2 to the view. The M1 study wins for the period it judged; the chart scan fills in the rest. */
    fun attach(view: StrongLevelViewState, m1: StrongLevelV2Result?, scan: StrongLevelV2Result?): StrongLevelViewState {
        if (!view.supportedSymbol) return view
        fun combine(study: StrongLevelScanHistory?, chart: StrongLevelScanHistory?): List<StrongLevelSignal> {
            val from = study?.coveredFromUtcMs ?: Long.MAX_VALUE
            return chart?.signals.orEmpty().filter { it.timeUtcMs < from } + study?.signals.orEmpty()
        }
        val sweeps = m1?.sweeps.orEmpty()
        val sweepsFrom = sweeps.firstOrNull()?.timeUtcMs ?: Long.MAX_VALUE
        return view.copy(
            v2Signals = listOf(
                combine(m1?.trend, scan?.trend),
                combine(m1?.lit, scan?.lit),
                combine(m1?.scalp, scan?.scalp),
                combine(m1?.m1, scan?.m1),
            ).flatten().sortedBy { it.timeUtcMs },
            trends = m1?.trends?.ifEmpty { null } ?: scan?.trends.orEmpty(),
            sweeps = scan?.sweeps.orEmpty().filter { it.timeUtcMs < sweepsFrom } + sweeps,
        )
    }

    private fun record(
        previous: StrongLevelScanHistory?,
        fromUtcMs: Long?,
        candles: List<M1Candle>,
        config: StrongLevelConfig,
        find: () -> List<StrongLevelSignal>,
    ): StrongLevelScanHistory? {
        val kept = previous?.signals.orEmpty().map { StrongLevelChartScanner.closeIfHit(it, candles, config) }
        // The newest candle is still pending, exactly like in the V1 engine.
        val until = candles[candles.size - 2].timeUtcMs
        if (fromUtcMs == null || fromUtcMs > until) return previous?.copy(signals = kept)
        val added = find().filter { s ->
            s.timeUtcMs in fromUtcMs..until &&
                (previous == null || s.timeUtcMs > previous.coveredUntilUtcMs || s.timeUtcMs < previous.coveredFromUtcMs) &&
                kept.none { k -> s.timeUtcMs >= k.timeUtcMs && s.timeUtcMs <= (k.exitTimeUtcMs ?: Long.MAX_VALUE) }
        }
        return StrongLevelScanHistory(
            signals = (kept + added).sortedBy { it.timeUtcMs },
            coveredFromUtcMs = minOf(fromUtcMs, previous?.coveredFromUtcMs ?: fromUtcMs),
            coveredUntilUtcMs = maxOf(until, previous?.coveredUntilUtcMs ?: until),
        )
    }

    /** Completed bars of one timeframe. */
    private class Bars(candles: List<M1Candle>, minutes: Int, barMinutes: Int) {
        private val durationMs = minutes * MINUTE_MS
        val start: LongArray
        val high: DoubleArray
        val low: DoubleArray
        val close: DoubleArray
        val size: Int get() = start.size

        init {
            val s = ArrayList<Long>()
            val h = ArrayList<Double>()
            val l = ArrayList<Double>()
            val c = ArrayList<Double>()
            for (x in candles) {
                val key = Math.floorDiv(x.timeUtcMs, durationMs) * durationMs
                if (s.isEmpty() || s.last() != key) {
                    s += key
                    h += x.high
                    l += x.low
                    c += x.close
                } else {
                    val i = s.size - 1
                    h[i] = maxOf(h[i], x.high)
                    l[i] = minOf(l[i], x.low)
                    c[i] = x.close
                }
            }
            val lastEnd = candles.last().timeUtcMs + barMinutes * MINUTE_MS
            val n = if (s.last() + durationMs > lastEnd) s.size - 1 else s.size
            start = LongArray(n) { s[it] }
            high = DoubleArray(n) { h[it] }
            low = DoubleArray(n) { l[it] }
            close = DoubleArray(n) { c[it] }
        }

        fun endMs(i: Int): Long = start[i] + durationMs

        /** Newest bar closed at or before [timeMs], or -1. */
        fun lastClosedAt(timeMs: Long): Int = lastStartAtOrBefore(timeMs - durationMs)

        fun lastStartAtOrBefore(timeMs: Long): Int {
            val i = start.binarySearch(timeMs)
            return if (i >= 0) i else -i - 2
        }
    }

    /** Direction of one timeframe from its fast and slow average. */
    private class Trend(private val bars: Bars) {
        private val fast = ema(bars.close, TREND_FAST)
        private val slow = ema(bars.close, TREND_SLOW)

        /** Direction at the newest closed bar, or null while the averages warm up. */
        fun latest(): Int? = if (bars.size < TREND_SLOW) null else at(bars.endMs(bars.size - 1))

        /** +1 / -1 when both averages and the last close agree, else 0. */
        fun at(timeMs: Long): Int {
            val k = bars.lastClosedAt(timeMs)
            if (k < TREND_SLOW - 1) return 0
            return when {
                fast[k] > slow[k] && bars.close[k] > slow[k] -> 1
                fast[k] < slow[k] && bars.close[k] < slow[k] -> -1
                else -> 0
            }
        }
    }

    /** RSI divergence on one timeframe. */
    private class Divergence(private val bars: Bars) {
        private val rsi = rsi(bars.close)

        /** Price made a further extreme in direction [d] than the last swing while RSI did not. */
        fun isAgainst(timeMs: Long, d: Int): Boolean {
            val k = bars.lastClosedAt(timeMs)
            fun ext(i: Int) = if (d > 0) bars.high[i] else -bars.low[i]
            for (j in k - SWING - 1 downTo maxOf(k - DIVERGENCE_LOOKBACK, SWING + 1) + 1) {
                if ((j - SWING..j + SWING).any { ext(it) > ext(j) }) continue
                var m = k - SWING
                for (i in k - SWING..k) if (ext(i) > ext(m)) m = i
                return ext(m) > ext(j) && d * (rsi[j] - rsi[m]) > 0
            }
            return false
        }
    }

    private class Run(
        private val barMinutes: Int,
        private val candles: List<M1Candle>,
        base: List<StrongLevelSignal>,
    ) {
        val config = StrongLevelConfig.forBars(barMinutes)
        val scalpConfig = config.copy(maxHoldMinutes = SCALP_MAX_HOLD_MINUTES)
        private val firstMs = candles.first().timeUtcMs
        private val touches = base.filter { it.timeUtcMs >= firstMs }
        private val m15 by lazy { Bars(candles, 15, barMinutes) }
        private val m5 by lazy { Bars(candles, 5, barMinutes) }
        private val h4 by lazy { Bars(candles, 240, barMinutes) }
        private val h1 by lazy { Bars(candles, 60, barMinutes) }
        private val h4Trend by lazy { Trend(h4) }
        private val h1Trend by lazy { Trend(h1) }
        private val m15Trend by lazy { Trend(m15) }
        private val m1Bars by lazy { Bars(candles, 1, barMinutes) }
        private val m1Atr by lazy { atr(m1Bars, config.atrPeriod) }
        private val m5Atr by lazy { atr(m5, config.atrPeriod) }
        private val m15Divergence by lazy { Divergence(m15) }
        private val h4Divergence by lazy { Divergence(h4) }

        /** The slow average needs its full length before the trend counts. */
        val trendFromUtcMs: Long?
            get() = if (barMinutes <= 15 && h4.size >= TREND_SLOW) h4.endMs(TREND_SLOW - 1) else null
        val litFromUtcMs: Long?
            get() = if (barMinutes <= 5 && h1.size >= TREND_SLOW) h1.endMs(TREND_SLOW - 1) else null
        val scalpFromUtcMs: Long? get() = if (barMinutes <= 5) trendFromUtcMs else null
        val m1FromUtcMs: Long?
            get() = if (barMinutes == 1 && m15.size >= TREND_SLOW) m15.endMs(TREND_SLOW - 1) else null

        fun trends(): List<StrongLevelTrend> = buildList {
            fun put(timeframe: PoiTimeframe, trend: () -> Trend) {
                if (barMinutes <= timeframe.minutes) trend().latest()?.let { add(StrongLevelTrend(timeframe, it)) }
            }
            put(PoiTimeframe.M15) { m15Trend }
            put(PoiTimeframe.H1) { h1Trend }
            put(PoiTimeframe.H4) { h4Trend }
        }

        fun trendTrades(): List<StrongLevelSignal> {
            val found = touches.filter { s ->
                val d = if (s.side == SignalSide.BUY) 1 else -1
                // A touch V1 skipped for its own open trade is still a valid V2 entry.
                (s.status == SignalStatus.OK || s.status == SignalStatus.CONCURRENT) &&
                    h4Trend.at(s.timeUtcMs) == d && !m15Divergence.isAgainst(s.timeUtcMs, d)
            }.map { it.fresh(StrongLevelStrategy.V2_TREND) }
            return oneAtATime(found, stopOnlyOnEntryCandle = true)
        }

        fun scalpTrades(): List<StrongLevelSignal> {
            val found = touches.mapNotNull { s ->
                val d = if (s.side == SignalSide.BUY) 1 else -1
                val allowed = s.status == SignalStatus.OK || s.status == SignalStatus.CONCURRENT
                if (!allowed || h4Trend.at(s.timeUtcMs) != d || h1Trend.at(s.timeUtcMs) != d) return@mapNotNull null
                if (h4Divergence.isAgainst(s.timeUtcMs, d)) return@mapNotNull null
                s.withStop(StrongLevelStrategy.V2_SCALP, d, m5Atr[m5.lastClosedAt(s.timeUtcMs)], minStop = 0.0)
            }
            return oneAtATime(found, stopOnlyOnEntryCandle = true, scalpConfig.maxHoldMinutes)
        }

        fun m1Trades(): List<StrongLevelSignal> {
            val found = touches.mapNotNull { s ->
                val d = if (s.side == SignalSide.BUY) 1 else -1
                val allowed = s.status == SignalStatus.OK || s.status == SignalStatus.CONCURRENT
                if (!allowed || m15Trend.at(s.timeUtcMs) != d) return@mapNotNull null
                if (m15Divergence.isAgainst(s.timeUtcMs, d)) return@mapNotNull null
                val minStop = if (s.symbol == StrongLevelSymbol.EURUSD.symbol) MIN_M1_STOP_EURUSD else MIN_M1_STOP_XAUUSD
                s.withStop(StrongLevelStrategy.V2_M1, d, m1Atr[m1Bars.lastClosedAt(s.timeUtcMs)], minStop)
            }
            return oneAtATime(found, stopOnlyOnEntryCandle = true, scalpConfig.maxHoldMinutes)
        }

        /** The same entry with a stop from a shorter timeframe's ATR and the usual reward to risk. */
        private fun StrongLevelSignal.withStop(by: StrongLevelStrategy, d: Int, unit: Double, minStop: Double): StrongLevelSignal? {
            val risk = maxOf(config.slAtr * unit, minStop)
            if (risk <= 0.0) return null
            return fresh(by).copy(atr = unit, sl = entry - d * risk, tp = entry + d * config.rr * risk)
        }

        fun litTrades(): List<StrongLevelSignal> =
            oneAtATime(touches.mapNotNull { litEntry(it) }.sortedBy { it.timeUtcMs }, stopOnlyOnEntryCandle = false)

        fun sweeps(): List<StrongLevelSweep> = touches.mapNotNull { s ->
            val (k, accepted) = firstDecision(s) ?: return@mapNotNull null
            if (accepted) return@mapNotNull null
            val buy = s.side == SignalSide.BUY
            var e = m15.lastStartAtOrBefore(s.timeUtcMs)
            for (i in e..k) if (if (buy) m15.high[i] > m15.high[e] else m15.low[i] < m15.low[e]) e = i
            StrongLevelSweep(m15.start[e], m15.endMs(k), s.level, if (buy) m15.high[e] else m15.low[e], s.side)
        }.distinctBy { it.timeUtcMs to it.level }.sortedBy { it.timeUtcMs }

        /** First M15 close that rejects (false) or accepts (true) the break within its window. */
        private fun firstDecision(s: StrongLevelSignal): Pair<Int, Boolean>? {
            val d = if (s.side == SignalSide.BUY) 1 else -1
            val k0 = m15.lastStartAtOrBefore(s.timeUtcMs)
            if (k0 < 0 || s.timeUtcMs >= m15.endMs(k0)) return null
            for (k in k0 until minOf(k0 + ACCEPT_BARS_M15, m15.size)) {
                val beyond = d * (m15.close[k] - s.level)
                if (beyond < 0.0) return k to false
                if (beyond >= ACCEPT_ATR * s.atr) return k to true
            }
            return null
        }

        /**
         * After an accepted break: the first M5 pullback swing is the inducement.
         * Once it is swept, enter on the M5 close that takes it back and passes
         * the previous candle's extreme.
         */
        private fun litEntry(s: StrongLevelSignal): StrongLevelSignal? {
            val d = if (s.side == SignalSide.BUY) 1 else -1
            if (h1Trend.at(s.timeUtcMs) != d) return null
            val (k, accepted) = firstDecision(s) ?: return null
            if (!accepted) return null
            // Mirrored for sells, so "low" is always the side the stop is on.
            fun low(i: Int) = if (d > 0) m5.low[i] else -m5.high[i]
            fun high(i: Int) = if (d > 0) m5.high[i] else -m5.low[i]
            val breakMs = m15.endMs(k)
            val a = m5.lastClosedAt(breakMs)
            if (a < 0) return null
            var idm = -1
            var sweep = -1
            var sweepStart = -1
            for (b in a + 2 until minOf(a + IDM_WINDOW_M5, m5.size)) {
                val close = d * m5.close[b]
                if (close < d * s.level - FAILED_BREAK_ATR * s.atr) return null
                if (idm < 0) {
                    val j = b - 2
                    if (j >= maxOf(a, 2) && (j - 2..j + 2).all { low(it) >= low(j) } && low(j) < low(j - 1)) idm = j
                    continue
                }
                if (sweep < 0) {
                    if (low(b) >= low(idm)) continue
                    sweep = b
                    sweepStart = b
                } else if (low(b) < low(sweep)) {
                    sweep = b
                }
                if (close > low(idm) && close > high(b - 1)) return litSignal(s, d, breakMs, idm, sweep, b)
                if (b - sweepStart > RECLAIM_WINDOW_M5) return null
            }
            return null
        }

        private fun litSignal(s: StrongLevelSignal, d: Int, breakMs: Long, idm: Int, sweep: Int, trigger: Int): StrongLevelSignal? {
            val decidedMs = m5.endMs(trigger)
            val entryCandle = candles.getOrNull(indexAtOrAfter(decidedMs)) ?: return null
            val time = entryCandle.timeUtcMs
            if (time - decidedMs > MAX_ENTRY_DELAY_MS || config.isBlackout(minuteOfDayUtc(time))) return null
            val entry = entryCandle.open
            val sl = (if (d > 0) m5.low[sweep] else m5.high[sweep]) - d * LIT_STOP_ATR * s.atr
            val risk = d * (entry - sl)
            if (risk <= 0.0) return null
            return s.fresh(StrongLevelStrategy.V2_LIT).copy(
                timeUtcMs = time,
                entry = entry,
                sl = sl,
                tp = entry + d * LIT_TARGET_R * risk,
                lit = StrongLevelLitMarks(
                    breakTimeUtcMs = breakMs,
                    idmTimeUtcMs = m5.start[idm],
                    idmPrice = if (d > 0) m5.low[idm] else m5.high[idm],
                    sweepTimeUtcMs = m5.start[sweep],
                ),
            )
        }

        /** Follows each trade to its exit and drops entries made while the previous one is open. */
        private fun oneAtATime(
            found: List<StrongLevelSignal>,
            stopOnlyOnEntryCandle: Boolean,
            maxHoldMinutes: Int = config.maxHoldMinutes,
        ): List<StrongLevelSignal> {
            val out = ArrayList<StrongLevelSignal>()
            var freeAfter = Long.MIN_VALUE
            for (s in found) {
                if (s.timeUtcMs <= freeAfter) continue
                val done = follow(s, stopOnlyOnEntryCandle, maxHoldMinutes)
                out += done
                freeAfter = done.exitTimeUtcMs ?: Long.MAX_VALUE
            }
            return out
        }

        private fun follow(s: StrongLevelSignal, stopOnlyOnEntryCandle: Boolean, maxHoldMinutes: Int): StrongLevelSignal {
            val first = indexAtOrAfter(s.timeUtcMs)
            val d = if (s.side == SignalSide.BUY) 1.0 else -1.0
            for (i in first until candles.size) {
                val exit = StrongLevelEngine.exitOnCandle(
                    side = s.side,
                    signalTimeUtcMs = s.timeUtcMs,
                    sl = s.sl,
                    tp = s.tp,
                    candle = candles[i],
                    afterEntryCandle = i > first || !stopOnlyOnEntryCandle,
                    maxHoldMinutes = maxHoldMinutes,
                ) ?: continue
                return s.copy(
                    exitTimeUtcMs = candles[i].timeUtcMs,
                    exitPrice = exit.price,
                    exitReason = exit.reason,
                    rGross = d * (exit.price - s.entry) / abs(s.entry - s.sl),
                )
            }
            return s
        }

        private fun indexAtOrAfter(timeMs: Long): Int {
            val i = candles.binarySearchBy(timeMs) { it.timeUtcMs }
            return if (i >= 0) i else -i - 1
        }

        private fun StrongLevelSignal.fresh(by: StrongLevelStrategy) = copy(
            status = SignalStatus.OK,
            taken = true,
            exitTimeUtcMs = null,
            exitPrice = null,
            exitReason = null,
            rGross = null,
            late = false,
            barMinutes = this@Run.barMinutes,
            strategy = by,
        )
    }

    private fun ema(values: DoubleArray, period: Int): DoubleArray {
        val a = 2.0 / (period + 1)
        val out = DoubleArray(values.size)
        for (i in values.indices) out[i] = if (i == 0) values[0] else out[i - 1] + a * (values[i] - out[i - 1])
        return out
    }

    /** Wilder ATR, started like the engine's: the first bar's range, then smoothed. */
    private fun atr(bars: Bars, period: Int): DoubleArray {
        val out = DoubleArray(bars.size)
        for (i in 0 until bars.size) {
            val before = if (i == 0) bars.close[0] else bars.close[i - 1]
            val range = maxOf(bars.high[i], before) - minOf(bars.low[i], before)
            out[i] = if (i == 0) range else out[i - 1] + (range - out[i - 1]) / period
        }
        return out
    }

    /** Wilder RSI. */
    private fun rsi(close: DoubleArray): DoubleArray {
        val out = DoubleArray(close.size)
        var up = 0.0
        var down = 0.0
        for (i in close.indices) {
            val change = if (i == 0) 0.0 else close[i] - close[i - 1]
            up += (maxOf(change, 0.0) - up) / RSI_PERIOD
            down += (maxOf(-change, 0.0) - down) / RSI_PERIOD
            out[i] = 100.0 - 100.0 / (1.0 + up / maxOf(down, 1e-9))
        }
        return out
    }
}
