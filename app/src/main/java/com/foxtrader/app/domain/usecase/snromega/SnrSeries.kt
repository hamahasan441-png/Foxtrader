package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import kotlin.math.abs
import kotlin.math.max

/**
 * Fixed-size window over the most recent closed bars of one timeframe.
 *
 * Bars are addressed by sequence number, so a position means the same bar no
 * matter how many have been appended since.
 *
 * ATR is the plain average of the last `period` true ranges rather than
 * Wilder's recursion: Wilder's value never forgets where the series started, so
 * two charts that loaded a different amount of history would disagree about
 * the same bar for a long time.
 */
internal class BarWindow(private val capacity: Int, private val atrPeriod: Int) {
    private val ts = LongArray(capacity)
    private val open = DoubleArray(capacity)
    private val high = DoubleArray(capacity)
    private val low = DoubleArray(capacity)
    private val close = DoubleArray(capacity)
    private val volume = DoubleArray(capacity)
    private val trueRange = DoubleArray(capacity)
    private val atr = DoubleArray(capacity)

    /** Bars appended so far; the newest has sequence `count - 1`. */
    var count = 0
        private set

    init {
        require(capacity > atrPeriod + 1) { "Window must hold a full ATR period" }
    }

    fun add(bar: Candle) {
        val at = count % capacity
        val range = if (count == 0) {
            bar.high - bar.low
        } else {
            val previous = close(count - 1)
            max(bar.high - bar.low, max(abs(bar.high - previous), abs(bar.low - previous)))
        }
        ts[at] = bar.timestamp
        open[at] = bar.open
        high[at] = bar.high
        low[at] = bar.low
        close[at] = bar.close
        volume[at] = bar.volume
        trueRange[at] = range
        count++
        // The first bar's true range lacks a previous close, so it is skipped.
        atr[at] = if (count <= atrPeriod) {
            Double.NaN
        } else {
            var sum = 0.0
            for (k in count - atrPeriod until count) sum += trueRange[k % capacity]
            sum / atrPeriod
        }
    }

    fun has(seq: Int): Boolean = seq in max(0, count - capacity) until count

    fun ts(seq: Int): Long = ts[seq % capacity]
    fun open(seq: Int): Double = open[seq % capacity]
    fun high(seq: Int): Double = high[seq % capacity]
    fun low(seq: Int): Double = low[seq % capacity]
    fun close(seq: Int): Double = close[seq % capacity]
    fun volume(seq: Int): Double = volume[seq % capacity]
    fun atr(seq: Int): Double = atr[seq % capacity]
}

/** A swing whose right-hand bars have all closed. */
internal class ConfirmedPivot(
    val role: SnrRole,
    /** Wick extreme. */
    val extreme: Double,
    /** Body edge nearest the extreme. */
    val body: Double,
    val originTimestamp: Long,
    /** Furthest move away from the extreme during the confirming bars, in price. */
    val excursion: Double,
    val atr: Double,
)

/**
 * Finds swings with the same rule as `AnalyzeMarketStructureUseCase`: strictly
 * beyond every bar on the left, at least equal to every bar on the right. A
 * plateau therefore reports its first bar, once.
 *
 * A pivot is returned on the bar that confirms it, never earlier.
 */
internal class PivotScanner(private val left: Int, private val right: Int) {
    fun scan(window: BarWindow): List<ConfirmedPivot> {
        val pivot = window.count - 1 - right
        if (pivot < left || !window.has(pivot - left)) return emptyList()
        val atr = window.atr(window.count - 1)
        if (!atr.isFinite() || atr <= 0.0) return emptyList()

        val found = ArrayList<ConfirmedPivot>(1)
        val high = window.high(pivot)
        val low = window.low(pivot)
        val isHigh = (1..left).all { high > window.high(pivot - it) } && (1..right).all { high >= window.high(pivot + it) }
        val isLow = (1..left).all { low < window.low(pivot - it) } && (1..right).all { low <= window.low(pivot + it) }
        if (isHigh) {
            found += ConfirmedPivot(
                role = SnrRole.RESISTANCE,
                extreme = high,
                body = max(window.open(pivot), window.close(pivot)),
                originTimestamp = window.ts(pivot),
                excursion = high - (1..right).minOf { window.low(pivot + it) },
                atr = atr,
            )
        }
        if (isLow) {
            found += ConfirmedPivot(
                role = SnrRole.SUPPORT,
                extreme = low,
                body = minOf(window.open(pivot), window.close(pivot)),
                originTimestamp = window.ts(pivot),
                excursion = (1..right).maxOf { window.high(pivot + it) } - low,
                atr = atr,
            )
        }
        return found
    }
}

