package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquidityLevel
import com.foxtrader.app.domain.usecase.mtf.MultiTimeframeSeries
import kotlin.math.abs

/**
 * Step 2 — marking the key liquidity levels.
 *
 * These are the places stops rest: prior swing extremes on the timeframes above
 * execution, clusters of near-equal highs or lows, and the previous
 * higher-timeframe range. They are the only levels a sweep is allowed to target,
 * which is what stops the model from firing on every minor wick.
 *
 * Every level records the execution bar it became knowable on, so a sweep can
 * never be credited against a level that had not formed yet.
 */
class LiquidityLevelEngine {

    /** Every level the two timeframes above execution mark, ordered by when it became known. */
    fun levels(
        higher: MultiTimeframeSeries,
        mid: MultiTimeframeSeries,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> {
        val out = ArrayList<LiquidityLevel>()

        if (LevelSource.MTF_SWING in config.levelSources) {
            out += swingLevels(mid, LevelSource.MTF_SWING, config.mtfSwingLeft, config.mtfSwingRight)
        }
        if (LevelSource.HTF_SWING in config.levelSources) {
            out += swingLevels(higher, LevelSource.HTF_SWING, config.htfSwingLeft, config.htfSwingRight)
        }
        if (LevelSource.PREVIOUS_HTF_RANGE in config.levelSources) {
            out += previousRangeLevels(higher)
        }
        if (LevelSource.EQUAL_LEVELS in config.levelSources) {
            out += equalLevels(mid, config)
        }

        return out.sortedWith(compareBy({ it.knownFromIndex }, { it.price }))
    }

    /**
     * The levels a sweep may target at [executionIndex].
     *
     * Only levels already knowable and not yet stale, one per shelf, capped per
     * side so an old shelf far from price cannot crowd out the ones price is
     * actually working.
     *
     * [levels] must be in the order the function of that name returns them.
     */
    fun activeAt(
        levels: List<LiquidityLevel>,
        executionIndex: Int,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> {
        val eligible = onePerShelf(aliveAt(levels, executionIndex, config), config)
        val above = eligible.filter { it.aboveMarket }.takeLast(config.maxActiveLevelsPerSide)
        val below = eligible.filter { !it.aboveMarket }.takeLast(config.maxActiveLevelsPerSide)
        return (above + below).sortedBy { it.knownFromIndex }
    }

    /** Every level already knowable and not yet stale, duplicates included. */
    fun aliveAt(
        levels: List<LiquidityLevel>,
        executionIndex: Int,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> = levels.subList(
        firstKnownFrom(levels, executionIndex - config.maxLevelAgeBars),
        firstKnownFrom(levels, executionIndex + 1),
    )

    /**
     * Drop the levels price has already traded through by [executionIndex]:
     * the stops behind them are gone, so they are no target.
     */
    fun untouched(
        levels: List<LiquidityLevel>,
        candles: List<Candle>,
        executionIndex: Int,
    ): List<LiquidityLevel> = levels.filter { level ->
        ((level.knownFromIndex + 1)..executionIndex).none { i ->
            if (level.aboveMarket) candles[i].high > level.price else candles[i].low < level.price
        }
    }

    /**
     * Collapse levels that describe the same shelf.
     *
     * A mid-timeframe swing high, a higher-timeframe swing high and an
     * equal-level cluster routinely land within a tick of each other. Left
     * separate they are three chances for one sweep to fire, which inflates the
     * model's frequency without adding a single new place stops actually rest.
     * The earliest-known member wins.
     *
     * Runs on the levels still alive at one bar, never on the whole history: a
     * level that retired long ago must not hide a fresh one at the same price,
     * and the answer must not depend on how much history is loaded.
     */
    private fun onePerShelf(
        levels: List<LiquidityLevel>,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> {
        val kept = ArrayList<LiquidityLevel>(levels.size)
        // Prices already kept, one ordered set per side. A kept price within the
        // tolerance of the candidate is a duplicate; if any kept price is, the
        // nearest one below or above the candidate is too. That turns the
        // duplicate test from a scan over every kept level into two lookups,
        // and gives the exact same result in the exact same order.
        val keptAbove = java.util.TreeSet<Double>()
        val keptBelow = java.util.TreeSet<Double>()
        for (level in levels) {
            val tolerance = abs(level.price) * config.levelClusterFraction
            val prices = if (level.aboveMarket) keptAbove else keptBelow
            val floor = prices.floor(level.price)
            val ceiling = prices.ceiling(level.price)
            val duplicate = (floor != null && abs(floor - level.price) <= tolerance) ||
                (ceiling != null && abs(ceiling - level.price) <= tolerance)
            if (!duplicate) {
                kept += level
                prices.add(level.price)
            }
        }
        return kept
    }

    /** Position of the first level known at or after [executionIndex]. */
    private fun firstKnownFrom(levels: List<LiquidityLevel>, executionIndex: Int): Int {
        var low = 0
        var high = levels.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (levels[mid].knownFromIndex < executionIndex) low = mid + 1 else high = mid
        }
        return low
    }

    // ------------------------------------------------------------------

    private fun swingLevels(
        series: MultiTimeframeSeries,
        source: LevelSource,
        left: Int,
        right: Int,
    ): List<LiquidityLevel> {
        val bars = series.candles
        if (bars.size <= left + right) return emptyList()

        val out = ArrayList<LiquidityLevel>()
        for (i in left until bars.size - right) {
            // A swing is only knowable once its right-hand bars have closed, and
            // those are higher-timeframe bars: the level appears in execution
            // time at the close of the last of them, not at its own bar.
            val knownFrom = series.knownFrom(i + right)

            if (isSwingHigh(bars, i, left, right)) {
                out += LiquidityLevel(
                    source = source,
                    timeframe = series.timeframe,
                    aboveMarket = true,
                    price = bars[i].high,
                    knownFromIndex = knownFrom,
                    touches = 1,
                )
            }
            if (isSwingLow(bars, i, left, right)) {
                out += LiquidityLevel(
                    source = source,
                    timeframe = series.timeframe,
                    aboveMarket = false,
                    price = bars[i].low,
                    knownFromIndex = knownFrom,
                    touches = 1,
                )
            }
        }
        return out
    }

    /** The previous closed higher-timeframe bar's extremes. */
    private fun previousRangeLevels(series: MultiTimeframeSeries): List<LiquidityLevel> {
        val bars = series.candles
        if (bars.size < 2) return emptyList()

        val out = ArrayList<LiquidityLevel>(bars.size * 2)
        for (i in 0 until bars.size - 1) {
            // Knowable from the close of bar i, which is when it became "previous".
            val knownFrom = series.knownFrom(i)
            out += LiquidityLevel(
                source = LevelSource.PREVIOUS_HTF_RANGE,
                timeframe = series.timeframe,
                aboveMarket = true,
                price = bars[i].high,
                knownFromIndex = knownFrom,
                touches = 1,
            )
            out += LiquidityLevel(
                source = LevelSource.PREVIOUS_HTF_RANGE,
                timeframe = series.timeframe,
                aboveMarket = false,
                price = bars[i].low,
                knownFromIndex = knownFrom,
                touches = 1,
            )
        }
        return out
    }

    /**
     * Clusters of near-equal extremes.
     *
     * Two highs at the same price are where stops stack up, and are the levels
     * the model most wants: a sweep through them is the trap it trades against.
     * The cluster is published at the close of its last member, never its first.
     */
    private fun equalLevels(
        series: MultiTimeframeSeries,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> {
        val bars = series.candles
        val left = config.mtfSwingLeft
        val right = config.mtfSwingRight
        if (bars.size <= left + right) return emptyList()

        val highs = ArrayList<Int>()
        val lows = ArrayList<Int>()
        for (i in left until bars.size - right) {
            if (isSwingHigh(bars, i, left, right)) highs += i
            if (isSwingLow(bars, i, left, right)) lows += i
        }

        val out = ArrayList<LiquidityLevel>()
        out += cluster(series, bars, highs, aboveMarket = true, right = right, config = config)
        out += cluster(series, bars, lows, aboveMarket = false, right = right, config = config)
        return out
    }

    private fun cluster(
        series: MultiTimeframeSeries,
        bars: List<Candle>,
        pivots: List<Int>,
        aboveMarket: Boolean,
        right: Int,
        config: LiquiditySweepConfig,
    ): List<LiquidityLevel> {
        if (pivots.size < 2) return emptyList()
        fun priceOf(i: Int) = if (aboveMarket) bars[i].high else bars[i].low

        val out = ArrayList<LiquidityLevel>()
        for (a in pivots.indices) {
            for (b in a + 1 until pivots.size) {
                val first = pivots[a]
                val second = pivots[b]
                // A partner that retired before this one confirmed is no longer
                // resting liquidity, and whether it is loaded at all is chance.
                if (series.knownFrom(second + right) - series.knownFrom(first + right) > config.maxLevelAgeBars) break
                val tolerance = abs(priceOf(first)) * config.levelClusterFraction
                if (abs(priceOf(first) - priceOf(second)) > tolerance) continue

                out += LiquidityLevel(
                    source = LevelSource.EQUAL_LEVELS,
                    timeframe = series.timeframe,
                    aboveMarket = aboveMarket,
                    // The shallower of the pair is the one price reaches first.
                    price = if (aboveMarket) {
                        minOf(priceOf(first), priceOf(second))
                    } else {
                        maxOf(priceOf(first), priceOf(second))
                    },
                    knownFromIndex = series.knownFrom(second + right),
                    touches = 2,
                )
                break
            }
        }
        return out
    }

    /**
     * Loose on the left and strict on the right, so an equal-level plateau
     * resolves to one pivot — its last bar — rather than one per bar.
     */
    private fun isSwingHigh(bars: List<Candle>, index: Int, left: Int, right: Int): Boolean {
        val value = bars[index].high
        if (!value.isFinite()) return false
        for (i in index - left until index) if (bars[i].high > value) return false
        for (i in index + 1..index + right) if (bars[i].high >= value) return false
        return true
    }

    private fun isSwingLow(bars: List<Candle>, index: Int, left: Int, right: Int): Boolean {
        val value = bars[index].low
        if (!value.isFinite()) return false
        for (i in index - left until index) if (bars[i].low < value) return false
        for (i in index + 1..index + right) if (bars[i].low <= value) return false
        return true
    }
}
