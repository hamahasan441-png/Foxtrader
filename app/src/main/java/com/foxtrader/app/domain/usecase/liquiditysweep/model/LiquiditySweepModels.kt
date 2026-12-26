package com.foxtrader.app.domain.usecase.liquiditysweep.model

import com.foxtrader.app.domain.model.Bias
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.liquiditysweep.EntryMode
import com.foxtrader.app.domain.usecase.liquiditysweep.LevelSource

/**
 * The higher-timeframe directional read of step 1.
 *
 * [knownFromIndex] is the execution bar at which this bias became usable — the
 * bar on which the higher-timeframe bar that produced it had closed. Nothing
 * may act on a bias before it.
 */
data class SweepBias(
    val bias: Bias,
    val higherTimeframe: Timeframe,
    val midTimeframe: Timeframe,
    val knownFromIndex: Int,
    val reason: String,
) {
    val direction: Direction?
        get() = when (bias) {
            Bias.BULLISH -> Direction.BULLISH
            Bias.BEARISH -> Direction.BEARISH
            Bias.NEUTRAL -> null
        }
}

/** A pool of resting liquidity that a sweep can target (step 2). */
data class LiquidityLevel(
    val source: LevelSource,
    val timeframe: Timeframe,
    /** True for liquidity resting above price (buy-side), false for below. */
    val aboveMarket: Boolean,
    val price: Double,
    /** Execution bar this level became knowable on. */
    val knownFromIndex: Int,
    /** How many touches formed it; equal-level clusters carry more than one. */
    val touches: Int,
) {
    /** Sweeping buy-side liquidity above the market sets up a short, and vice versa. */
    val sweepDirection: Direction
        get() = if (aboveMarket) Direction.BEARISH else Direction.BULLISH
}

/**
 * A confirmed liquidity sweep: price took the level, then closed back (step 3).
 *
 * The reclaim is what separates a sweep from a genuine break. Without it every
 * continuation bar through a level would qualify and the trap the model is
 * built on would not have happened.
 */
data class LiquiditySweep(
    val level: LiquidityLevel,
    val direction: Direction,
    /** Bar that traded through the level. */
    val sweepIndex: Int,
    /** Bar that closed back on the original side. */
    val reclaimIndex: Int,
    /** The extreme reached beyond the level; the stop sits behind it. */
    val extreme: Double,
    val reclaimClose: Double,
    val timestamp: Long,
)

/**
 * Where the model stands on the last closed bar.
 *
 * It describes now, never the past: an arrow from three hundred bars ago is
 * not "entry ready".
 */
enum class SweepState {
    /** No usable data. */
    IDLE,

    /** Levels are marked but the higher timeframe has no direction yet. */
    LEVELS_MARKED,

    /** The bias is set and no setup is in progress: waiting for a sweep. */
    BIAS_SET,

    /** A sweep with the bias has reclaimed and the entry may still form. */
    WAIT_ENTRY,

    /** A signal confirmed on the last closed bar. */
    ENTRY_READY,

    /** The newest signal has reached neither its stop nor its target yet. */
    IN_TRADE,
}

/**
 * A sweep that has reclaimed with the bias and is still waiting for its entry
 * when the series ends.
 *
 * It is not a signal: the entry may never come, and the trade may still be
 * refused for its reward. It ends when [expiresAtIndex] passes or price trades
 * at [invalidation].
 */
data class PendingSweepSetup(
    val sweep: LiquiditySweep,
    val bias: SweepBias,
    val entryMode: EntryMode,
    /** Last bar the entry may form on. */
    val expiresAtIndex: Int,
    /** The stop the trade would use; trading it ends the setup. */
    val invalidation: Double,
    /** The price a retest must reach, or null when the mode waits for none. */
    val retestTrigger: Double?,
) {
    val direction: Direction get() = sweep.direction
}

/** What became of a signal on the bars after its entry. */
enum class SweepOutcome {
    /** Neither the stop nor the target has traded yet. */
    OPEN,

    /** The target traded before the stop. */
    TARGET,

    /** The stop traded first, or on the same bar as the target. */
    STOP,
}

/**
 * The fate of one signal, as far as the loaded bars show it.
 *
 * Kept apart from the signal on purpose: the signal is fixed on the bar it
 * confirmed, while its outcome is only learned later. Folding one into the
 * other would make a finished arrow differ from the live one it was.
 */
data class SweepTradeResult(
    val signalKey: String,
    val outcome: SweepOutcome,
    /** Bar the stop or target traded on, or null while open. */
    val exitIndex: Int?,
    val exitPrice: Double?,
    /** Result in multiples of the risk, before costs; null while open. */
    val r: Double?,
)

