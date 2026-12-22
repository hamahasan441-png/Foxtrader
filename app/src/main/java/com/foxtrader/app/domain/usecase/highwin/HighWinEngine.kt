package com.foxtrader.app.domain.usecase.highwin

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.stronglevel.M1Candle
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelConfig
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelEngine
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelV2
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset

/**
 * Finds and follows the High Win trades. Pure Kotlin, for any symbol: every
 * distance is a multiple of the symbol's own ATR.
 *
 * Breakout trades (Half and Wide) take the V2 entries of the Strong Level
 * strategy on M5 candles, with M15, H1, H4 and D1 built from them. Their
 * results need M1 candles: with a target this close, a longer candle often
 * holds both the target and the stop and does not tell which came first.
 * Dip uses D1 candles. None of it depends on the chart's timeframe, so all
 * charts show the same trades.
 *
 * Only closed candles are used. Recorded trades are kept as first shown; a
 * later run adds missing outcomes and new trades.
 */
object HighWinEngine {
    const val BREAKOUT_BAR_MINUTES = 5
    const val DAY_MINUTES = 1_440

    /** As much history as 5,000 M15 candles. */
    const val MAX_BREAKOUT_CANDLES = 15_000
    const val MAX_DAYS = 5_000

    /** Half is closed here. */
    const val HALF_R = 0.5
    private const val WIDE_STOP = 1.5
    private const val WIDE_TARGET_R = 0.5
    private const val BREAKOUT_MAX_HOLD_MINUTES = 1_440
    const val BREAKOUT_MAX_HOLD_MS = BREAKOUT_MAX_HOLD_MINUTES * 60_000L

    /** Daily candles Dip needs before its first decision. */
    const val DIP_WARMUP = 200
    const val DIP_RSI = 20.0
    private const val DIP_EXIT_AVERAGE = 5
    private const val DIP_STOP_ATR = 2.0
    private const val DIP_MAX_DAYS = 10
    private const val ATR_PERIOD = 14
    private const val RSI_PERIOD = 2

    private const val MINUTE_MS = 60_000L
    private const val DAY_MS = DAY_MINUTES * MINUTE_MS

    /** Without its entry candle, an open Dip trade older than this can no longer be decided. */
    private const val DIP_LOST_MS = 30 * DAY_MS

    /** Finds Half and Wide entries on closed M5 [candles], oldest first. [resolve] adds their results. */
    fun breakouts(symbol: String, candles: List<Candle>, previous: HighWinBreakouts = HighWinBreakouts()): HighWinBreakouts {
        val clean = clean(candles).takeLast(MAX_BREAKOUT_CANDLES)
        val last = clean.lastOrNull() ?: return previous
        // The engine judges a candle when the next one closes. An empty next candle
        // lets it judge the newest one now instead of five minutes later.
        val next = M1Candle(last.timestamp + BREAKOUT_BAR_MINUTES * MINUTE_MS, last.close, last.close, last.close, last.close)
        val bars = clean.map { M1Candle(it.timestamp, it.open, it.high, it.low, it.close) } + next
        val levels = StrongLevelEngine(symbol, StrongLevelConfig.forBars(BREAKOUT_BAR_MINUTES))
        levels.feedClosedCandles(bars)
        val v2 = StrongLevelV2.analyse(BREAKOUT_BAR_MINUTES, bars, levels.signals())
        val entries = v2.trend
        fun record(mode: HighWinMode, old: HighWinHistory?) = record(
            previous = old,
            found = entries?.signals.orEmpty().map { it.toTrade(mode) },
            fromUtcMs = entries?.coveredFromUtcMs,
            untilUtcMs = entries?.coveredUntilUtcMs,
        ) { it }
        return HighWinBreakouts(
            half = record(HighWinMode.HALF, previous.half),
            wide = record(HighWinMode.WIDE, previous.wide),
            trends = v2.trends.map { HighWinTrend(it.timeframe.name, it.direction) },
        )
    }

    /**
     * Follows every open trade.
     *
     * @param bars closed M5 candles.
     * @param minutes closed M1 candles from a trade's entry until its time limit or now,
     *   empty when the provider has none, or null while they are not loaded.
     */
    fun resolve(history: HighWinHistory?, bars: List<Candle>, minutes: (HighWinTrade) -> List<Candle>?): HighWinHistory? =
        history?.copy(trades = history.trades.map { t -> if (t.isOpen) minutes(t)?.let { followBreakout(t, it, bars) } ?: t else t })

