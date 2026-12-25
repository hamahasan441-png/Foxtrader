package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs
import kotlin.math.max

/**
 * V3 intelligence layers that sit between mathematical discovery and a trading
 * signal: independent evidence families, market context, price-reaction
 * confirmation rules and the signal governor.
 *
 * A mathematical price level is never a trading signal on its own. A level
 * must survive clustering, context, closed-candle confirmation and the
 * governor before it becomes a record.
 */

/** Independent evidence family. Correlated formulas share a family and count once in convergence. */
enum class EvidenceFamily(val label: String) {
    GEOMETRY("geometry"),
    SEQUENCE("sequence"),
    NUMBER("number"),
    SYMMETRY_TIME("symmetry-time"),
    CYCLE("cycle"),
    RESEARCH("research"),
}

/**
 * Maps every engine to its independent evidence family. Square-of-Nine,
 * Square-of-144, Hexagonal and Deep Geometry are all root/fractal geometry of
 * the same anchor, so they are one family. Fibonacci, Lucas, primes and the
 * golden ratio are all sequence/ratio projections of the anchor, so they are
 * one family. Digital root, modular arithmetic and 3-6-9 are one number family.
 */
fun NumerologyEngine.evidenceFamily(): EvidenceFamily = when (this) {
    NumerologyEngine.GANN_SQUARE_OF_NINE,
    NumerologyEngine.GANN_SQUARE_OF_144,
    NumerologyEngine.HEXAGONAL,
    NumerologyEngine.DEEP_GEOMETRY,
    -> EvidenceFamily.GEOMETRY
    NumerologyEngine.FIBONACCI,
    NumerologyEngine.LUCAS,
    NumerologyEngine.PRIMES,
    NumerologyEngine.GOLDEN_RATIO,
    -> EvidenceFamily.SEQUENCE
    NumerologyEngine.DIGITAL_ROOT,
    NumerologyEngine.MODULAR,
    NumerologyEngine.THREE_SIX_NINE,
    -> EvidenceFamily.NUMBER
    NumerologyEngine.PRICE_TIME_SQUARING,
    NumerologyEngine.NUMERICAL_SYMMETRY,
    -> EvidenceFamily.SYMMETRY_TIME
    NumerologyEngine.HARMONIC,
    NumerologyEngine.FOURIER,
    NumerologyEngine.WAVELET,
    NumerologyEngine.FRACTAL,
    NumerologyEngine.PHASE_SYNC,
    -> EvidenceFamily.CYCLE
    NumerologyEngine.SYMBOLIC_REGRESSION,
    NumerologyEngine.NUMERICAL_EVOLUTION,
    -> EvidenceFamily.RESEARCH
}

/** Number of independent evidence families in [engines]. Cycle and research engines never count as price evidence. */
fun independentFamilies(engines: Set<NumerologyEngine>): Int = engines
    .map { it.evidenceFamily() }
    .filter { it != EvidenceFamily.CYCLE && it != EvidenceFamily.RESEARCH }
    .distinct()
    .size

/** Independent families represented by [engines], in enum order. */
fun evidenceFamilies(engines: Set<NumerologyEngine>): List<EvidenceFamily> = engines
    .map { it.evidenceFamily() }
    .filter { it != EvidenceFamily.CYCLE && it != EvidenceFamily.RESEARCH }
    .distinct()
    .sortedBy { it.ordinal }

enum class TrendRegime(val label: String) { TREND_UP("Up trend"), TREND_DOWN("Down trend"), RANGE("Range") }

enum class VolatilityRegime(val label: String) { LOW("Low volatility"), NORMAL("Normal volatility"), HIGH("High volatility") }

/** Rough UTC session tag. It is context only: no exchange calendar is invented. */
enum class SessionTag(val label: String) { ASIA("Asia"), LONDON("London"), NEW_YORK("New York"), OFF_HOURS("Off hours") }

/**
 * Market context known at the decision bar. Every field is computed from
 * closed bars up to the decision bar only. [htfAligned] stays null because a
 * single-timeframe run has no higher-timeframe data, and order flow or volume
 * delta is never invented: the Candle model has no side or aggressor data.
 */