/**
 * Count of what the signals on the loaded bars did, before spread and
 * commission.
 *
 * It is a description of these bars, not a promise about the next ones, and a
 * small sample says little: [resolved] is part of the answer.
 */
data class SweepTrackRecord(
    val signals: Int,
    val targets: Int,
    val stops: Int,
    val open: Int,
    /** Sum of [SweepTradeResult.r] over the resolved signals. */
    val totalR: Double,
    /**
     * Median distance from entry to stop, in percent of the entry price, or
     * null when unknown. Costs are paid on price while results are counted in
     * R, so a small stop means costs take a large share of each R: a round
     * trip costing 0.1% of price is a whole R against a 0.1% stop.
     */
    val medianRiskPercent: Double? = null,
) {
    val resolved: Int get() = targets + stops

    /** Share of resolved signals that reached the target, or null with none. */
    val winRate: Double? get() = if (resolved == 0) null else targets.toDouble() / resolved

    /** Average result per resolved signal in R, or null with none. */
    val expectancyR: Double? get() = if (resolved == 0) null else totalR / resolved

    /** One line for people and for Master AI, numbers included. */
    fun summary(): String {
        val expectancy = expectancyR ?: return "No finished trades on the loaded bars yet"
        val rate = (winRate ?: 0.0) * 100.0
        val head = String.format(
            java.util.Locale.US,
            "%d finished on the loaded bars: %d target, %d stop (%.0f%%), %+.2fR per trade before costs",
            resolved,
            targets,
            stops,
            rate,
            expectancy,
        )
        val openPart = if (open > 0) ", $open open" else ""
        val stopPart = medianRiskPercent
            ?.let { String.format(java.util.Locale.US, "; median stop %.2f%% of price", it) }
            .orEmpty()
        return head + openPart + stopPart
    }

    companion object {
        val EMPTY = SweepTrackRecord(signals = 0, targets = 0, stops = 0, open = 0, totalR = 0.0)
    }
}

/** How the entry was confirmed (step 4). */
enum class SweepEntryType { RECLAIM_CLOSE, RETEST, CHOCH_RETEST }

/** A fully confirmed, tradeable setup. */
data class LiquiditySweepSignal(
    val symbol: String,
    val executionTimeframe: Timeframe,
    val bias: SweepBias,
    val sweep: LiquiditySweep,
    val entryType: SweepEntryType,
    val entryIndex: Int,
    val timestamp: Long,
    val entry: Double,
    val stop: Double,
    val target: Double,
    val reasons: List<String>,
) {
    val direction: Direction get() = sweep.direction

    val risk: Double get() = kotlin.math.abs(entry - stop)

    val riskReward: Double
        get() = if (risk <= 0.0) 0.0 else kotlin.math.abs(target - entry) / risk

    /**
     * Structural identity of the setup.
     *
     * Built from the level, the sweep and the entry bar only, so recalculation
     * noise or a changed target cannot manufacture a second arrow for one
     * objectively confirmed sweep.
     */
    val key: String
        get() = "$symbol|${executionTimeframe.label}|${direction.name}|" +
            "${sweep.level.price}|${sweep.sweepIndex}|$entryIndex"
}

/** Everything the engine produced for one series. */
data class LiquiditySweepAnalysis(
    val bias: SweepBias?,
    val levels: List<LiquidityLevel>,
    /** The levels still in play on the last bar: alive, not swept, not traded through. */
    val activeLevels: List<LiquidityLevel>,
    val sweeps: List<LiquiditySweep>,
    val signals: List<LiquiditySweepSignal>,
    val state: SweepState,
    val statusText: String,
    /** Outcome of every signal in [signals], by [LiquiditySweepSignal.key]. */
    val results: Map<String, SweepTradeResult> = emptyMap(),
    /** What the signals in [signals] did on the loaded bars. */
    val record: SweepTrackRecord = SweepTrackRecord.EMPTY,
    /** The setup still waiting for its entry on the last bar, if any. */
    val pending: PendingSweepSetup? = null,
    /** The newest signal while it has reached neither stop nor target. */
    val openSignal: LiquiditySweepSignal? = null,
    /**
     * First bar whose arrows do not depend on how much older history is
     * loaded. Before it, the levels that formed before the first bar are
     * missing, so a longer series can still change what is found there.
     */
    val settledFromIndex: Int = 0,
) {
    companion object {
        fun empty(reason: String) = LiquiditySweepAnalysis(
            bias = null,
            levels = emptyList(),
            activeLevels = emptyList(),
            sweeps = emptyList(),
            signals = emptyList(),
            state = SweepState.IDLE,
            statusText = reason,
        )
    }
}
