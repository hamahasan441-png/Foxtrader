package com.foxtrader.app.domain.usecase.snromega.model

import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import kotlinx.serialization.Serializable

/** Which side of price a zone defends. */
enum class SnrRole {
    SUPPORT,
    RESISTANCE,
    ;

    val opposite: SnrRole get() = if (this == SUPPORT) RESISTANCE else SUPPORT

    /** Direction price travels when the zone holds. */
    val holdDirection: Direction get() = if (this == SUPPORT) Direction.BULLISH else Direction.BEARISH

    /** Direction price travels when the zone fails. */
    val breakDirection: Direction get() = opposite.holdDirection
}

/**
 * Generic, objectively defined zone patterns.
 *
 * The SNRZ textbook patterns are deliberately absent: their definitions live in
 * a document this project does not have. See [SnrzRulebook].
 */
enum class SnrPattern(val label: String, val shortTag: String) {
    /** Band between the low and the body of a confirmed swing-low candle. */
    SWING_SUPPORT("Swing support", "S"),

    /** Band between the body and the high of a confirmed swing-high candle. */
    SWING_RESISTANCE("Swing resistance", "R"),

    /** A support zone broken by accepted closes, now defended from below. */
    SUPPORT_TURNED_RESISTANCE("Broken support → resistance", "S→R"),

    /** A resistance zone broken by accepted closes, now defended from above. */
    RESISTANCE_TURNED_SUPPORT("Broken resistance → support", "R→S"),
    ;

    val isFlip: Boolean get() = this == SUPPORT_TURNED_RESISTANCE || this == RESISTANCE_TURNED_SUPPORT
}

/**
 * Zone lifecycle.
 *
 * [allowedNext] is the whole contract: the tracker refuses any transition that
 * is not listed, so an impossible history cannot be recorded.
 */
enum class SnrLifecycle(val isTerminal: Boolean = false) {
    /** Swing confirmed, but price has not yet moved away decisively. */
    CANDIDATE,

    /** Displacement away from the swing is confirmed. */
    CONFIRMED,

    /** Confirmed and never revisited. */
    FRESH,

    /** Revisited at least once. */
    TESTED,

    /** Tested, and the latest reaction is at least as strong as the first. */
    STRENGTHENING,

    /** Tested, and reactions are decaying. */
    WEAKENING,

    /** Price is deep inside, or a wick has already pierced the far edge. */
    CRITICAL,

    /** A close beyond the far edge, not yet accepted. */
    BREAK_PENDING,

    /** Acceptance beyond the far edge. */
    BROKEN,

    /** Broken, and price moved away on the other side: a flipped zone exists. */
    INVERTED(isTerminal = true),

    /** Retired without inverting: too old, exhausted, or superseded. */
    EXPIRED(isTerminal = true),
    ;

    /** True while the zone can still be approached, tested and traded. */
    val isTradable: Boolean
        get() = when (this) {
            CONFIRMED, FRESH, TESTED, STRENGTHENING, WEAKENING, CRITICAL, BREAK_PENDING -> true
            CANDIDATE, BROKEN, INVERTED, EXPIRED -> false
        }

    val allowedNext: Set<SnrLifecycle>
        get() = when (this) {
            CANDIDATE -> setOf(CONFIRMED, EXPIRED)
            CONFIRMED -> setOf(FRESH, TESTED, EXPIRED)
            FRESH -> setOf(TESTED, EXPIRED)
            TESTED -> setOf(STRENGTHENING, WEAKENING, CRITICAL, BREAK_PENDING, BROKEN, EXPIRED)
            STRENGTHENING -> setOf(TESTED, WEAKENING, CRITICAL, BREAK_PENDING, BROKEN, EXPIRED)
            WEAKENING -> setOf(TESTED, STRENGTHENING, CRITICAL, BREAK_PENDING, BROKEN, EXPIRED)
            CRITICAL -> setOf(TESTED, STRENGTHENING, WEAKENING, BREAK_PENDING, BROKEN, EXPIRED)
            BREAK_PENDING -> setOf(TESTED, STRENGTHENING, WEAKENING, CRITICAL, BROKEN, EXPIRED)
            BROKEN -> setOf(INVERTED, EXPIRED)
            INVERTED, EXPIRED -> emptySet()
        }
}

/** Why a zone stopped being tradable. */
enum class SnrInvalidation(val label: String) {
    NO_DISPLACEMENT("No displacement away from the swing"),
    CLOSED_THROUGH_BEFORE_CONFIRMATION("Closed through before confirmation"),
    MERGED("Overlaps an existing zone"),
    SUPERSEDED("Covered by a higher-timeframe zone"),
    ACCEPTED_BREAK("Accepted closes beyond the far edge"),
    BREAK_RECLAIMED("Break reclaimed: no clean flip"),
    BREAK_STALLED("Broken without follow-through"),
    TOO_OLD("Too old"),
    TOO_MANY_TESTS("Too many tests"),
    CAPACITY("Retired to respect the zone limit"),
}