data class MarketContext(
    val trend: TrendRegime = TrendRegime.RANGE,
    val volatility: VolatilityRegime = VolatilityRegime.NORMAL,
    val structure: String = "unknown",
    val liquiditySweep: String = "none",
    val session: SessionTag = SessionTag.OFF_HOURS,
    val htfAligned: Boolean? = null,
    val atrToPrice: Double = 0.0,
) {
    fun features(): Map<String, Double> = mapOf(
        "ctx.trend" to when (trend) {
            TrendRegime.TREND_UP -> 1.0
            TrendRegime.TREND_DOWN -> -1.0
            TrendRegime.RANGE -> 0.0
        },
        "ctx.volatility" to when (volatility) {
            VolatilityRegime.LOW -> 0.0
            VolatilityRegime.NORMAL -> 1.0
            VolatilityRegime.HIGH -> 2.0
        },
        "ctx.session" to session.ordinal.toDouble(),
        "ctx.sweepBull" to if (liquiditySweep == "bullish_sweep") 1.0 else 0.0,
        "ctx.sweepBear" to if (liquiditySweep == "bearish_sweep") 1.0 else 0.0,
        "ctx.atrToPrice" to atrToPrice,
    )
}

/** Causal context classification helpers. Inputs at index t use bars 0..t only. */
object MarketContextEngine {
    fun trend(emaFast: Double, emaSlow: Double, emaFastFiveBarsAgo: Double, atr: Double): TrendRegime {
        if (!emaFast.isFinite() || !emaSlow.isFinite() || !emaFastFiveBarsAgo.isFinite() || atr <= 0.0) return TrendRegime.RANGE
        val spread = (emaFast - emaSlow) / atr
        val slope = (emaFast - emaFastFiveBarsAgo) / atr
        return when {
            spread > 0.15 && slope > 0.10 -> TrendRegime.TREND_UP
            spread < -0.15 && slope < -0.10 -> TrendRegime.TREND_DOWN
            else -> TrendRegime.RANGE
        }
    }

    fun volatility(atr: Double, meanAtr: Double): VolatilityRegime {
        if (!atr.isFinite() || !meanAtr.isFinite() || atr <= 0.0 || meanAtr <= 0.0) return VolatilityRegime.NORMAL
        val ratio = atr / meanAtr
        return when {
            ratio < 0.75 -> VolatilityRegime.LOW
            ratio > 1.30 -> VolatilityRegime.HIGH
            else -> VolatilityRegime.NORMAL
        }
    }

    fun structure(close: Double, priorHigh20: Double, priorLow20: Double, priorHigh20Before: Double, priorLow20Before: Double): String {
        if (!priorHigh20.isFinite() || !priorLow20.isFinite() || !priorHigh20Before.isFinite() || !priorLow20Before.isFinite()) return "unknown"
        val higher = priorHigh20 > priorHigh20Before && priorLow20 >= priorLow20Before
        val lower = priorHigh20 <= priorHigh20Before && priorLow20 < priorLow20Before
        return when {
            higher && close >= priorHigh20 -> "breakout_up"
            lower && close <= priorLow20 -> "breakout_down"
            higher -> "higher_highs"
            lower -> "lower_lows"
            else -> "range"
        }
    }

    fun sweep(high: Double, low: Double, close: Double, priorHigh20: Double, priorLow20: Double): String = when {
        low < priorLow20 && close > priorLow20 -> "bullish_sweep"
        high > priorHigh20 && close < priorHigh20 -> "bearish_sweep"
        else -> "none"
    }

    fun session(utcHour: Int): SessionTag = when (utcHour.coerceIn(0, 23)) {
        in 0..6 -> SessionTag.ASIA
        in 7..11 -> SessionTag.LONDON
        in 12..16 -> SessionTag.NEW_YORK
        in 22..23 -> SessionTag.ASIA
        else -> SessionTag.OFF_HOURS
    }
}

/** Closed-candle confirmation hypotheses. Each one is testable on its own. */
enum class ConfirmationRule(val label: String) {
    /** Bar touches the zone and closes back on the origin side of the zone edge. */
    TOUCH_CLOSE("Touch + close"),

