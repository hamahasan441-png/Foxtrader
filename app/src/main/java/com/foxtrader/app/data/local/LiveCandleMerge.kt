package com.foxtrader.app.data.local

import com.foxtrader.app.data.local.entity.CandleEntity
import com.foxtrader.app.domain.model.CandleSource

/**
 * Folds a live forming-bar update into the row already stored for that bar.
 *
 * Tick-built feeds (Deriv, polling bridges) start their first bucket at the
 * first tick they see, which is usually mid-bar. Writing that bucket with a
 * plain REPLACE threw away the REST bar's real open, high and low: the moment
 * the chart went live the forming candle jumped to a new open and its wick
 * shrank. That is the "candle breaks when live data arrives" glitch.
 *
 * The merge keeps the stored open, widens the high and low so they never lose
 * an extreme already seen, takes the newest close, and never lets volume go
 * backwards. Full-bar feeds (Binance or Bybit klines) are unaffected: their
 * open matches the stored one and their extremes only grow within a bar.
 *
 * A stored synthetic row is never merged into real data.
 */
internal fun mergeLiveCandle(stored: CandleEntity?, incoming: CandleEntity): CandleEntity {
    if (stored == null) return incoming
    if (stored.symbol != incoming.symbol || stored.timeframe != incoming.timeframe) return incoming
    if (stored.timestamp != incoming.timestamp) return incoming
    if (stored.source == CandleSource.SYNTHETIC.name) return incoming
    if (!stored.isUsable()) return incoming

    val open = stored.open
    val close = incoming.close
    val high = maxOf(stored.high, incoming.high, open, close)
    val low = minOf(stored.low, incoming.low, open, close)
    val volume = maxOf(stored.volume, incoming.volume)
    return incoming.copy(open = open, high = high, low = low, close = close, volume = volume)
}

private fun CandleEntity.isUsable(): Boolean =
    open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite() && volume.isFinite() &&
        open > 0.0 && high > 0.0 && low > 0.0 && close > 0.0 && volume >= 0.0 && high >= low
