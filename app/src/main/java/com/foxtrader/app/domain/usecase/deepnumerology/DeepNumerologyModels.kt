package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs

/** Explicit zone lifecycle states. Only CONFIRMED/VALIDATED/TRIGGERED states may hold a signal. */
enum class ZoneState(val label: String) {
    DISCOVERED("Discovered"),
    WATCHING("Watching"),
    TOUCHED("Touched"),
    CONFIRMED("Confirmed"),
    VALIDATED("Validated"),
    TRIGGERED("Triggered"),
    RESOLVED("Resolved"),
    REJECTED("Rejected"),
    INVALIDATED("Invalidated"),
    EXPIRED("Expired"),
    CONFLICTED("Conflicted"),
    ;

    val terminal: Boolean get() = this == INVALIDATED || this == EXPIRED
}

/** Display modes of the standalone Deep Numerology chart study. */
enum class NumerologyDisplayMode(val label: String) {
    /** SMART (default): validated BUY/SELL arrows, active zones, open trade levels, compact win rate. */
    SMART("SMART"),

    /** PRO view: validated history, zones, outcome markers, entry/stop/target and evidence on tap.
     *  The enum name is kept for stored-settings compatibility; the UI label is PRO. */
    GEOMETRY("PRO"),

    /** RESEARCH view: all candidates, rejected and experimental records, formulas, failure reasons,
     *  forecasts, calibration and research log. Enum name kept for stored-settings compatibility;
     *  the UI label is RESEARCH. */
    DEEP_X_RAY("RESEARCH"),
}

/** The twenty numerical engines. IDs are stable and appear in the experiment registry. */
enum class NumerologyEngine(val id: String, val label: String, val family: String) {
    GANN_SQUARE_OF_NINE("G01", "Gann Square of 9", "geometry"),
    GANN_SQUARE_OF_144("G02", "Gann Square of 144", "geometry"),
    HEXAGONAL("G03", "Hexagonal geometry", "geometry"),
    FIBONACCI("G04", "Fibonacci", "sequence"),
    LUCAS("G05", "Lucas numbers", "sequence"),
    DIGITAL_ROOT("G06", "Digital root", "number"),
    MODULAR("G07", "Modular arithmetic", "number"),
    THREE_SIX_NINE("G08", "3-6-9", "number"),
    PRIMES("G09", "Prime numbers", "sequence"),
    GOLDEN_RATIO("G10", "Golden ratio", "ratio"),
    DEEP_GEOMETRY("G11", "Deep geometry", "geometry"),
    HARMONIC("G12", "Harmonic resonance", "cycle"),
    FOURIER("G13", "Fourier", "cycle"),
    WAVELET("G14", "Wavelets", "cycle"),
    FRACTAL("G15", "Fractal mathematics", "cycle"),
    PHASE_SYNC("G16", "Phase synchronization", "phase"),
    PRICE_TIME_SQUARING("G17", "Price-time squaring", "geometry"),
    NUMERICAL_SYMMETRY("G18", "Numerical symmetry", "geometry"),
    SYMBOLIC_REGRESSION("G19", "Symbolic regression", "research"),
    NUMERICAL_EVOLUTION("G20", "Numerical evolution", "research"),
    ;

    val isCycleOnly: Boolean get() = this == HARMONIC || this == FOURIER || this == WAVELET || this == FRACTAL || this == PHASE_SYNC
    val isResearch: Boolean get() = this == SYMBOLIC_REGRESSION || this == NUMERICAL_EVOLUTION

    companion object {
        val inferenceEngines: List<NumerologyEngine> get() = entries.filter { !it.isResearch }
        val defaultEnabled: Set<NumerologyEngine> get() = inferenceEngines.toSet()
    }
}

/** How much evidence backs one engine right now. */
enum class EngineReadiness(val label: String) { VALIDATED("validated"), EXPERIMENTAL("experimental"), DISABLED("disabled") }

/** A single price projection from one numerical engine. */
data class NumerologyProjection(
    val price: Double,
    val engine: NumerologyEngine,
    /** Bar open time of the confirmed anchor that produced this level. */
    val anchorTimeUtcMs: Long,
    val label: String,
    /** True when the projection is above the price at the moment it was built. */
    val abovePrice: Boolean,
)

