package com.foxtrader.app.domain.usecase.tick

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Tick
import com.foxtrader.app.domain.model.Timeframe
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tick Aggregator — builds OHLCV candles from a raw stream of ticks.
 *
 * Each tick is placed into the timeframe bucket from [Timeframe.barOpenMillis].
 * The bucket start becomes the candle's [Candle.timestamp] (bar-open time).
 *
 * OHLC is computed from the tick [Tick.mid] price:
 * - open  = mid of the first tick in the bucket (earliest timestamp)
 * - high  = max mid over the bucket
 * - low   = min mid over the bucket
 * - close = mid of the last tick in the bucket (latest timestamp)
 *
 * Volume is the sum of `bidVolume + askVolume` over all ticks in the bucket.
 *
 * Non-repainting: a bucket's candle is derived solely from ticks that fall inside
 * that bucket — no look-ahead into later buckets. Output is sorted ascending by
 * bucket start. Empty input yields an empty list.
 *
 * Pure domain logic — no Android dependencies.
 */
@Singleton
class TickAggregator @Inject constructor() {

    /**
     * Aggregate [ticks] into candles for the given [timeframe].
     *
     * @param ticks Raw ticks in any order (they are grouped by time bucket).
     * @param timeframe Target candle timeframe.
     * @return Candles sorted ascending by open time; empty when [ticks] is empty.
     */
    fun aggregate(
        ticks: List<Tick>,
        timeframe: Timeframe,
        price: (Tick) -> Double = { it.mid },
    ): List<Candle> {
        if (ticks.isEmpty()) return emptyList()

        val buckets = LinkedHashMap<Long, MutableList<Tick>>()
        for (tick in ticks) {
            val bucketStart = timeframe.barOpenMillis(tick.timestampMs)
            buckets.getOrPut(bucketStart) { mutableListOf() }.add(tick)
        }

        val candles = ArrayList<Candle>(buckets.size)
        for ((bucketStart, bucketTicks) in buckets) {
            // Order within the bucket by timestamp so open/close are correct.
            val ordered = bucketTicks.sortedBy { it.timestampMs }
            // Only ticks with a finite price can define OHLC or contribute
            // volume. The open and close are taken from those ticks, not from
            // the raw first/last tick: a bad tick at either end used to drop a
            // whole valid bucket (bad open) or leak a NaN close into the chart
            // (bad close was never checked before the candle was emitted).
            val priced = ArrayList<Pair<Tick, Double>>(ordered.size)
            for (t in ordered) {
                val px = price(t)
                if (px.isFinite()) priced += t to px
            }
            if (priced.isEmpty()) continue
            val open = priced.first().second
            val close = priced.last().second
            var high = Double.NEGATIVE_INFINITY
            var low = Double.POSITIVE_INFINITY
            var volume = 0.0
            for ((t, px) in priced) {
                if (px > high) high = px
                if (px < low) low = px
                val tickVolume = t.bidVolume + t.askVolume
                // Negative or non-finite tick volume is corrupt input; it must
                // not subtract from (or poison) the bucket's total.
                if (tickVolume.isFinite() && tickVolume > 0.0) volume += tickVolume
            }
            if (!high.isFinite() || !low.isFinite() || high < low) continue
            if (!volume.isFinite()) continue
            candles.add(
                Candle(
                    timestamp = bucketStart,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = volume,
                )
            )
        }

        return candles.sortedBy { it.timestamp }
    }
}