    private fun StrongLevelSignal.toTrade(mode: HighWinMode): HighWinTrade {
        val d = if (side == SignalSide.BUY) 1 else -1
        val risk = d * (entry - sl)
        return if (mode == HighWinMode.HALF) {
            HighWinTrade(mode, side, timeUtcMs, entry, sl, tp, halfTarget = entry + d * HALF_R * risk)
        } else {
            val wide = WIDE_STOP * risk
            HighWinTrade(mode, side, timeUtcMs, entry, entry - d * wide, entry + d * WIDE_TARGET_R * wide)
        }
    }

    /**
     * Within one candle the stop comes first, and on the entry candle only the
     * stop counts, because the candle does not tell what happened before the entry.
     * Without [minutes] at the entry the coarser [bars] are used, which can only
     * make the result look worse.
     */
    internal fun followBreakout(trade: HighWinTrade, minutes: List<Candle>, bars: List<Candle>): HighWinTrade {
        val entryBarEnd = trade.timeUtcMs + BREAKOUT_BAR_MINUTES * MINUTE_MS
        fun firstIn(candles: List<Candle>): Int {
            val from = candles.indexOfFirst { it.timestamp >= trade.timeUtcMs }
            if (from < 0 || candles[from].timestamp >= entryBarEnd) return -1
            var i = from
            while (i < candles.size && candles[i].timestamp < entryBarEnd) {
                if (trade.entry in candles[i].low..candles[i].high) return i
                i++
            }
            return from
        }
        val fine = clean(minutes)
        val candles = if (firstIn(fine) >= 0) fine else clean(bars)
        val first = firstIn(candles)
        if (first < 0) return if (isLost(trade, bars)) trade.copy(exit = HighWinExit.NO_DATA) else trade
        val done = walk(trade, candles, first)
        if (!done.isOpen) return done
        // The time limit often falls on a closed market; the trade then leaves at the next open.
        val limit = candles[first].timestamp + BREAKOUT_MAX_HOLD_MS
        val out = bars.firstOrNull { it.timestamp >= limit } ?: return done
        val reachesLimit = bars.first().timestamp <= limit
        return if (reachesLimit) done.closed(out.timestamp, out.open, HighWinExit.TIME) else done.copy(exit = HighWinExit.NO_DATA)
    }

    private fun isLost(trade: HighWinTrade, bars: List<Candle>) = bars.isNotEmpty() && bars.first().timestamp > trade.timeUtcMs

    private fun walk(trade: HighWinTrade, candles: List<Candle>, first: Int): HighWinTrade {
        var t = trade.copy(halfTimeUtcMs = null)
        val d = t.direction
        val target = requireNotNull(t.target)
        val limit = candles[first].timestamp + BREAKOUT_MAX_HOLD_MS
        for (i in first until candles.size) {
            val c = candles[i]
            val later = i > first
            if (c.timestamp >= limit) return t.closed(c.timestamp, c.open, HighWinExit.TIME)
            if (d * ((if (d > 0) c.low else c.high) - t.activeStop) <= 0.0) {
                val price = if (later && d * (c.open - t.activeStop) < 0.0) c.open else t.activeStop
                return t.closed(c.timestamp, price, if (t.halfTimeUtcMs != null) HighWinExit.BREAKEVEN else HighWinExit.STOP)
            }
            if (!later) continue
            val best = if (d > 0) c.high else c.low
            val half = t.halfTarget
            if (half != null && t.halfTimeUtcMs == null && d * (best - half) >= 0.0) t = t.copy(halfTimeUtcMs = c.timestamp)
            if (d * (best - target) >= 0.0) return t.closed(c.timestamp, target, HighWinExit.TARGET)
        }
        return t
    }

