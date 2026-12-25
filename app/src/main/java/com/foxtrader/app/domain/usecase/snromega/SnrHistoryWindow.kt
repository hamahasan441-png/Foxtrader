package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe

/**
 * Which closed bars SNR OMEGA is computed from.
 *
 * A chart holds a few hundred bars, which is about ten H4 candles on M5: far too
 * few for the zones the engine trades. It therefore reads a deeper history, and
 * everything that decides where that history begins lives here, because the first
 * bar decides which zones exist.
 *
 * The start always falls on a Monday, 00:00 UTC. A start that slid forward with
 * every new bar would give a restarted app slightly different zones each time.
 */
object SnrHistoryWindow {
    private const val DAY = 86_400_000L
    private const val WEEK = 7 * DAY

    /** 1970-01-05, the first Monday of the epoch. */
    private const val FIRST_MONDAY = 4 * DAY

    /** With fewer bars than this left, aligning would cost more than it gives. */
    private const val MIN_WEEK_ALIGNED = 1_000
    private const val MIN_DAY_ALIGNED = 300

    /** Whole weeks of history read before the current one. */
    fun weeksFor(timeframe: Timeframe): Int = when (timeframe) {
        Timeframe.M1 -> 2
        Timeframe.M5 -> 8
        Timeframe.M15 -> 16
        Timeframe.M30 -> 26
        Timeframe.H1 -> 40
        Timeframe.H4 -> 156
        Timeframe.D1 -> 520
        Timeframe.W1, Timeframe.MN -> 1_040
    }

    fun startFor(lastTimestamp: Long, timeframe: Timeframe): Long =
        weekStart(lastTimestamp) - weeksFor(timeframe) * WEEK

    /** Drops the weeks that have fallen out of the window. */
    fun roll(candles: List<Candle>, timeframe: Timeframe): List<Candle> {
        val last = candles.lastOrNull()?.timestamp ?: return candles
        return candles.from(startFor(last, timeframe))
    }

    /**
     * Fixes where a freshly downloaded history begins: at the window start, or,
     * when the provider has less than that, at the first whole week it does have,
     * then the first whole day. For new downloads only. A market that opens later
     * than Monday 00:00 would otherwise lose another week on every call.
     */
    fun align(candles: List<Candle>, timeframe: Timeframe): List<Candle> {
        val last = candles.lastOrNull()?.timestamp ?: return candles
        val first = candles.first().timestamp
        if (first <= startFor(last, timeframe)) return roll(candles, timeframe)
        val byWeek = candles.from(ceil(first, FIRST_MONDAY, WEEK))
        if (byWeek.size >= MIN_WEEK_ALIGNED) return byWeek
        val byDay = candles.from(ceil(first, 0L, DAY))
        return if (byDay.size >= MIN_DAY_ALIGNED) byDay else candles
    }

    data class Extended(
        val candles: List<Candle>,
        /** The two lists do not touch: bars between them are missing. */
        val gap: Boolean,
    )

    /**
     * [history] continued with the bars of [recent] it does not have yet.
     *
     * A bar already in [history] is kept as it is. It has been analysed, and a
     * provider restating it later must not change a zone or signal in hindsight.
     * Bars older than the history are ignored, so scrolling a chart back cannot
     * move the start.
     */
    fun extend(history: List<Candle>, recent: List<Candle>): Extended {
        if (history.isEmpty()) return Extended(recent, gap = false)
        if (recent.isEmpty()) return Extended(history, gap = false)
        val first = history.first().timestamp
        val last = history.last().timestamp
        if (recent.first().timestamp > last) return Extended(history, gap = true)

        val merged = ArrayList<Candle>(history.size + 16)
        var h = 0
        for (bar in recent) {
            if (bar.timestamp < first) continue
            while (h < history.size && history[h].timestamp < bar.timestamp) merged += history[h++]
            if (h < history.size && history[h].timestamp == bar.timestamp) merged += history[h++] else merged += bar
        }
        while (h < history.size) merged += history[h++]
        return Extended(if (merged.size == history.size) history else merged, gap = false)
    }

    /**
     * What replay may see when its clock shows [visible].
     *
     * Inside the live window this is exactly what the live engine had at that
     * moment, so replay shows the signals that were really there.
     */
    fun replay(history: List<Candle>, visible: List<Candle>): List<Candle> {
        val clock = visible.lastOrNull()?.timestamp ?: return emptyList()
        val known = history.subList(0, history.indexAfter(clock))
        val first = known.firstOrNull()?.timestamp
        return if (first == null || visible.first().timestamp > known.last().timestamp) visible
        else extend(known, visible).candles
    }

    private fun weekStart(timestamp: Long) = floor(timestamp, FIRST_MONDAY, WEEK)

    private fun floor(value: Long, origin: Long, step: Long) = Math.floorDiv(value - origin, step) * step + origin

    private fun ceil(value: Long, origin: Long, step: Long): Long {
        val down = floor(value, origin, step)
        return if (down == value) value else down + step
    }

    private fun List<Candle>.from(timestamp: Long): List<Candle> {
        if (isEmpty() || first().timestamp >= timestamp) return this
        val at = binarySearchBy(timestamp) { it.timestamp }
        return subList(if (at >= 0) at else -at - 1, size)
    }

    private fun List<Candle>.indexAfter(timestamp: Long): Int {
        val at = binarySearchBy(timestamp) { it.timestamp }
        return if (at >= 0) at + 1 else -at - 1
    }
}
