package com.foxtrader.app.domain.usecase.sweephunter

import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import kotlin.math.abs

/** Which liquidity a sweep has to take. Entry, stop and target are the same for both. */
enum class SweepMode(val label: String) {
    /** The low of the Asian session, on a day after a daily dip in an up trend. Buys only. */
    PRIME("Prime"),

    /** The last swing high or low, in both directions. */
    SWING("Swing"),
}

enum class SweepExit(val label: String) {
    TARGET("TP"),
    STOP("SL"),
    TIME("TIME"),

    /** The candles that decided this trade were never loaded, so it has no result. */
    NO_DATA("NO DATA"),
}

/** One sweep and the 1:1 trade after it. Only the outcome changes after it was first shown. */
data class SweepTrade(
    val mode: SweepMode,
    val side: SignalSide,
    /** The swept price and the candle that made it. */
    val level: Double,
    val levelTimeUtcMs: Long,
    /** First candle beyond the level, and how many candles the sweep took: 1 is a candle sweep, more a swing sweep. */
    val sweepTimeUtcMs: Long,
    val sweepCandles: Int,
    val extreme: Double,
    /** Close of the candle that confirmed the sweep. The entry is that closing price. */
    val timeUtcMs: Long,
    val entry: Double,
    val stop: Double,
    /** Open time of the candle that ended the trade. */
    val exitTimeUtcMs: Long? = null,
    val exitPrice: Double? = null,
    val exit: SweepExit? = null,
    /** Result in R, before spread and other costs. */
    val r: Double? = null,
) {
    val direction: Int get() = if (side == SignalSide.BUY) 1 else -1
    val risk: Double get() = abs(entry - stop)
    val target: Double get() = entry + direction * risk
    val isOpen: Boolean get() = exit == null

    /** "Asia L", "Swing H": the liquidity that was taken. */
    val levelName: String get() = levelName(mode, side)

    /** Result after a round-trip cost of [cost], given in price. */
    fun netR(cost: Double): Double? = r?.let { it - cost / risk }

    /** Result if the trade were closed at [price] now. */
    fun liveR(price: Double): Double = direction * (price - entry) / risk

    companion object {
        fun levelName(mode: SweepMode, side: SignalSide): String =
            (if (mode == SweepMode.PRIME) "Asia" else "Swing") + if (side == SignalSide.BUY) " L" else " H"
    }
}

/** Trades of one mode and the period that was already judged. */
data class SweepHistory(
    val trades: List<SweepTrade>,
    val coveredFromUtcMs: Long,
    val coveredUntilUtcMs: Long,
)

enum class SweepStage {
    /** The level is untouched. */
    WAITING,

    /** Price closed beyond the level and may still come back. */
    SWEEPING,

    /** Price came back; the trade starts when a candle closes beyond [SweepWatch.confirmPrice]. */
    CONFIRMING,
}

/** A level the indicator is watching now. */
data class SweepWatch(
    val mode: SweepMode,
    val side: SignalSide,
    val stage: SweepStage,
    val level: Double,
    val levelTimeUtcMs: Long,
    val confirmPrice: Double? = null,
    /** Stop if the trade is confirmed. */
    val stop: Double? = null,
    /** Candles left before this sweep no longer counts. */
    val candlesLeft: Int = 0,
) {
    val name: String get() = SweepTrade.levelName(mode, side)
}

/** What Prime needs from the daily chart. */
data class SweepDay(val upTrend: Boolean, val rsi: Double)

data class SweepAnalysis(
    val histories: Map<SweepMode, SweepHistory> = emptyMap(),
    val watches: List<SweepWatch> = emptyList(),
    /** End of the newest closed candle; [watches] are true from this moment. */
    val untilUtcMs: Long = 0L,
    /** Null with too few daily candles. */
    val day: SweepDay? = null,
    /** Whether Prime may trade now: the last closed day was a dip in an up trend. */
    val primeDay: Boolean = false,
) {
    fun trades(modes: Set<SweepMode>): List<SweepTrade> =
        SweepMode.entries.filter { it in modes }.flatMap { histories[it]?.trades.orEmpty() }
}