    /** Touch + close back + rejection wick: close in the outer half, wick at least 25% of range. */
    REJECTION("Rejection wick"),

    /** Sweep of the prior bar extreme / zone edge, then close back beyond the zone edge. */
    SWEEP_RECLAIM("Sweep + reclaim"),

    /** Touch + close back with a body of at least half the range and 0.4 ATR, clearing the zone by 0.05 ATR. */
    DISPLACEMENT("Displacement"),
}

/** Pure closed-candle confirmation rules. Uses bar t only, plus the prior closed bar extreme at t-1. */
object PriceReaction {
    fun confirmed(
        rule: ConfirmationRule,
        direction: SignalDirection,
        zoneLow: Double,
        zoneHigh: Double,
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        prevHigh: Double,
        prevLow: Double,
        atr: Double,
    ): Boolean {
        val range = high - low
        if (!range.isFinite() || range <= 0.0 || !atr.isFinite() || atr <= 0.0) return false
        val touched = low <= zoneHigh && high >= zoneLow
        if (!touched) return false
        val closedBack = if (direction == SignalDirection.BUY) close > zoneHigh else close < zoneLow
        if (!closedBack) return false
        return when (rule) {
            ConfirmationRule.TOUCH_CLOSE -> true
            ConfirmationRule.REJECTION -> if (direction == SignalDirection.BUY) {
                val lowerWick = minOf(open, close) - low
                lowerWick >= 0.25 * range && close >= low + 0.55 * range
            } else {
                val upperWick = high - maxOf(open, close)
                upperWick >= 0.25 * range && close <= high - 0.55 * range
            }
            ConfirmationRule.SWEEP_RECLAIM -> if (direction == SignalDirection.BUY) {
                low < minOf(prevLow, zoneLow) && close > zoneHigh
            } else {
                high > maxOf(prevHigh, zoneHigh) && close < zoneLow
            }
            ConfirmationRule.DISPLACEMENT -> {
                val body = abs(close - open)
                val buffer = 0.05 * atr
                body >= 0.5 * range && body >= 0.4 * atr &&
                    (if (direction == SignalDirection.BUY) close >= zoneHigh + buffer else close <= zoneLow - buffer)
            }
        }
    }
}

/** Why the governor allowed or blocked a candidate. Deterministic, never UI-only hiding. */
data class GovernorResult(val allowed: Boolean, val reason: String)

/** Counts of candidate zones and blocked reasons for one scan. */
data class GovernorStats(
    val candidates: Int = 0,
    val emitted: Int = 0,
    val blocked: Map<String, Int> = emptyMap(),
) {
    fun blockedCount(reason: String): Int = blocked[reason] ?: 0
}

/**
 * Signal governor: strict, deterministic lifecycle rules.
 *
 * - one open signal per zone and one open signal per direction family by default;
 * - configurable maximum simultaneous open signals;
 * - opposing open signal blocks a new one unless hedging is explicitly enabled;
 * - minimum bar separation and ATR-based minimum entry separation;
 * - adaptive cooldown after a resolution (longer after a loss);
 * - controlled re-entry only after price left the zone by the reset distance;
 * - excessive spread rejection when spread + commission exceeds [DeepNumerologySettings.maxSpreadAtr] ATR.
 *
 * A stateful instance is created for each scan. The same rules replay the same
 * way on historical and live closed bars, so the output is deterministic.
 */
internal class SignalGovernor(private val cfg: DeepNumerologySettings) {
    private var candidates = 0
    private var emitted = 0
    private val blocked = LinkedHashMap<String, Int>()
    private val lastSignalBarByZone = HashMap<String, Int>()
    private val cooldownUntilByZone = HashMap<String, Int>()
    private var lastSignalBar = Int.MIN_VALUE
    private var lastEntryPrice = Double.NaN
    private var lastResolvedBar = Int.MIN_VALUE
    private var lastResolvedWasLoss = false

    private fun block(reason: String): GovernorResult {
        blocked[reason] = (blocked[reason] ?: 0) + 1
        return GovernorResult(false, reason)
    }