data class ResonanceZone(
    val id: String,
    val low: Double,
    val high: Double,
    val center: Double,
    val role: ZoneRole,
    val projections: List<NumerologyProjection>,
    /** Independent engines that have at least one projection in this zone. */
    val engines: Set<NumerologyEngine>,
    /** 0..100 resonance score. It is NOT a probability. */
    val score: Double,
    /** 0..1 share of the score explained by independent engine convergence. */
    val convergence: Double,
    /** 0..1 shrunk historical win share of the engines in this zone. */
    val reliability: Double,
    /** 0..1 cycle/phase agreement at the time the zone was built. */
    val phaseAlignment: Double,
    /** 0..1 agreement of projections inside the tolerance band. */
    val stability: Double,
    /** Bar index at which this zone first existed (anchors confirmed no later than this bar). */
    val firstSeenBar: Int,
    /** True when the zone is still active at the newest analysed bar. */
    val active: Boolean = true,
    /** Number of independent evidence families in [engines]. */
    val independentFamilies: Int = 0,
    /** 0..1 freshness of the zone; falls as the zone ages without a touch. */
    val freshness: Double = 1.0,
    /** Bars since the zone was first discovered. */
    val ageBars: Int = 0,
    /** Number of closed bars that touched the zone. */
    val touches: Int = 0,
    /** Number of touches that closed back on the origin side. */
    val rejections: Int = 0,
    /** Current lifecycle state. */
    val state: ZoneState = ZoneState.DISCOVERED,
    /** Why the zone was invalidated, expired or conflicted; empty otherwise. */
    val stateReason: String = "",
)

enum class ZoneRole(val label: String) { SUPPORT("Support"), RESISTANCE("Resistance"), NEUTRAL("Level") }

/** Optional pointer from a projection to a zone. */
data class NumerologyLevel(val zone: ResonanceZone)

enum class SignalDirection(val label: String) {
    BUY("BUY"),
    SELL("SELL"),
    ;

    val sign: Int get() = if (this == BUY) 1 else -1
}

/** Lifecycle of a forecast or a confirmed signal. */
enum class NumerologyPhase(val label: String) {
    DISCOVERED("Discovered"),
    PROJECTED("Projected"),
    WATCHING("Watching"),
    TOUCHED("Touched"),
    INTERACTION("Interaction"),
    CONFIRMATION("Confirmed"),
    VALIDATED_SIGNAL("Validated signal"),
    TRIGGERED("Triggered"),
    RESOLVED("Resolved"),
    REJECTED("Rejected"),
    INVALIDATED("Invalidated"),
    EXPIRED("Expired"),
    CONFLICTED("Conflicted"),
}

/** Outcome of a confirmed signal. Expired and void outcomes are kept out of the binary win rate. */
enum class SignalOutcome(val label: String, val binary: Boolean = false) {
    UNRESOLVED("Unresolved"),
    WIN("TP win", binary = true),
    LOSS("SL loss", binary = true),
    EXPIRED_PROFIT("Expired +"),
    EXPIRED_LOSS("Expired −"),
    EXPIRED_FLAT("Expired ="),
    VOID("Void"),
    ;

    val isResolved: Boolean get() = this != UNRESOLVED
    val isWin: Boolean get() = this == WIN || this == EXPIRED_PROFIT
    val isLoss: Boolean get() = this == LOSS || this == EXPIRED_LOSS
}

/** Historical backtest records and live/demo records are stored and counted separately. */
enum class RecordKind(val label: String) { HISTORICAL_BACKTEST("Backtest"), LIVE("Live / demo") }

/**
 * A confirmed numerical signal. Projection fields are fixed when the
 * confirmation bar closes; only outcome fields may be filled later and only once.
 */
