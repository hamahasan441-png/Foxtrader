package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepSignal
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepOutcome
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepTrackRecord
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepTradeResult

/**
 * What each signal did after its entry, read from the bars that followed it.
 *
 * Every doubt is settled against the trade, so the record can only be too
 * modest, never too kind:
 * - a bar that reaches both the stop and the target counts as the stop, since
 *   one bar does not tell which came first;
 * - a bar that opens beyond the stop fills at its open, which is worse than the
 *   stop, while a bar that opens beyond the target is only credited the target;
 * - nothing is counted on the entry bar itself, because the entry is its close.
 */
object LiquiditySweepOutcomes {

    fun resolve(signal: LiquiditySweepSignal, candles: List<Candle>): SweepTradeResult {
        val bullish = signal.direction == Direction.BULLISH
        for (i in (signal.entryIndex + 1)..candles.lastIndex) {
            val bar = candles[i]
            val stopped = if (bullish) bar.low <= signal.stop else bar.high >= signal.stop
            if (stopped) {
                val gapped = bar.open.isFinite() &&
                    if (bullish) bar.open < signal.stop else bar.open > signal.stop
                return closed(signal, SweepOutcome.STOP, i, if (gapped) bar.open else signal.stop)
            }
            val reached = if (bullish) bar.high >= signal.target else bar.low <= signal.target
            if (reached) return closed(signal, SweepOutcome.TARGET, i, signal.target)
        }
        return SweepTradeResult(signal.key, SweepOutcome.OPEN, exitIndex = null, exitPrice = null, r = null)
    }

    fun record(
        results: Collection<SweepTradeResult>,
        signals: Collection<LiquiditySweepSignal> = emptyList(),
    ): SweepTrackRecord = SweepTrackRecord(
        signals = results.size,
        targets = results.count { it.outcome == SweepOutcome.TARGET },
        stops = results.count { it.outcome == SweepOutcome.STOP },
        open = results.count { it.outcome == SweepOutcome.OPEN },
        totalR = results.sumOf { it.r ?: 0.0 },
        medianRiskPercent = medianRiskPercent(signals),
    )

    /** Median stop distance in percent of entry, or null without usable signals. */
    fun medianRiskPercent(signals: Collection<LiquiditySweepSignal>): Double? {
        val sizes = signals.filter { it.entry > 0.0 && it.risk > 0.0 }
            .map { it.risk / it.entry * 100.0 }
            .sorted()
        if (sizes.isEmpty()) return null
        val mid = sizes.size / 2
        return if (sizes.size % 2 == 1) sizes[mid] else (sizes[mid - 1] + sizes[mid]) / 2.0
    }

    private fun closed(
        signal: LiquiditySweepSignal,
        outcome: SweepOutcome,
        index: Int,
        price: Double,
    ): SweepTradeResult {
        val move = if (signal.direction == Direction.BULLISH) price - signal.entry else signal.entry - price
        val r = if (signal.risk > 0.0) move / signal.risk else 0.0
        return SweepTradeResult(signal.key, outcome, exitIndex = index, exitPrice = price, r = r)
    }
}