data class SnrTransition(
    val from: SnrLifecycle,
    val to: SnrLifecycle,
    /** Open time of the closed bar on which the change became known. */
    val timestamp: Long,
)

/** Immutable public view of a zone at the latest processed bar. */
data class SnrZone(
    val id: String,
    val symbol: String,
    val provider: String,
    /** Execution timeframe the zone is being tracked on. */
    val timeframe: Timeframe,
    /** Timeframe whose swing produced the zone. */
    val originTimeframe: Timeframe,
    val role: SnrRole,
    val pattern: SnrPattern,
    val lower: Double,
    val upper: Double,
    /** Open time of the swing candle. Never the time the zone became usable. */
    val originTimestamp: Long,
    /** Open time of the bar on whose close the zone became usable, or null for a candidate. */
    val confirmedTimestamp: Long?,
    val updatedTimestamp: Long,
    val atrAtCreation: Double,
    /** Every closed bar that touched the zone. */
    val touchCount: Int,
    /** Independent visits, separated by a meaningful departure. */
    val encounterCount: Int,
    /** Completed reactions in ATR, oldest first. */
    val reactionsAtr: List<Double>,
    val strength: Int,
    val lifecycle: SnrLifecycle,
    val breakoutPressure: Int,
    val reversalEvidence: Int,
    val factors: List<SnrFactor>,
    val invalidation: SnrInvalidation?,
    val parentId: String?,
    /** Other timeframes whose swings landed inside this zone. */
    val confluentTimeframes: Set<Timeframe>,
    val transitions: List<SnrTransition>,
    val engineVersion: String,
    val configVersion: String,
) {
    val mid: Double get() = (lower + upper) / 2.0
    val width: Double get() = upper - lower

    /** Edge that price meets first. */
    val nearEdge: Double get() = if (role == SnrRole.SUPPORT) upper else lower

    /** Edge that must be accepted beyond for a break. */
    val farEdge: Double get() = if (role == SnrRole.SUPPORT) lower else upper
}

/** One named, bounded contribution to an evidence score. [push] is in -1..1; positive favours reversal. */
data class SnrFactor(val name: String, val push: Double, val weight: Double)

/** When a snapshot was taken relative to the zone. */
enum class SnrStage(val isPreArrival: Boolean) {
    APPROACH_FAR(true),
    APPROACH_MID(true),
    APPROACH_NEAR(true),
    CONTACT(false),
    POST_CONTACT(false),
}

/**
 * Everything known before price reached the zone.
 *
 * Contact measurements live in [SnrContactFeatures], a separate type a
 * pre-arrival snapshot cannot carry. That is what makes leakage a compile-time
 * impossibility rather than a review item. NaN means "not measurable here".
 */
@Serializable
data class SnrApproachFeatures(
    // Zone
    val zoneAgeBars: Double,
    val zoneWidthAtr: Double,
    val encounterCount: Double,
    val fresh: Double,
    val firstReactionAtr: Double,
    val latestReactionAtr: Double,
    val meanReactionAtr: Double,
    val medianReactionAtr: Double,
    val reactionDecay: Double,
    val originDisplacementAtr: Double,
    val timeframeRank: Double,
    val confluentTimeframes: Double,
    val flipped: Double,
    // Approach
    val distanceAtr: Double,
    val velocity: Double,
    val acceleration: Double,
    val efficiency: Double,
    val bodyExpansion: Double,
    val wickRatio: Double,
    val consecutiveBars: Double,
    val pullbackDepthAtr: Double,
    val pullbackDecay: Double,
    val rangeSlope: Double,
    val pressureSlope: Double,
    val timeNearZone: Double,
    // Context
    val atrPercentile: Double,
    val trendAlignment: Double,
    val higherTrendAlignment: Double,
    val barsSinceStructureBreak: Double,
    val opposingDistanceAtr: Double,
    val restingSwingDistanceAtr: Double,
    val sessionOrdinal: Double,
    val missingBarRatio: Double,
    /** Provider tick volume against its own recent mean. A proxy, never order flow. */
    val tickVolumeRatio: Double,
)

/** Measurements that exist only once price has touched the zone. */
@Serializable
data class SnrContactFeatures(
    val barsInContact: Double,
    val penetrationAtr: Double,
    val maxPenetrationAtr: Double,
    val penetrationOfWidth: Double,
    val rejectionStrength: Double,
    val closeLocation: Double,
    val closesInside: Double,
    val closesBeyond: Double,
    val swept: Double,
    val reclaimed: Double,
)