    /**
     * Dip on closed daily [candles], oldest first: above the 200-day average
     * with RSI(2) under 20, buy the close. Out on the first close above the
     * 5-day average, after 10 days, or at the stop.
     */
    fun dip(candles: List<Candle>, previous: HighWinHistory? = null): HighWinDip {
        val days = mergeWeekends(clean(candles)).takeLast(MAX_DAYS)
        if (days.size <= DIP_WARMUP) return HighWinDip(previous)
        val study = DipStudy(days)
        val history = record(previous, study.trades(), closeTime(days[DIP_WARMUP]), closeTime(days.last())) {
            study.follow(it.copy(exit = null))
        }
        val last = days.size - 1
        return HighWinDip(history, HighWinTrend("D1", if (days[last].close > study.slow[last]) 1 else -1), study.rsi[last])
    }

    /** Which days were a dip, for other strategies that use it as a filter. Null with too few daily [candles]. */
    fun dipDays(candles: List<Candle>): DipDays? {
        val days = mergeWeekends(clean(candles)).takeLast(MAX_DAYS)
        if (days.size <= DIP_WARMUP) return null
        val study = DipStudy(days)
        return DipDays(
            closeTimes = LongArray(days.size - DIP_WARMUP) { days[it + DIP_WARMUP].timestamp + DAY_MS },
            upTrend = BooleanArray(days.size - DIP_WARMUP) { days[it + DIP_WARMUP].close > study.slow[it + DIP_WARMUP] },
            rsi = DoubleArray(days.size - DIP_WARMUP) { study.rsi[it + DIP_WARMUP] },
        )
    }

    /** Trend and RSI(2) of closed days, looked up by time without using later days. */
    class DipDays internal constructor(
        private val closeTimes: LongArray,
        private val upTrend: BooleanArray,
        private val rsi: DoubleArray,
    ) {
        val firstUtcMs: Long get() = closeTimes.first()
        val newestUpTrend: Boolean get() = upTrend.last()
        val newestRsi: Double get() = rsi.last()

        /** Whether the last day closed before [utcMs] was a dip in an up trend. */
        fun isDip(utcMs: Long): Boolean {
            val at = closeTimes.binarySearch(utcMs)
            val i = if (at >= 0) at else -at - 2
            return i >= 0 && utcMs - closeTimes[i] < MAX_DAY_AGE_MS && upTrend[i] && rsi[i] < DIP_RSI
        }

        private companion object {
            /** A long weekend. An older day says nothing about today. */
            const val MAX_DAY_AGE_MS = 5 * DAY_MS
        }
    }

    private fun closeTime(day: Candle): Long = day.timestamp + DAY_MS - MINUTE_MS

    private class DipStudy(private val days: List<Candle>) {
        val slow = average(DIP_WARMUP)
        val rsi = DoubleArray(days.size)
        private val fast = average(DIP_EXIT_AVERAGE)
        private val atr = DoubleArray(days.size)

        init {
            var up = 0.0
            var down = 0.0
            for (i in days.indices) {
                val before = days[maxOf(i - 1, 0)].close
                val change = days[i].close - before
                up += (maxOf(change, 0.0) - up) / RSI_PERIOD
                down += (maxOf(-change, 0.0) - down) / RSI_PERIOD
                rsi[i] = if (up + down > 0.0) 100.0 * up / (up + down) else NEUTRAL_RSI
                val range = maxOf(days[i].high, before) - minOf(days[i].low, before)
                atr[i] = if (i == 0) range else atr[i - 1] + (range - atr[i - 1]) / ATR_PERIOD
            }
        }

        private fun average(length: Int): DoubleArray {
            val out = DoubleArray(days.size) { Double.NaN }
            var sum = 0.0
            for (i in days.indices) {
                sum += days[i].close
                if (i >= length) sum -= days[i - length].close
                if (i >= length - 1) out[i] = sum / length
            }
            return out
        }

        fun trades(): List<HighWinTrade> {
            val out = ArrayList<HighWinTrade>()
            var i = DIP_WARMUP
            while (i < days.size) {
                if (rsi[i] >= DIP_RSI || days[i].close <= slow[i] || atr[i] <= 0.0) {
                    i++
                    continue
                }
                val entry = days[i].close
                val trade = follow(
                    HighWinTrade(HighWinMode.DIP, SignalSide.BUY, closeTime(days[i]), entry, entry - DIP_STOP_ATR * atr[i], null),
                )
                out += trade
                // A new dip may start on the close that ended the last one.
                val exitTime = trade.exitTimeUtcMs ?: break
                i = days.indexOfFirst { exitTime <= closeTime(it) }
            }
            return out
        }

