package com.foxtrader.app.feature.chart.presentation

import androidx.compose.runtime.Immutable
import com.foxtrader.app.domain.model.ChartSignal
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.SignalIdentity
import com.foxtrader.app.domain.model.SignalSource
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.liquiditysweep.SweepSignalRecord
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepAnalysis
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepSignal
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepState
import java.util.Locale

/** What the Liquidity Sweep status card shows. */
@Immutable
data class LiquiditySweepPanelState(
    val state: SweepState,
    /** What is happening on the newest closed bar. */
    val now: String,
    /** What the signals on the loaded bars did, before costs. */
    val record: String,
    /** Arrows on the chart, kept ones included. */
    val shownSignals: Int,
    /** Why the oldest part of the chart has no arrows, when it has none. */
    val note: String?,
    /** How much of each R a typical cost would take, when the stop size is known. */
    val costNote: String? = null,
) {
    val label: String
        get() = when (state) {
            SweepState.IDLE -> "No data"
            SweepState.LEVELS_MARKED -> "No bias"
            SweepState.BIAS_SET -> "Hunting"
            SweepState.WAIT_ENTRY -> "Setup"
            SweepState.ENTRY_READY -> "Signal"
            SweepState.IN_TRADE -> "In trade"
        }
}

internal fun LiquiditySweepAnalysis.toPanelState(shownSignals: Int, bars: Int): LiquiditySweepPanelState =
    LiquiditySweepPanelState(
        state = state,
        now = statusText,
        record = record.summary(),
        shownSignals = shownSignals,
        note = if (settledFromIndex > 0) {
            if (bars <= settledFromIndex) {
                "Arrows start after $settledFromIndex loaded bars, where every level they use is on the chart. " +
                    "$bars are loaded."
            } else {
                "The first $settledFromIndex loaded bars get no new arrows: levels from before them are missing."
            }
        } else {
            null
        },
        costNote = record.medianRiskPercent?.let(::costNote),
    )

/** Round-trip cost, in percent of price, used to show what costs do to R. */
internal const val EXAMPLE_ROUND_TRIP_COST_PERCENT = 0.1

/**
 * Results are counted in R but costs are paid on price, so the same cost
 * weighs more the tighter the stop. This says how much, at the median stop.
 */
internal fun costNote(medianRiskPercent: Double): String? {
    if (!(medianRiskPercent > 0.0) || !medianRiskPercent.isFinite()) return null
    val costR = EXAMPLE_ROUND_TRIP_COST_PERCENT / medianRiskPercent
    return String.format(
        Locale.US,
        "At the median stop of %.2f%% of price, a round trip costing %.2f%% of price takes %.2fR from every trade.",
        medianRiskPercent,
        EXAMPLE_ROUND_TRIP_COST_PERCENT,
        costR,
    )
}

/** Chart label of a Liquidity Sweep signal. */
internal fun LiquiditySweepSignal.chartLabel(): String =
    "Liquidity Sweep ${sweep.level.timeframe.label} · RR ${String.format(Locale.US, "%.1f", riskReward)} · " +
        reasons.take(2).joinToString(" · ")

/**
 * The chart arrow of a kept Liquidity Sweep signal.
 *
 * Its identity is built from times only, so loading older history or losing the
 * oldest bars cannot turn one setup into two arrows.
 */
internal fun SweepSignalRecord.toChartSignal(
    symbol: String,
    timeframe: Timeframe,
    barIndex: Int,
    latestConfirmedIndex: Int,
): ChartSignal = ChartSignal(
    id = "liq_sweep_${symbol}_${timestamp}_${direction.name}_$sweepTimestamp",
    source = SignalSource.LIQUIDITY_SWEEP,
    direction = direction,
    entry = entry,
    sl = stop,
    tp = target,
    barIndex = barIndex,
    timestamp = timestamp,
    // The model is a structural rule, not a scored one: every confirmed setup
    // satisfied the same conditions, so a spread of confidences here would be
    // inventing a distinction the rules do not make.
    confidence = 100.0,
    isLive = barIndex == latestConfirmedIndex,
    label = label,
    eventKey = SignalIdentity.liquiditySweep(
        symbol = symbol,
        timeframe = timeframe,
        timestamp = timestamp,
        direction = direction,
        sweepTimestamp = sweepTimestamp,
    ),
    variant = "${entryType.name}/${levelSource.name}",
)

/** Body of the notification for a signal that confirmed on the newest closed bar. */
internal fun SweepSignalRecord.alertBody(): String {
    fun f(v: Double) = String.format(Locale.US, "%.5f", v)
    val side = if (direction == Direction.BULLISH) "BUY" else "SELL"
    return "$side · entry ${f(entry)} · stop ${f(stop)} · target ${f(target)} · " +
        "RR ${String.format(Locale.US, "%.1f", riskReward)} · swept ${levelSource.name} ${f(levelPrice)} " +
        "(${levelTimeframe.label}). Signal only, no order is placed."
}