/** Mutually exclusive outcome of one encounter. */
enum class SnrOutcome { BREAKOUT, REVERSAL, UNRESOLVED }

data class SnrProbability(
    /** Null once the zone has been reached. */
    val reach: Double?,
    val breakout: Double,
    val reversal: Double,
    val unresolved: Double,
    /** Resolved encounters behind the estimate. */
    val samples: Int,
    /** 95% interval on [reversal]. */
    val reversalLow: Double,
    val reversalHigh: Double,
    /** What a random walk would give from the same position. The number to beat. */
    val chanceReversal: Double,
)

enum class SnrEvidenceStatus(val label: String) {
    /** Frequencies measured on enough already-resolved encounters. */
    MEASURED("MEASURED"),

    /** A deterministic score only. Never shown as a probability. */
    SCORE_ONLY("SCORE"),
    INSUFFICIENT_EVIDENCE("INSUFFICIENT EVIDENCE"),
}

data class SnrPrediction(
    val breakoutPressure: Int,
    val reversalEvidence: Int,
    val status: SnrEvidenceStatus,
    val probability: SnrProbability?,
    val modelVersion: String,
)

/** Point-in-time prediction record. Written once and never revised. */
data class SnrSnapshot(
    val id: String,
    val zoneId: String,
    val stage: SnrStage,
    /** Approach number for this zone, so stages of one approach can be joined. */
    val episode: Int,
    val timestamp: Long,
    val price: Double,
    val atr: Double,
    val approach: SnrApproachFeatures,
    val contact: SnrContactFeatures?,
    val prediction: SnrPrediction,
    val engineVersion: String,
    val configVersion: String,
) {
    init {
        require(!stage.isPreArrival || contact == null) { "Contact features leaked into a pre-arrival snapshot" }
    }
}

/** What later happened to a snapshot. Stored apart from it. */
data class SnrOutcomeRecord(
    val snapshotId: String,
    val zoneId: String,
    val stage: SnrStage,
    val reached: Boolean,
    /** Null when the zone was never reached inside the horizon. */
    val outcome: SnrOutcome?,
    /** Both barriers fell inside one bar, so the order is unknowable from OHLC. */
    val ambiguous: Boolean,
    val resolvedTimestamp: Long,
    val barsToResolution: Int,
)

enum class SnrEncounterResult { ONGOING, HELD, BROKEN }

data class SnrEncounter(
    val id: String,
    val zoneId: String,
    val ordinal: Int,
    val startTimestamp: Long,
    val endTimestamp: Long?,
    val bars: Int,
    val maxPenetrationAtr: Double,
    val swept: Boolean,
    val reclaimed: Boolean,
    val result: SnrEncounterResult,
    /** Maximum favourable excursion in ATR, or null until its window closed. */
    val reactionAtr: Double?,
)

enum class SnrSetup(val label: String) {
    SUPPORT_REVERSAL("Support reversal"),
    RESISTANCE_REVERSAL("Resistance reversal"),
    RESISTANCE_BREAKOUT("Resistance breakout"),
    SUPPORT_BREAKOUT("Support breakout"),
}

enum class SnrEntryStyle { REJECTION, SWEEP_RECLAIM, ACCEPTANCE, RETEST }

/** A confirmed setup. Not an order: manual confirmation still applies. */
data class SnrSignal(
    val id: String,
    val symbol: String,
    val provider: String,
    val timeframe: Timeframe,
    val zoneId: String,
    val encounterId: String,
    val setup: SnrSetup,
    val style: SnrEntryStyle,
    val direction: Direction,
    /** Open time of the closed bar that confirmed the setup. */
    val timestamp: Long,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val atr: Double,
    val evidence: Int,
    val prediction: SnrPrediction,
    /** Stop anchor and room are judged against this band. */
    val zoneLower: Double,
    val zoneUpper: Double,
    val pattern: SnrPattern,
    val originTimeframe: Timeframe,
    val reasons: List<String>,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
) {
    val risk: Double get() = kotlin.math.abs(entry - stopLoss)
    val rewardRisk: Double get() = if (risk > 0.0) kotlin.math.abs(takeProfit - entry) / risk else 0.0
}

enum class SnrExit { TARGET, STOP, TIMEOUT, OPEN }

/** Causal resolution of a signal, filled at the next bar's open. Costs are not included. */
data class SnrSignalResult(
    val signalId: String,
    val exit: SnrExit,
    val fillTimestamp: Long?,
    val fillPrice: Double?,
    val exitTimestamp: Long?,
    val exitPrice: Double?,
    val grossR: Double?,
    val bars: Int,
)