        fun follow(trade: HighWinTrade): HighWinTrade {
            val first = days.binarySearchBy(trade.timeUtcMs) { closeTime(it) }
            if (first < 0) return withoutEntryCandle(trade, days, DIP_LOST_MS)
            for (j in first + 1 until days.size) {
                val day = days[j]
                if (day.low <= trade.stop) return trade.closed(day.timestamp, minOf(day.open, trade.stop), HighWinExit.STOP)
                if (day.close > fast[j]) return trade.closed(closeTime(day), day.close, HighWinExit.RECOVERED)
                if (j - first >= DIP_MAX_DAYS) return trade.closed(closeTime(day), day.close, HighWinExit.TIME)
            }
            return trade
        }
    }

    private fun HighWinTrade.closed(timeUtcMs: Long, price: Double, reason: HighWinExit) =
        copy(exitTimeUtcMs = timeUtcMs, exitPrice = price, exit = reason, r = liveR(price))

    private fun withoutEntryCandle(trade: HighWinTrade, candles: List<Candle>, lostAfterMs: Long): HighWinTrade {
        val newest = candles.lastOrNull()?.timestamp ?: return trade
        return if (newest - trade.timeUtcMs > lostAfterMs) trade.copy(exit = HighWinExit.NO_DATA) else trade
    }

    private fun record(
        previous: HighWinHistory?,
        found: List<HighWinTrade>,
        fromUtcMs: Long?,
        untilUtcMs: Long?,
        follow: (HighWinTrade) -> HighWinTrade,
    ): HighWinHistory? {
        val kept = previous?.trades.orEmpty().map { if (it.r != null) it else follow(it) }
        if (fromUtcMs == null || untilUtcMs == null) return previous?.copy(trades = kept)
        val known = kept.mapTo(HashSet()) { it.timeUtcMs }
        val added = found.filter {
            it.timeUtcMs in fromUtcMs..untilUtcMs && it.timeUtcMs !in known &&
                (previous == null || it.timeUtcMs > previous.coveredUntilUtcMs || it.timeUtcMs < previous.coveredFromUtcMs)
        }.map(follow)
        return HighWinHistory(
            trades = (kept + added).sortedBy { it.timeUtcMs },
            coveredFromUtcMs = minOf(fromUtcMs, previous?.coveredFromUtcMs ?: fromUtcMs),
            coveredUntilUtcMs = maxOf(untilUtcMs, previous?.coveredUntilUtcMs ?: untilUtcMs),
        )
    }

    /** Sorted, valid candles without the empty ones some feeds send while a market is closed. */
    internal fun clean(candles: List<Candle>): List<Candle> = candles
        .filter { c ->
            listOf(c.open, c.high, c.low, c.close).all { it.isFinite() && it > 0.0 } && c.high >= c.low &&
                !(c.high == c.low && c.volume == 0.0)
        }
        .sortedBy { it.timestamp }
        .distinctBy { it.timestamp }

    /**
     * Markets that open late on Sunday get a tiny Sunday candle, which would
     * count as a full day. It becomes part of Monday. Markets that trade at the
     * weekend keep all their days.
     */
    internal fun mergeWeekends(days: List<Candle>): List<Candle> {
        fun day(c: Candle) = Instant.ofEpochMilli(c.timestamp).atZone(ZoneOffset.UTC).dayOfWeek
        if (days.count { day(it) == DayOfWeek.SATURDAY } * ALWAYS_OPEN_DIVISOR > days.size) return days
        val out = ArrayList<Candle>(days.size)
        var sunday: Candle? = null
        for (c in days) {
            when (day(c)) {
                DayOfWeek.SATURDAY -> Unit
                DayOfWeek.SUNDAY -> sunday = c
                else -> {
                    val s = sunday?.takeIf { c.timestamp - it.timestamp <= DAY_MS }
                    out += if (s == null) c else c.copy(open = s.open, high = maxOf(s.high, c.high), low = minOf(s.low, c.low))
                    sunday = null
                }
            }
        }
        return out
    }

    private const val NEUTRAL_RSI = 50.0

    /** Saturday is one day in seven; one in ten is enough to call a market always open. */
    private const val ALWAYS_OPEN_DIVISOR = 10
}