data class NumerologySignal(
    val id: String,
    val symbol: String,
    val timeframe: String,
    val provider: String,
    val direction: SignalDirection,
    /** Resonance zone that produced this signal. */
    val zoneId: String,
    /** Bar open time of the confirmation candle. */
    val barOpenTimeMs: Long,
    /** Actual confirmation timestamp: close time of the confirmation candle. */
    val confirmationTimeMs: Long,
    /** Open time of the newest candle used to confirm this signal. */
    val dataCutoffMs: Long,
    val anchorTimeUtcMs: Long,
    val zoneLow: Double,
    val zoneHigh: Double,
    val zoneCenter: Double,
    val zoneScore: Double,
    val engines: Set<NumerologyEngine>,
    val entry: Double,
    val stop: Double,
    val target: Double,
    val horizonBars: Int,
    val expiryTimeMs: Long,
    val spread: Double,
    val commission: Double,
    val phaseAtCreation: NumerologyPhase,
    val validatedAtCreation: Boolean,
    val formulaVersion: String,
    val parameterHash: String,
    val forecastId: String,
    val featureSnapshot: Map<String, Double>,
    val recordKind: RecordKind,
    val dataQuality: String,
    val outcome: SignalOutcome = SignalOutcome.UNRESOLVED,
    val phase: NumerologyPhase = NumerologyPhase.CONFIRMATION,
    val resolvedAtMs: Long? = null,
    val exitPrice: Double? = null,
    /** Result in R, before costs. */
    val rGross: Double? = null,
    /** Result in R, after spread, commission and slippage expressed in price units. */
    val rNet: Double? = null,
    /** Close time of the bar at which the producing zone was first discovered. */
    val discoveryTimeMs: Long = 0L,
    /** Assumed slippage in price units (round trip), added to spread and commission. */
    val slippage: Double = 0.0,
) {
    val risk: Double get() = abs(entry - stop)
    val reward: Double get() = abs(target - entry)
    val isOpen: Boolean get() = outcome == SignalOutcome.UNRESOLVED
    val costPerUnit: Double get() = spread + commission + slippage

    /** Live R at [price], before costs. */
    fun liveR(price: Double): Double = if (risk > 0.0) direction.sign * (price - entry) / risk else 0.0
}

/**
 * A forecast recorded BEFORE its outcome is known. A later version is a new
 * record; the original projection fields are never rewritten.
 */
data class NumerologyForecast(
    val id: String,
    val symbol: String,
    val timeframe: String,
    val provider: String,
    val createdAtMs: Long,
    val dataCutoffMs: Long,
    val barIndex: Int,
    val zoneLow: Double,
    val zoneHigh: Double,
    val zoneCenter: Double,
    val zoneScore: Double,
    val engines: Set<NumerologyEngine>,
    /** Expected reaction direction, or null when the evidence is balanced. */
    val directionBias: SignalDirection?,
    /** Candidate price interval for the interaction. */
    val intervalLow: Double,
    val intervalHigh: Double,
    /** Earliest and latest bar close times at which interaction is expected. */
    val earliestInteractionMs: Long,
    val latestInteractionMs: Long,
    /** Calibrated interaction probability, or null when the supporting sample is too small. */
    val interactionProbability: Double?,
    val upReactionProbability: Double?,
    val downReactionProbability: Double?,
    val continuationProbability: Double?,
    /** Half-width of the uncertainty band, in ATR units. */
    val uncertaintyAtr: Double,
    val supportingSample: Int,
    val formulaVersion: String,
    val parameterHash: String,
    val recordKind: RecordKind,
    val resolved: Boolean = false,
    val interacted: Boolean? = null,
    val interactionTimeMs: Long? = null,
    val reactionDirection: SignalDirection? = null,
    val resolutionNote: String = "",
) {
    val probabilityIsCalibrated: Boolean get() = interactionProbability != null
}

/** Recent engine context used for scoring and the Deep X-Ray panel. */
data class CycleContext(
    val harmonicPeriodBars: Double? = null,
    val harmonicCoherence: Double = 0.0,
    val harmonicStability: Double = 0.0,
    val fundamentalPhaseRad: Double? = null,
    val spectralEntropy: Double? = null,
    val dominantFourierPeriod: Double? = null,
    val fourierPeaks: List<FourierEngine.Peak> = emptyList(),
    val waveletCrossScale: Double = 0.0,
    val waveletTransient: Boolean = false,
    val waveletDetailZ: List<Double> = emptyList(),
    val hurst: Double? = null,
    val hurstCiLow: Double? = null,
    val hurstCiHigh: Double? = null,
    val rsHurst: Double? = null,
    val fractalDimension: Double? = null,
    val multifractalWidth: Double? = null,
    val recurrenceRate: Double? = null,
    val phaseAligned: Boolean = false,
    val cycleLocking: Double = 0.0,
    val scaleLocking: Double = 0.0,
    val pricePhaseRad: Double? = null,
    val cyclePhaseRad: Double? = null,
    val atr: Double = 0.0,
) {
    /** When the next cycle trough/peak is expected, in bars from the context bar. */
    val nextCycleTurnBars: Double? get() = harmonicPeriodBars?.let { it / 2.0 }
}

