package com.foxtrader.app.domain.usecase.stronglevel

import java.io.Serializable

/** A closed M1 candle in UTC. Input contract for the engine. */
data class M1Candle(
    val timeUtcMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
) : Serializable {
    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

enum class LevelSource(val label: String) { D1("D1"), H4("H4") }

enum class PivotKind { HIGH, LOW }

enum class LevelState { ACTIVE, ARMED_BUY, ARMED_SELL, CONSUMED, EXPIRED }

enum class PoiTimeframe(val label: String, val minutes: Int) {
    M15("M15", 15),
    H1("H1", 60),
    H4("H4", 240),
}

enum class PoiType { DEMAND, SUPPLY }

enum class SignalSide(val label: String) { BUY("BUY"), SELL("SELL") }

enum class SignalStatus { OK, BLACKOUT, OPPOSING_POI, CONCURRENT }

enum class ExitReason { SL, TP, TIME }

/** A strong daily or H4 support/resistance level (pivot wick extreme). */
data class StrongLevel(
    val source: LevelSource,
    val kind: PivotKind,
    val price: Double,
    val pivotTimeUtcMs: Long,
    val activeFromUtcMs: Long,
    val expiryMinutes: Int,
    val state: LevelState,
    /** Side the level is armed for, if any. */
    val armedSide: SignalSide?,
) {
    val label: String get() = source.label
    val isArmed: Boolean get() = state == LevelState.ARMED_BUY || state == LevelState.ARMED_SELL

    /** Stable identity for "prepare once per level" bookkeeping. */
    val key: String get() = "${source.name}|${kind.name}|$price|$pivotTimeUtcMs|$activeFromUtcMs"
}

/** A "Prepare" alert candidate: armed level near price, clear of opposing POIs, no open signal. */
data class PrepareCandidate(
    val key: String,
    val level: StrongLevel,
    val side: SignalSide,
    /** Distance from the last close to the level, in ATR. */
    val distanceAtr: Double,
    val poiDistanceAtr: Double?,
)

/** A fresh or spent order-block zone detected on M15, H1 or H4. */
data class StrongLevelPoi(
    val timeframe: PoiTimeframe,
    val type: PoiType,
    val low: Double,
    val high: Double,
    val candleTimeUtcMs: Long,
    val activeFromUtcMs: Long,
    val firstTouchUtcMs: Long?,
    val invalidatedUtcMs: Long?,
    /** True only while no candle touched it, none closed through it, and it is younger than its life. */
    val freshAtEnd: Boolean,
)

/**
 * A level-touch signal. Time, side, entry, SL and TP are frozen at creation
 * and never change afterwards (no repaint).
 */
data class StrongLevelSignal(
    val symbol: String,
    val timeUtcMs: Long,
    val side: SignalSide,
    val level: Double,
    val source: LevelSource,
    val pivotTimeUtcMs: Long,
    val atr: Double,
    val poiDistanceAtr: Double?,
    val status: SignalStatus,
    val entry: Double,
    val sl: Double,
    val tp: Double,
    val taken: Boolean = false,
    val exitTimeUtcMs: Long? = null,
    val exitPrice: Double? = null,
    val exitReason: ExitReason? = null,
    val rGross: Double? = null,
    /** True for a signal found by catch-up processing after a disconnect or restart. */
    val late: Boolean = false,
    /** Length of the candles this signal was found on: 1 = M1 study, more = chart-candle scan. */
    val barMinutes: Int = 1,
    val strategy: StrongLevelStrategy = StrongLevelStrategy.V1,
    /** The BOS and IDM steps of a LiT trade. */
    val lit: StrongLevelLitMarks? = null,
) {
    /** Deduplication key: symbol + touch minute + side. */
    val dedupeKey: String get() = "$symbol|$timeUtcMs|${side.name}"

    val rewardRisk: Double get() = kotlin.math.abs(tp - entry) / kotlin.math.abs(entry - sl)
    val levelSourceLabel: String get() = source.label
    val isOpen: Boolean get() = taken && exitReason == null

    /** Closed above zero before costs, whether by target or by time. */
    val isWin: Boolean get() = (rGross ?: 0.0) > 0.0
}

/** Provisional between-close state: an armed level is being touched right now. */
data class ProvisionalTouch(
    val level: StrongLevel,
    val side: SignalSide,
    val livePrice: Double,
    /** The engine has NOT confirmed this. A signal appears only after the M1 close. */
    val confirmed: Boolean = false,
)

/** Events emitted while feeding closed candles, for UI/notifications/persistence. */
sealed class StrongLevelEvent {
    data class LevelActivated(val level: StrongLevel) : StrongLevelEvent()

    data class LevelStateChanged(val level: StrongLevel, val previous: LevelState) : StrongLevelEvent()

    data class PoiActivated(val poi: StrongLevelPoi) : StrongLevelEvent()

    data class PoiFirstTouched(val poi: StrongLevelPoi) : StrongLevelEvent()

    data class SignalEmitted(val signal: StrongLevelSignal) : StrongLevelEvent()

    data class SignalClosed(val signal: StrongLevelSignal) : StrongLevelEvent()
}

/** Chart data contract version for persisted snapshots. */
internal const val STRONG_LEVEL_SNAPSHOT_VERSION = 1

/** History coverage state shown by the indicator panel. */
sealed class HistoryCoverage {
    data class Insufficient(val days: Double) : HistoryCoverage()

    data class Partial(val days: Double) : HistoryCoverage()

    data class Full(val days: Double) : HistoryCoverage()
}

/** Feed state: STALE stops new alerts; UNKNOWN_OFFSET blocks signals until the user sets it. */
sealed class FeedState {
    data object Live : FeedState()

    data object Stale : FeedState()

    data class UnknownBrokerOffset(val reason: String) : FeedState()
}

/** A minute of the no-entry window etc. for the UI clock. */
internal fun minuteOfDayUtc(timeUtcMs: Long): Int =
    Math.floorMod(timeUtcMs / 60_000L, 1440L).toInt()