/**
 * Trend from closes through confirmed swings.
 *
 * A close is required: a wick through a swing is a sweep, not a break. Each
 * swing can be broken once.
 */
internal class StructureTracker {
    /** 1 up, -1 down, 0 unknown. */
    var trend = 0
        private set
    var lastBreak = -1
        private set

    private var swingHigh = Double.NaN
    private var swingLow = Double.NaN

    fun onClose(close: Double, seq: Int) {
        if (!swingHigh.isNaN() && close > swingHigh) {
            trend = 1
            lastBreak = seq
            swingHigh = Double.NaN
        }
        if (!swingLow.isNaN() && close < swingLow) {
            trend = -1
            lastBreak = seq
            swingLow = Double.NaN
        }
    }

    fun onPivot(pivot: ConfirmedPivot) {
        if (pivot.role == SnrRole.RESISTANCE) swingHigh = pivot.extreme else swingLow = pivot.extreme
    }
}

/**
 * Builds one higher timeframe from execution bars as they close.
 *
 * Follows the contract of `MultiTimeframeSeries`: a bar exists from the first
 * execution bar whose close reaches the bucket's end, and an unfinished bucket
 * is never visible. In addition, a leading bucket that the series joined part
 * way through is discarded, because its open, high and low are not knowable.
 */
internal class HigherTimeframe(
    val timeframe: Timeframe,
    executionMinutes: Int,
    left: Int,
    right: Int,
    atrPeriod: Int,
) {
    private val executionMillis = executionMinutes * 60_000L
    val window = BarWindow(max(atrPeriod, left + right) + 3, atrPeriod)
    val structure = StructureTracker()
    private val scanner = PivotScanner(left, right)

    private var hasBucket = false
    private var complete = false
    private var bucketOpen = 0L
    private var open = 0.0
    private var high = 0.0
    private var low = 0.0
    private var close = 0.0
    private var volume = 0.0

    /** Swings confirmed by higher-timeframe bars that closed on this execution bar. */
    fun onBar(bar: Candle): List<ConfirmedPivot> {
        var pivots = emptyList<ConfirmedPivot>()
        val bucket = timeframe.barOpenMillis(bar.timestamp)
        if (hasBucket && bucket != bucketOpen) {
            pivots = finish()
        }
        if (!hasBucket) {
            hasBucket = true
            // Only the very first bucket can be joined late; later ones start
            // wherever the market first traded, which is their true open.
            complete = started || bar.timestamp == bucket
            started = true
            bucketOpen = bucket
            open = bar.open
            high = bar.high
            low = bar.low
            volume = 0.0
        }
        high = max(high, bar.high)
        low = minOf(low, bar.low)
        close = bar.close
        volume += bar.volume
        if (bar.timestamp + executionMillis >= timeframe.barCloseMillis(bucketOpen)) {
            pivots = pivots + finish()
        }
        return pivots
    }

    private var started = false

    private fun finish(): List<ConfirmedPivot> {
        hasBucket = false
        if (!complete) return emptyList()
        window.add(Candle(bucketOpen, open, high, low, close, volume))
        structure.onClose(close, window.count - 1)
        val pivots = scanner.scan(window)
        pivots.forEach(structure::onPivot)
        return pivots
    }
}
