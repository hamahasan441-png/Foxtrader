package com.foxtrader.app.domain.usecase.sweephunter

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide

/**
 * Finds liquidity sweeps on closed M15 candles and follows a 1:1 trade after
 * each one. Pure Kotlin, for any symbol: distances are multiples of its ATR.
 *
 * A sweep trades beyond a level and closes back inside within
 * [MAX_SWEEP_CANDLES] candles. It is confirmed when, within
 * [MAX_CONFIRM_CANDLES] more candles and without a new extreme, a candle closes
 * beyond the candle that came back. The entry is that close, the stop lies just
 * behind the extreme, and the target is as far away as the stop.
 *
 * Nothing depends on the chart's timeframe. Recorded trades are kept as first
 * shown; a later run only adds outcomes and new trades.
 */
object SweepHunterEngine {
    const val BAR_MINUTES = 15
    const val BAR_MS = BAR_MINUTES * 60_000L
    const val MAX_CANDLES = 15_000

    /** Candles before the first decision, so that swings and ATR no longer depend on where the data starts. */
    const val WARMUP = 500
    const val MAX_SWEEP_CANDLES = 8
    const val MAX_CONFIRM_CANDLES = 5

    /** Prime takes the low of 00:00-07:00 UTC, between 07:00 and 17:00 UTC. */
    const val ASIA_END_HOUR = 7
    const val PRIME_END_HOUR = 17
    const val MAX_HOLD_MS = 24 * 60 * 60_000L
    private const val SWING_CANDLES = 10
    private const val STOP_BUFFER_ATR = 0.05
    private const val ATR_PERIOD = 14
    private const val HOUR_MS = 60 * 60_000L
    private const val DAY_MS = 24 * HOUR_MS

    /**
     * @param candles closed M15 candles, oldest first.
     * @param days closed D1 candles. Without enough of them only Swing is judged.
     */
    fun analyse(
        candles: List<Candle>,
        days: List<Candle>,
        previous: Map<SweepMode, SweepHistory> = emptyMap(),
        maxCandles: Int = MAX_CANDLES,
    ): SweepAnalysis {
        val bars = HighWinEngine.clean(candles).takeLast(maxCandles)
        val dips = HighWinEngine.dipDays(days)
        val day = dips?.let { SweepDay(it.newestUpTrend, it.newestRsi) }
        if (bars.size <= WARMUP) return SweepAnalysis(previous, day = day)
        val until = bars.last().timestamp + BAR_MS
        val from = bars[WARMUP].timestamp
        val primeDay = dips?.isDip(until) ?: false

        val atr = atr(bars)
        val buys = Scan(bars, atr, SignalSide.BUY)
        val sells = Scan(bars, atr, SignalSide.SELL)
        val swing = listOf(buys, sells).map { it.run(SweepMode.SWING, it.swingLevels()) }
        val prime = buys.run(SweepMode.PRIME, buys.asiaLevels())

        val histories = HashMap(previous)
        record(previous[SweepMode.SWING], swing.flatMap { it.trades }, bars, from, until)?.let { histories[SweepMode.SWING] = it }
        if (dips != null) {
            val ready = prime.trades.filter { dips.isDip(it.timeUtcMs) }
            record(previous[SweepMode.PRIME], ready, bars, maxOf(from, dips.firstUtcMs), until)?.let { histories[SweepMode.PRIME] = it }
        }
        val watches = (if (primeDay) prime.watches else emptyList()) + swing.flatMap { it.watches }
        return SweepAnalysis(histories, watches, until, day, primeDay)
    }

    private class Level(val price: Double, val timeUtcMs: Long)

    private class Found(val trades: List<SweepTrade>, val watches: List<SweepWatch>)

    private class Sweep(val level: Level, val start: Int, var extreme: Double, var back: Int = -1)

    /** One direction. For sells all prices are negated, so the rules read as if every sweep took a low. */
    private class Scan(private val bars: List<Candle>, private val atr: DoubleArray, private val side: SignalSide) {
        private val sign = if (side == SignalSide.BUY) 1.0 else -1.0
        private val low = DoubleArray(bars.size) { if (sign > 0) bars[it].low else -bars[it].high }
        private val high = DoubleArray(bars.size) { if (sign > 0) bars[it].high else -bars[it].low }
        private val close = DoubleArray(bars.size) { sign * bars[it].close }

        /** For each candle the newest swing that was confirmed before it opened. The extra last one is for the next candle. */
        fun swingLevels(): List<Level?> {
            val out = ArrayList<Level?>(bars.size + 1)
            var current: Level? = null
            out += null
            for (i in bars.indices) {
                val p = i - SWING_CANDLES
                if (p >= SWING_CANDLES && isSwing(p)) current = Level(low[p], bars[p].timestamp)
                out += current
            }
            return out
        }

        private fun isSwing(p: Int) = (1..SWING_CANDLES).all { low[p - it] > low[p] && low[p + it] >= low[p] }

        /** The Asian low of the same day, while Prime may trade. */
        fun asiaLevels(): List<Level?> {
            val out = ArrayList<Level?>(bars.size + 1)
            var day = -1L
            var asia: Level? = null
            for (i in 0..bars.size) {
                val time = if (i < bars.size) bars[i].timestamp else bars.last().timestamp + BAR_MS
                val hour = time % DAY_MS / HOUR_MS
                if (time / DAY_MS != day) {
                    day = time / DAY_MS
                    asia = null
                }
                out += asia.takeIf { hour in ASIA_END_HOUR until PRIME_END_HOUR }
                if (i < bars.size && hour < ASIA_END_HOUR && low[i] < (asia?.price ?: Double.MAX_VALUE)) asia = Level(low[i], time)
            }
            return out
        }