    private fun cooldownBars(): Int {
        val base = if (cfg.cooldownBars > 0) cfg.cooldownBars else cfg.horizonBars
        val mult = if (lastResolvedWasLoss) cfg.lossCooldownMultiplier.coerceIn(1.0, 2.5) else 1.0
        return (base * mult).toInt().coerceAtLeast(1)
    }

    /** Called when a signal resolves on [barIndex]. Updates the adaptive cooldown. */
    fun onResolved(signal: NumerologySignal, barIndex: Int) {
        lastResolvedBar = barIndex
        lastResolvedWasLoss = signal.outcome == SignalOutcome.LOSS || signal.outcome == SignalOutcome.EXPIRED_LOSS
        cooldownUntilByZone[signal.zoneId] = barIndex + cooldownBars()
    }

    fun decide(
        session: ZoneSessionView,
        direction: SignalDirection,
        barIndex: Int,
        atr: Double,
        entry: Double,
        openSignals: List<NumerologySignal>,
    ): GovernorResult {
        candidates++
        val cost = cfg.spread + cfg.commission + cfg.slippage
        if (cfg.maxSpreadAtr > 0.0 && atr > 0.0 && cost > cfg.maxSpreadAtr * atr) return block("excessive_spread")
        if (openSignals.any { it.zoneId == session.id }) return block("open_in_zone")
        if (openSignals.size >= cfg.maxOpenSignals) return block("max_open")
        if (!cfg.allowHedge && openSignals.any { it.direction != direction }) return block("opposing_open")
        if (lastSignalBar != Int.MIN_VALUE && barIndex - lastSignalBar < cfg.minSignalSeparationBars) return block("separation_bars")
        val lastZoneBar = lastSignalBarByZone[session.id]
        if (lastZoneBar != null) {
            if (!session.resetReady) return block("no_zone_reset")
            if (barIndex - lastZoneBar < cfg.minSignalSeparationBars) return block("zone_repeat")
        }
        val until = cooldownUntilByZone[session.id]
        if (until != null && barIndex < until) return block("zone_cooldown")
        if (lastSignalBar != Int.MIN_VALUE && lastEntryPrice.isFinite() &&
            barIndex - lastSignalBar <= cooldownBars() &&
            abs(entry - lastEntryPrice) < cfg.minSignalSeparationAtr * atr
        ) {
            return block("separation_atr")
        }
        emitted++
        lastSignalBar = barIndex
        lastEntryPrice = entry
        lastSignalBarByZone[session.id] = barIndex
        return GovernorResult(true, "allowed")
    }

    fun stats(): GovernorStats = GovernorStats(candidates, emitted, blocked.toMap())
}

/** Read-only view of a zone session that the governor needs. */
internal interface ZoneSessionView {
    val id: String
    val resetReady: Boolean
}

/** Pure display filters shared by the chart layer and the panel. */
object NumerologyViewFilter {
    /**
     * SMART shows only active trades and (when history is on) validated signals.
     * Experimental historical signals are hidden.
     */
    fun smartSignals(signals: List<NumerologySignal>, showHistory: Boolean, limit: Int): List<NumerologySignal> =
        signals.filter { it.isOpen || (showHistory && it.validatedAtCreation) }
            .takeLast(limit.coerceAtLeast(1))

    /** PRO shows validated/open records; when history is on it also shows the newest historical records. */
    fun proSignals(signals: List<NumerologySignal>, showHistory: Boolean, limit: Int): List<NumerologySignal> =
        signals.filter { it.isOpen || showHistory }
            .takeLast(limit.coerceAtLeast(1))

    /** Signals whose entry or exit interval can touch [visibleStartMs]..[visibleEndMs]. */
    fun visible(
        signals: List<NumerologySignal>,
        visibleStartMs: Long,
        visibleEndMs: Long,
        horizonMs: Long,
    ): List<NumerologySignal> = signals.filter { s ->
        if (s.confirmationTimeMs > horizonMs) return@filter false
        val entryIn = s.confirmationTimeMs in visibleStartMs..visibleEndMs
        val exitIn = s.resolvedAtMs?.let { it in visibleStartMs..visibleEndMs } == true
        entryIn || exitIn || (s.isOpen && s.confirmationTimeMs <= visibleEndMs)
    }
}
