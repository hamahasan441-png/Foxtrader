package com.foxtrader.app.domain.usecase.scalp

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.StrategySignal
import com.foxtrader.app.domain.model.Timeframe
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Settings for [ScalpFvgEngine]. The defaults are the configuration measured in
 * the research behind this strategy (see the engine KDoc); change them only
 * with a fresh backtest.
 */
data class ScalpFvgConfig(
    /** Body of the middle (displacement) candle, in ATR(14) of that candle. */
    val displacementAtr: Double = 1.5,
    /** Take-profit distance in multiples of the risk. */
    val rewardRisk: Double = 2.0,
    /** Bars after the gap forms during which its first touch is a valid entry. */
    val expiryBars: Int = 12,
    /**
     * Smallest stop, in percent of price. A scalp stop smaller than this is
     * eaten by fees: at about 0.04% round-trip cost a 0.25% stop pays 0.16R.
     */
    val minStopPercent: Double = 0.25,
    /** Smallest stop in ATR(14), so a one-tick gap cannot become a setup. */
    val minStopAtr: Double = 0.3,
    /** Extra room beyond the pattern origin, in ATR(14). */
    val stopAtrBuffer: Double = 0.1,
    /** Trade only gaps that form between these UTC hours (London + New York). */
    val sessionStartUtcHour: Int = 7,
    val sessionEndUtcHour: Int = 17,
    /** Trade only with the completed-H1 trend (close > EMA50 > EMA200, or the mirror). */
    val requireHtfTrend: Boolean = true,
    val htfMinutes: Int = 60,
    val htfFastEma: Int = 50,
    val htfSlowEma: Int = 200,
    /** Completed HTF bars needed before the trend is trusted. */
    val minHtfBars: Int = 200,
    val atrPeriod: Int = 14,
)

/**
 * Scalp FVG: an H1-trend-aligned displacement fair-value-gap retest.
 *
 * The rule:
 * 1. A displacement candle (body ≥ [ScalpFvgConfig.displacementAtr] × ATR)
 *    leaves a three-candle fair-value gap in the direction of the completed-H1
 *    trend, inside London/New York hours.
 * 2. A limit order rests at the near edge of the gap: the top of a bullish gap
 *    or the bottom of a bearish one.
 * 3. The stop goes beyond the first candle of the pattern plus a small ATR
 *    buffer. The target is [ScalpFvgConfig.rewardRisk] × risk.
 * 4. The order is valid for [ScalpFvgConfig.expiryBars] bars. Only the first
 *    touch counts.
 *
 * A signal is emitted on the bar that first touches the edge, with the edge as
 * its entry price: that is where the resting limit order fills. When that same
 * bar also reaches the stop, the signal is still emitted so a backtest books
 * the loss instead of hiding it.
 *
 * Research (one year of Binance 5m data, Dec 2025 – Dec 2026, BTC, ETH, SOL,
 * XRP, BNB, DOGE, EURUSDT, PAXG; parameters chosen on the first 8 months and
 * checked on the last 4): on M15 with 0.02% fee per side, 1007 trades, +0.11R
 * per trade, 43% wins, positive on 6 of 8 symbols. At 0.05% per side the edge
 * almost disappears (+0.015R). On M5 the gross edge exists (+0.10R) but fees
 * leave about +0.01R, so M15 is the recommended timeframe. Without the H1
 * trend or the session filter the rule loses money.
 *
 * Forex and gold do NOT show this edge. On HistData 1m data (Jan 2022 – Mar
 * 2025) for XAUUSD, EURUSD, GBPUSD and USDJPY, with 0.005% cost per side, the
 * same M15 rule lost about −0.03R per trade in the first two years and was
 * flat (−0.02R) in the last year; on M5 it lost −0.09R to −0.18R. Treat it as a
 * crypto-only strategy until a forex test says otherwise.
 *
 * Non-repainting: everything is computed from candles[0..index]. HTF bars are
 * built from the chart candles and an HTF bar counts only after it has closed.
 */
class ScalpFvgEngine(private val config: ScalpFvgConfig = ScalpFvgConfig()) {

    fun supports(timeframe: Timeframe): Boolean = timeframe.minutes < config.htfMinutes

    fun signal(candles: List<Candle>, index: Int, timeframe: Timeframe): StrategySignal? {
        if (!supports(timeframe) || index !in candles.indices) return null
        val cfg = config
        val first = index - cfg.expiryBars
        // Pattern needs bars k-2..k with ATR history before them.
        val windowStart = max(0, first - 2 - ATR_WINDOW)
        if (first - 2 < windowStart + cfg.atrPeriod) return null
        val atr = atrSeries(candles, windowStart, index, cfg.atrPeriod)
        val tfMs = timeframe.minutes * 60_000L
        var trend: HtfTrend? = null

        // Earliest formation first, as the research simulation did.
        for (k in first until index) {
            if (k < 2) continue
            val setup = formation(candles, k, atr, windowStart) ?: continue
            if (!inSession(candles[k].timestamp)) continue
            if (firstTouch(candles, k, index, setup) != index) continue
            // The HTF pass is the costly one, so it runs only on a real fill bar.
            if (cfg.requireHtfTrend) {
                val t = trend ?: htfTrend(candles, index, tfMs).also { trend = it }
                if (t.directionAt(candles[k].timestamp + tfMs) != setup.direction) continue
            }
            val risk = abs(setup.entry - setup.stop)
            val target = setup.entry + setup.direction.sign * cfg.rewardRisk * risk
            return StrategySignal(
                index = index,
                timestamp = candles[index].timestamp,
                direction = setup.direction,
                entry = setup.entry,
                stopLoss = setup.stop,
                takeProfit = target,
                confidence = BASE_CONFIDENCE,
                setupType = if (setup.direction == Direction.BULLISH) "SCALP_FVG_BULL" else "SCALP_FVG_BEAR",
            )
        }
        return null
    }