        fun run(mode: SweepMode, levels: List<Level?>): Found {
            val trades = LinkedHashMap<Long, SweepTrade>()
            val watches = ArrayList<SweepWatch>()
            var used: Level? = null
            var active: Sweep? = null
            for (i in 1 until bars.size) {
                val running = active
                val sweep = if (running != null) {
                    running.apply { extreme = minOf(extreme, low[i]) }
                } else {
                    val level = levels[i]?.takeIf { it !== used && low[i] < it.price } ?: continue
                    used = level
                    Sweep(level, i, low[i])
                }
                if (close[i] > sweep.level.price) {
                    sweep.back = i
                    active = null
                    judge(mode, sweep, watches)?.let { trades[it.timeUtcMs] = it }
                } else {
                    active = sweep.takeIf { i - it.start + 1 < MAX_SWEEP_CANDLES }
                }
            }
            val now = active
            val next = levels[bars.size]
            if (now != null) {
                watches += watch(mode, SweepStage.SWEEPING, now.level)
                    .copy(candlesLeft = MAX_SWEEP_CANDLES - (bars.size - now.start))
            } else if (next != null && next !== used) {
                watches += watch(mode, SweepStage.WAITING, next)
            }
            return Found(trades.values.toList(), watches)
        }

        private fun watch(mode: SweepMode, stage: SweepStage, level: Level) =
            SweepWatch(mode, side, stage, sign * level.price, level.timeUtcMs)

        /** The trade once the sweep is confirmed. A sweep that may still be confirmed goes to [watches]. */
        private fun judge(mode: SweepMode, sweep: Sweep, watches: MutableList<SweepWatch>): SweepTrade? {
            val back = sweep.back
            val stop = sweep.extreme - STOP_BUFFER_ATR * atr[back]
            for (k in back + 1..back + MAX_CONFIRM_CANDLES) {
                if (k == bars.size) {
                    watches += watch(mode, SweepStage.CONFIRMING, sweep.level)
                        .copy(confirmPrice = sign * high[back], stop = sign * stop, candlesLeft = back + MAX_CONFIRM_CANDLES + 1 - k)
                    return null
                }
                if (low[k] < sweep.extreme) return null
                if (close[k] > high[back]) {
                    return SweepTrade(
                        mode = mode,
                        side = side,
                        level = sign * sweep.level.price,
                        levelTimeUtcMs = sweep.level.timeUtcMs,
                        sweepTimeUtcMs = bars[sweep.start].timestamp,
                        sweepCandles = back - sweep.start + 1,
                        extreme = sign * sweep.extreme,
                        timeUtcMs = bars[k].timestamp + BAR_MS,
                        entry = bars[k].close,
                        stop = sign * stop,
                    )
                }
            }
            return null
        }
    }

    private fun atr(bars: List<Candle>): DoubleArray {
        val out = DoubleArray(bars.size)
        for (i in bars.indices) {
            val before = if (i == 0) bars[0].open else bars[i - 1].close
            val range = maxOf(bars[i].high, before) - minOf(bars[i].low, before)
            out[i] = if (i == 0) range else out[i - 1] + (range - out[i - 1]) / ATR_PERIOD
        }
        return out
    }

    /**
     * Stop, target or 24 hours. When one candle holds both the stop and the
     * target the stop counts, so a result can only look worse than it was.
     */
    internal fun follow(trade: SweepTrade, bars: List<Candle>): SweepTrade {
        if (bars.isEmpty()) return trade
        if (bars.first().timestamp > trade.timeUtcMs) return trade.copy(exit = SweepExit.NO_DATA)
        val d = trade.direction
        val at = bars.binarySearchBy(trade.timeUtcMs) { it.timestamp }
        for (i in (if (at >= 0) at else -at - 1) until bars.size) {
            val c = bars[i]
            if (c.timestamp >= trade.timeUtcMs + MAX_HOLD_MS) return trade.closed(c.timestamp, c.open, SweepExit.TIME)
            if (d * ((if (d > 0) c.low else c.high) - trade.stop) <= 0.0) {
                return trade.closed(c.timestamp, if (d * (c.open - trade.stop) < 0.0) c.open else trade.stop, SweepExit.STOP)
            }
            if (d * ((if (d > 0) c.high else c.low) - trade.target) >= 0.0) return trade.closed(c.timestamp, trade.target, SweepExit.TARGET)
        }
        return trade
    }

    private fun SweepTrade.closed(timeUtcMs: Long, price: Double, reason: SweepExit) =
        copy(exitTimeUtcMs = timeUtcMs, exitPrice = price, exit = reason, r = liveR(price))

    private fun record(previous: SweepHistory?, found: List<SweepTrade>, bars: List<Candle>, from: Long, until: Long): SweepHistory? {
        if (from > until) return previous
        val kept = previous?.trades.orEmpty().map { if (it.isOpen) follow(it, bars) else it }
        val added = found.filter {
            it.timeUtcMs in from..until &&
                (previous == null || it.timeUtcMs > previous.coveredUntilUtcMs || it.timeUtcMs < previous.coveredFromUtcMs)
        }.map { follow(it, bars) }
        return SweepHistory(
            trades = (kept + added).sortedBy { it.timeUtcMs },
            coveredFromUtcMs = minOf(from, previous?.coveredFromUtcMs ?: from),
            coveredUntilUtcMs = maxOf(until, previous?.coveredUntilUtcMs ?: until),
        )
    }
}