/** Engine-level contribution for the X-ray panel. */
data class EngineContribution(
    val engine: NumerologyEngine,
    val readiness: EngineReadiness,
    val projectionCount: Int,
    val nearestDistanceAtr: Double?,
    val inZones: Int,
    val note: String,
)

/** Ablation: how much the resonance score of the strongest zone drops without one engine. */
data class AblationResult(val engine: NumerologyEngine, val scoreWithout: Double, val delta: Double)

/** A predicted time window from a cycle or phase engine. */
data class CycleWindow(
    val engine: NumerologyEngine,
    val earliestBar: Int,
    val latestBar: Int,
    val label: String,
)

/** One research experiment (symbolic regression or evolution) kept for reproducibility. */
data class ResearchReport(
    val datasetHash: String,
    val seed: Long,
    val gene: NumExpr? = null,
    val formula: String = "",
    val trainScore: Double = Double.NaN,
    val validationScore: Double = Double.NaN,
    val holdoutScore: Double? = null,
    val holdoutEvaluated: Boolean = false,
    val baselineScore: Double = 0.0,
    val promoted: Boolean = false,
    val evaluations: Int = 0,
    val generations: Int = 0,
    val stoppedBy: String = "",
    val records: List<ExperimentRecord> = emptyList(),
    val note: String = "",
)

/** One complete, immutable analysis snapshot. */
data class DeepNumerologyAnalysis(
    val symbol: String = "",
    val timeframe: String = "",
    val provider: String = "",
    val parametersHash: String = "",
    val formulaVersion: String = NumerologySpec.FORMULA_VERSION,
    val barsAnalysed: Int = 0,
    val fromTimeMs: Long = 0L,
    val toTimeMs: Long = 0L,
    val dataGaps: Int = 0,
    val context: CycleContext = CycleContext(),
    val zones: List<ResonanceZone> = emptyList(),
    val signals: List<NumerologySignal> = emptyList(),
    val forecasts: List<NumerologyForecast> = emptyList(),
    val cycleWindows: List<CycleWindow> = emptyList(),
    /** Live state of zones interacting with the newest closed bar. */
    val watches: List<ZoneWatch> = emptyList(),
    val contributions: List<EngineContribution> = emptyList(),
    val ablation: List<AblationResult> = emptyList(),
    val research: ResearchReport? = null,
    /** Reason why no signal is shown right now, when applicable. */
    val noSignalReason: String = "",
    /** Candidate and blocked counts of the signal governor for this scan. */
    val governor: GovernorStats = GovernorStats(),
) {
    val activeZones: List<ResonanceZone> get() = zones.filter { it.active }
    val latestSignals: List<NumerologySignal> get() = signals.takeLast(50)
    val validatedNow: Boolean get() = signals.lastOrNull { it.isOpen }?.validatedAtCreation == true
}

/** A zone currently being watched on the newest closed bar. */
data class ZoneWatch(
    val zoneId: String,
    val role: ZoneRole,
    val phase: NumerologyPhase,
    val low: Double,
    val high: Double,
    val center: Double,
    val score: Double,
    val engines: Set<NumerologyEngine>,
    /** Close that would confirm a trade, when price is inside the zone. */
    val confirmAbove: Double? = null,
    val confirmBelow: Double? = null,
    val candlesLeft: Int = 0,
)

/** Filter for the performance panel. */
data class SignalFilter(
    val engine: NumerologyEngine? = null,
    val direction: SignalDirection? = null,
    val outcome: SignalOutcome? = null,
    val recordKind: RecordKind? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val minHorizon: Int? = null,
    val maxHorizon: Int? = null,
) {
    fun matches(s: NumerologySignal): Boolean {
        if (engine != null && engine !in s.engines) return false
        if (direction != null && s.direction != direction) return false
        if (outcome != null && s.outcome != outcome) return false
        if (recordKind != null && s.recordKind != recordKind) return false
        if (fromMs != null && s.confirmationTimeMs < fromMs) return false
        if (toMs != null && s.confirmationTimeMs > toMs) return false
        if (minHorizon != null && s.horizonBars < minHorizon) return false
        if (maxHorizon != null && s.horizonBars > maxHorizon) return false
        return true
    }
}

/** Stable spec constants. */
object NumerologySpec {
    const val FORMULA_VERSION = "DN-OMEGA-3.0.0"
    const val MIN_BARS = 80
    const val MAX_BARS = 6_000
    /** Resolved forecasts kept in the archive; signals are never dropped. */
    const val MAX_FORECASTS_RETAINED = 4_000
}