    private data class Setup(val direction: Direction, val entry: Double, val stop: Double)

    /** Gap completed by bar [k]: k-1 is the displacement candle, k-2 the origin. */
    private fun formation(candles: List<Candle>, k: Int, atr: DoubleArray, offset: Int): Setup? {
        val cfg = config
        val origin = candles[k - 2]
        val disp = candles[k - 1]
        val third = candles[k]
        val dispAtr = atr[k - 1 - offset]
        val atrK = atr[k - offset]
        if (dispAtr <= 0.0 || atrK <= 0.0) return null
        if (disp.bodySize < cfg.displacementAtr * dispAtr) return null
        val setup = when {
            disp.close > disp.open && third.low > origin.high ->
                Setup(Direction.BULLISH, third.low, origin.low - cfg.stopAtrBuffer * atrK)
            disp.close < disp.open && third.high < origin.low ->
                Setup(Direction.BEARISH, third.high, origin.high + cfg.stopAtrBuffer * atrK)
            else -> return null
        }
        val risk = abs(setup.entry - setup.stop)
        if (risk < cfg.minStopAtr * atrK) return null
        if (risk / setup.entry * 100.0 < cfg.minStopPercent) return null
        return setup
    }

    private fun firstTouch(candles: List<Candle>, k: Int, last: Int, setup: Setup): Int? {
        for (j in k + 1..min(last, k + config.expiryBars)) {
            val c = candles[j]
            val touched = if (setup.direction == Direction.BULLISH) c.low <= setup.entry else c.high >= setup.entry
            if (touched) return j
        }
        return null
    }

    private fun inSession(timestamp: Long): Boolean {
        val hour = ((timestamp / HOUR_MS) % 24).toInt()
        return hour >= config.sessionStartUtcHour && hour < config.sessionEndUtcHour
    }

    /** Completed HTF buckets visible at [index], with their EMA trend. */
    private class HtfTrend(private val knownAt: LongArray, private val trend: IntArray) {
        /** Trend of the last HTF bar that had closed by [closeTime]. */
        fun directionAt(closeTime: Long): Direction? {
            var lo = 0
            var hi = knownAt.size - 1
            var found = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (knownAt[mid] <= closeTime) { found = mid; lo = mid + 1 } else hi = mid - 1
            }
            if (found < 0) return null
            return when (trend[found]) {
                1 -> Direction.BULLISH
                -1 -> Direction.BEARISH
                else -> null
            }
        }
    }

    private fun htfTrend(candles: List<Candle>, index: Int, tfMs: Long): HtfTrend {
        val cfg = config
        val htfMs = cfg.htfMinutes * 60_000L
        val lastClose = candles[index].timestamp + tfMs
        val closes = ArrayList<Double>()
        val ends = ArrayList<Long>()
        var bucket = Long.MIN_VALUE
        var close = 0.0
        for (i in 0..index) {
            val c = candles[i]
            val b = Math.floorDiv(c.timestamp, htfMs) * htfMs
            if (b != bucket) {
                if (bucket != Long.MIN_VALUE) { closes += close; ends += bucket + htfMs }
                bucket = b
            }
            close = c.close
        }
        // The current bucket counts only if it has fully closed.
        if (bucket != Long.MIN_VALUE && bucket + htfMs <= lastClose) { closes += close; ends += bucket + htfMs }
        val n = closes.size
        val trend = IntArray(n)
        val fastK = 2.0 / (cfg.htfFastEma + 1)
        val slowK = 2.0 / (cfg.htfSlowEma + 1)
        var fast = 0.0
        var slow = 0.0
        for (i in 0 until n) {
            val c = closes[i]
            if (i == 0) { fast = c; slow = c } else {
                fast += fastK * (c - fast)
                slow += slowK * (c - slow)
            }
            trend[i] = when {
                i + 1 < cfg.minHtfBars -> 0
                c > fast && fast > slow -> 1
                c < fast && fast < slow -> -1
                else -> 0
            }
        }
        return HtfTrend(ends.toLongArray(), trend)
    }

    private fun atrSeries(candles: List<Candle>, from: Int, to: Int, period: Int): DoubleArray {
        val out = DoubleArray(to - from + 1)
        val alpha = 1.0 / period
        var value = 0.0
        for (i in from..to) {
            val c = candles[i]
            val tr = if (i == from) c.high - c.low else {
                val pc = candles[i - 1].close
                max(c.high - c.low, max(abs(c.high - pc), abs(c.low - pc)))
            }
            value = if (i == from) tr else value + alpha * (tr - value)
            out[i - from] = value
        }
        return out
    }

    private val Direction.sign: Int get() = if (this == Direction.BULLISH) 1 else -1

    private companion object {
        const val HOUR_MS = 3_600_000L
        /** Wilder ATR history used before the oldest pattern bar. */
        const val ATR_WINDOW = 200
        const val BASE_CONFIDENCE = 65
    }
}