/** Structured reasons for WAIT. */
enum class SnrRejection(val label: String) {
    WARM_UP("Warming up"),
    INVALID_DATA("Invalid market data"),
    DATA_GAP("Recent gap in the data"),
    STALE_DATA("Data is stale"),
    NO_ZONE_NEARBY("No confirmed zone nearby"),
    NO_ENCOUNTER("Price is not at a zone"),
    ZONE_EXHAUSTED("Zone is weakening"),
    NO_REJECTION("No confirmed rejection"),
    NO_STRUCTURE_RESPONSE("No structural response"),
    NO_ACCEPTANCE("Break not accepted"),
    CONFIRMATION_TOO_LATE("Confirmation came too late"),
    WEAK_EVIDENCE("Evidence below the minimum"),
    HIGHER_TIMEFRAME_CONFLICT("Against the higher timeframes"),
    DIRECTION_CONFLICT("Opposite setups on one bar"),
    SPREAD_TOO_WIDE("Spread too wide"),
    SPREAD_UNKNOWN("Spread unknown"),
    RISK_VETO("Blocked by the risk or psychology veto"),
    HISTORICAL("Historical setup, not a live one"),
    INVALID_RISK("Invalid stop or target"),
    STOP_TOO_WIDE("Stop too wide"),
    NO_ROOM("Opposing zone too close"),
    DUPLICATE("Already signalled"),
    TOO_SOON("Too soon after the last signal"),
}

/** Calibration of issued probabilities, measured only on outcomes that came later. */
data class SnrCalibrationHealth(
    val resolved: Int,
    val brier: Double?,
    /** Brier score of quoting random-walk odds instead. */
    val baselineBrier: Double?,
    val calibrationError: Double?,
) {
    /** Positive means the estimates beat random-walk odds. */
    val skill: Double?
        get() = if (brier == null || baselineBrier == null || baselineBrier <= 0.0) null else 1.0 - brier / baselineBrier

    companion object {
        val NONE = SnrCalibrationHealth(0, null, null, null)
    }
}

data class SnrStats(
    val bars: Int,
    val zonesConfirmed: Int,
    val encounters: Int,
    val breakouts: Int,
    val reversals: Int,
    val unresolved: Int,
    val signals: Int,
    val targets: Int,
    val stops: Int,
    val timeouts: Int,
    val grossR: Double,
)

data class SnrOmegaAnalysis(
    val symbol: String,
    val provider: String,
    val timeframe: Timeframe,
    val lastBarTimestamp: Long?,
    val lastClose: Double?,
    val atr: Double?,
    /** Live zones, nearest first. */
    val zones: List<SnrZone>,
    /** Finished zones, oldest first, bounded by retention. */
    val archivedZones: List<SnrZone>,
    val encounters: List<SnrEncounter>,
    val snapshots: List<SnrSnapshot>,
    val outcomes: List<SnrOutcomeRecord>,
    val signals: List<SnrSignal>,
    val results: Map<String, SnrSignalResult>,
    /** Empty when the latest bar produced a signal. */
    val waitReasons: List<SnrRejection>,
    val rejections: Map<SnrRejection, Int>,
    val calibration: SnrCalibrationHealth,
    val stats: SnrStats,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
    val note: String? = null,
) {
    /** The signal confirmed on the newest closed bar, if any. */
    val latestSignal: SnrSignal? get() = signals.lastOrNull()?.takeIf { it.timestamp == lastBarTimestamp }

    /** Zones price has just come close to. A heads-up only: no direction is implied. */
    val earlyWarnings: List<SnrSnapshot>
        get() = snapshots.asReversed().takeWhile { it.timestamp == lastBarTimestamp }
            .filter { it.stage == SnrStage.APPROACH_NEAR }

    companion object {
        fun empty(
            symbol: String,
            provider: String,
            timeframe: Timeframe,
            reason: SnrRejection,
            note: String,
        ) = SnrOmegaAnalysis(
            symbol = symbol, provider = provider, timeframe = timeframe,
            lastBarTimestamp = null, lastClose = null, atr = null,
            zones = emptyList(), archivedZones = emptyList(), encounters = emptyList(),
            snapshots = emptyList(), outcomes = emptyList(), signals = emptyList(), results = emptyMap(),
            waitReasons = listOf(reason), rejections = emptyMap(),
            calibration = SnrCalibrationHealth.NONE,
            stats = SnrStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0),
            engineVersion = "", modelVersion = "", configVersion = "", note = note,
        )
    }
}
