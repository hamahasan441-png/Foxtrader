package com.foxtrader.app.domain.usecase.highwin

import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import kotlin.math.abs

/** The three exit plans of the High Win indicator. */
enum class HighWinMode(val label: String) {
    /** Strong-level breakout: half off at 0.5R, stop to entry, the rest to 3R. */
    HALF("Half"),

    /** The same breakout with a stop 1.5 times as wide and one target at 0.5R. */
    WIDE("Wide"),

    /** Daily pullback in an up trend. Buys only. */
    DIP("Dip"),
}

enum class HighWinExit(val label: String) {
    TARGET("TP"),
    STOP("SL"),

    /** The rest of a half-closed trade came back to its entry price. */
    BREAKEVEN("BE"),
    TIME("TIME"),

    /** Dip only: the daily close went back above its 5-day average. */
    RECOVERED("EXIT"),

    /** The candles that decided this trade were never loaded, so it has no result. */
    NO_DATA("NO DATA"),
}

/** One trade. Entry, stop and targets never change after the trade was first shown. */
data class HighWinTrade(
    val mode: HighWinMode,
    val side: SignalSide,
    val timeUtcMs: Long,
    val entry: Double,
    val stop: Double,
    /** Final target. Dip trades have none: they leave on a daily close. */
    val target: Double?,
    /** Where half is closed and the stop moves to the entry. */
    val halfTarget: Double? = null,
    val halfTimeUtcMs: Long? = null,
    val exitTimeUtcMs: Long? = null,
    val exitPrice: Double? = null,
    val exit: HighWinExit? = null,
    /** Result in R, before spread and other costs. */
    val r: Double? = null,
) {
    val direction: Int get() = if (side == SignalSide.BUY) 1 else -1
    val risk: Double get() = abs(entry - stop)
    val isOpen: Boolean get() = exit == null

    /**
     * Whether the trade can still be in the market at [nowMs]. An older breakout
     * without a result only waits for its M1 candles.
     */
    fun isRunning(nowMs: Long): Boolean =
        isOpen && (mode == HighWinMode.DIP || nowMs - timeUtcMs < LONGEST_BREAKOUT_MS)

    /** Stop that is in force now: the entry once half is closed. */
    val activeStop: Double get() = if (halfTimeUtcMs != null) entry else stop

    /** Part of the first risk that an open trade can still lose. */
    val openRisk: Double get() = if (isOpen && halfTimeUtcMs == null) 1.0 else 0.0

    /** The entry happened within this many minutes after [timeUtcMs]. */
    val entrySpanMinutes: Int get() = if (mode == HighWinMode.DIP) 1 else HighWinEngine.BREAKOUT_BAR_MINUTES

    /** The exit happened within this many minutes after [exitTimeUtcMs]. */
    val exitSpanMinutes: Int
        get() = when {
            exit == HighWinExit.TIME || exit == HighWinExit.RECOVERED -> 1
            mode == HighWinMode.DIP -> HighWinEngine.DAY_MINUTES
            else -> HighWinEngine.BREAKOUT_BAR_MINUTES
        }

    /** Result after a round-trip cost of [cost], given in price. */
    fun netR(cost: Double): Double? = r?.let { it - cost / risk }

    /** Result if the trade were closed at [price] now. */
    fun liveR(price: Double): Double {
        val open = direction * (price - entry) / risk
        return if (halfTimeUtcMs == null) open else HighWinEngine.HALF_R / 2 + open / 2
    }

    private companion object {
        /** The 24-hour limit plus a long weekend. */
        const val LONGEST_BREAKOUT_MS = 4 * 24 * 60 * 60_000L
    }
}

/** Trades of one mode and the period that was already judged. */
data class HighWinHistory(
    val trades: List<HighWinTrade>,
    val coveredFromUtcMs: Long,
    val coveredUntilUtcMs: Long,
)

/** +1 up, -1 down, 0 unclear. */
data class HighWinTrend(val timeframe: String, val direction: Int)

data class HighWinBreakouts(
    val half: HighWinHistory? = null,
    val wide: HighWinHistory? = null,
    val trends: List<HighWinTrend> = emptyList(),
)

data class HighWinDip(
    val history: HighWinHistory? = null,
    /** Trend by the 200-day average; null with too few daily candles. */
    val trend: HighWinTrend? = null,
    /** RSI(2) of the last closed day. */
    val rsi: Double? = null,
)

/** Won, lost, average and drawdown of closed trades, after costs. */
data class HighWinStats(
    val closed: Int,
    val wins: Int,
    val netR: Double,
    val maxDrawdownR: Double,
    val longestLosingRun: Int,
) {
    val losses: Int get() = closed - wins
    val winPercent: Double get() = if (closed == 0) 0.0 else 100.0 * wins / closed
    val averageR: Double get() = if (closed == 0) 0.0 else netR / closed

    companion object {
        /** @param cost round-trip cost in price. */
        fun of(trades: List<HighWinTrade>, cost: Double = 0.0): HighWinStats =
            ofResults(trades.sortedBy { it.exitTimeUtcMs }.mapNotNull { it.netR(cost) })

        /** @param results R of each closed trade, oldest exit first. */
        fun ofResults(results: List<Double>): HighWinStats {
            var wins = 0
            var closed = 0
            var sum = 0.0
            var peak = 0.0
            var drawdown = 0.0
            var run = 0
            var longest = 0
            for (r in results) {
                closed++
                sum += r
                if (r > 0.0) {
                    wins++
                    run = 0
                } else {
                    run++
                }
                longest = maxOf(longest, run)
                peak = maxOf(peak, sum)
                drawdown = maxOf(drawdown, peak - sum)
            }
            return HighWinStats(closed, wins, sum, drawdown, longest)
        }
    }
}
