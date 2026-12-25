package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs

/** Budget caps for optional research. Inference never waits on research. */
data class ResearchBudget(
    val maxPopulation: Int = 20,
    val maxGenerations: Int = 6,
    val maxEvaluations: Int = 240,
    val maxTimeMs: Long = 800L,
    val maxDatasetBars: Int = 360,
    val maxRunsPerSession: Int = 3,
    val seed: Long = 20_260_101L,
)

/**
 * Settings for the standalone Deep Numerology study. Every value is clamped in
 * [sanitized]; defaults are safe for real-time inference (no research, modest
 * horizon, conservative same-bar outcome rule).
 */
data class DeepNumerologySettings(
    val enabled: Boolean = true,
    val displayMode: NumerologyDisplayMode = NumerologyDisplayMode.SMART,
    val showSignals: Boolean = true,
    val showHistory: Boolean = true,
    val showZones: Boolean = true,
    /** Prediction horizon in chart bars (also the forecast expiry). */
    val horizonBars: Int = 24,
    /** Target distance in units of risk for conventional outcomes. */
    val targetR: Double = 1.5,
    /** Stop distance beyond the zone edge, in ATR units. */
    val stopBufferAtr: Double = 0.25,
    /** Half-width of a zone around a level, in ATR units. */
    val zoneToleranceAtr: Double = 0.22,
    /** Minimum resonance score (0..100) before a zone may produce a signal. */
    val minResonanceScore: Double = 52.0,
    /** Bars on each side used to confirm a swing pivot. */
    val swingLookback: Int = 5,
    /** Maximum number of confirmed swings kept as active anchors. */
    val maxAnchors: Int = 6,
    /** Optional symbolic-regression and evolution research. Off by default. */
    val researchEnabled: Boolean = false,
    /** Resolved closed trades required before an engine can be called validated. */
    val minSamplesForValidation: Int = 30,
    /** Lower bound of the 95% Wilson interval of win rate required on top of the payoff break-even rate. */
    val minWinRateLowerBound: Double = 0.0,
    /** Minimum net expectancy in R required for validation. */
    val minExpectancyR: Double = 0.0,
    /** Enabled inference engines. Research engines are gated separately by [researchEnabled]. */
    val enabledEngines: Set<NumerologyEngine> = NumerologyEngine.defaultEnabled,
    /** Recompute heavy cycle context every N bars during the historical scan. */
    val contextStride: Int = 16,
    /** Instrument tick size for integer-grid engines; 0 = automatic (ATR(14) / 144). */
    val tickSize: Double = 0.0,
    /** Round-trip spread in price units, for net results. */
    val spread: Double = 0.0,
    /** Round-trip commission in price units, for net results. */
    val commission: Double = 0.0,
    /** Assumed round-trip slippage in price units, for net results. */
    val slippage: Double = 0.0,
    /** Closed-candle rule required before a touched zone may produce a signal. */
    val confirmationRule: ConfirmationRule = ConfirmationRule.REJECTION,
    /** Cooldown after a signal resolves, in bars. 0 = use [horizonBars]. */
    val cooldownBars: Int = 0,
    /** Cooldown multiplier applied after a losing outcome. */
    val lossCooldownMultiplier: Double = 1.5,
    /** Minimum bars between any two emitted signals. */
    val minSignalSeparationBars: Int = 2,
    /** Minimum entry distance from the previous signal, in ATR, inside the cooldown window. */
    val minSignalSeparationAtr: Double = 0.35,
    /** Price must leave the zone by this many ATR after a signal before a re-entry is allowed. */
    val resetDistanceAtr: Double = 0.5,
    /** Maximum number of simultaneously open signals. */
    val maxOpenSignals: Int = 2,
    /** Allow a BUY and a SELL to be open at the same time. Off by default. */
    val allowHedge: Boolean = false,
    /** Maximum age of a zone, in bars, before it expires. */
    val maxZoneAgeBars: Int = 96,
    /** Bars after the last touch before a zone expires. */
    val zoneExpiryBars: Int = 48,
    /** Close beyond the far zone edge by this many ATR invalidates the zone. */
    val invalidateBufferAtr: Double = 0.35,
    /** Independent evidence families required in a zone before it may signal. */
    val minFamiliesPerZone: Int = 2,
    /** Reject a signal when spread + commission + slippage exceeds this many ATR. 0 disables the check. */
    val maxSpreadAtr: Double = 0.15,
    /** Refuse to validate an engine without trading costs recorded on its records. */
    val requireCosts: Boolean = true,
    val budget: ResearchBudget = ResearchBudget(),
    val formulaVersion: String = NumerologySpec.FORMULA_VERSION,
) {
    fun sanitized(): DeepNumerologySettings {
        val b = budget
        return copy(
            horizonBars = horizonBars.coerceIn(4, 500),
            targetR = targetR.takeIf { it.isFinite() }?.coerceIn(0.25, 10.0) ?: 1.5,
            stopBufferAtr = stopBufferAtr.takeIf { it.isFinite() }?.coerceIn(0.0, 3.0) ?: 0.25,
            zoneToleranceAtr = zoneToleranceAtr.takeIf { it.isFinite() }?.coerceIn(0.02, 2.0) ?: 0.22,
            minResonanceScore = minResonanceScore.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 52.0,
            swingLookback = swingLookback.coerceIn(2, 30),
            maxAnchors = maxAnchors.coerceIn(2, 12),
            minSamplesForValidation = minSamplesForValidation.coerceIn(5, 1_000),
            minWinRateLowerBound = minWinRateLowerBound.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.5,
            minExpectancyR = minExpectancyR.takeIf { it.isFinite() }?.coerceIn(-5.0, 5.0) ?: 0.0,
            enabledEngines = enabledEngines.filter { it in NumerologyEngine.inferenceEngines }.toSet().ifEmpty { NumerologyEngine.defaultEnabled },
            contextStride = contextStride.coerceIn(1, 64),
            tickSize = tickSize.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(1e6) ?: 0.0,
            spread = spread.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(1e6) ?: 0.0,
            commission = commission.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(1e6) ?: 0.0,
            budget = b.copy(
                maxPopulation = b.maxPopulation.coerceIn(4, 64),
                maxGenerations = b.maxGenerations.coerceIn(1, 32),
                maxEvaluations = b.maxEvaluations.coerceIn(16, 2_000),
                maxTimeMs = b.maxTimeMs.coerceIn(50L, 10_000L),
                maxDatasetBars = b.maxDatasetBars.coerceIn(120, 1_200),
                maxRunsPerSession = b.maxRunsPerSession.coerceIn(0, 20),
            ),
            slippage = slippage.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(1e6) ?: 0.0,
            confirmationRule = confirmationRule,
            cooldownBars = cooldownBars.coerceIn(0, 500),
            lossCooldownMultiplier = lossCooldownMultiplier.takeIf { it.isFinite() }?.coerceIn(1.0, 2.5) ?: 1.5,
            minSignalSeparationBars = minSignalSeparationBars.coerceIn(0, 100),
            minSignalSeparationAtr = minSignalSeparationAtr.takeIf { it.isFinite() }?.coerceIn(0.0, 5.0) ?: 0.35,
            resetDistanceAtr = resetDistanceAtr.takeIf { it.isFinite() }?.coerceIn(0.0, 5.0) ?: 0.5,
            maxOpenSignals = maxOpenSignals.coerceIn(1, 20),
            allowHedge = allowHedge,
            maxZoneAgeBars = maxZoneAgeBars.coerceIn(2, 1_000),
            zoneExpiryBars = zoneExpiryBars.coerceIn(2, 1_000),
            invalidateBufferAtr = invalidateBufferAtr.takeIf { it.isFinite() }?.coerceIn(0.0, 5.0) ?: 0.35,
            minFamiliesPerZone = minFamiliesPerZone.coerceIn(1, 4),
            maxSpreadAtr = maxSpreadAtr.takeIf { it.isFinite() }?.coerceIn(0.0, 5.0) ?: 0.15,
            requireCosts = requireCosts,
        )
    }

    /** Stable hash of every parameter that changes inference output. */
    fun parameterHash(): String {
        val s = sanitized()
        val engines = s.enabledEngines.map { it.id }.sorted().joinToString(",")
        val text = listOf(
            s.formulaVersion, s.horizonBars, s.targetR, s.stopBufferAtr, s.zoneToleranceAtr,
            s.minResonanceScore, s.swingLookback, s.maxAnchors, s.minSamplesForValidation,
            s.minWinRateLowerBound, s.minExpectancyR, s.contextStride, s.tickSize, s.spread, s.commission,
            s.slippage, s.confirmationRule.name, s.cooldownBars, s.lossCooldownMultiplier,
            s.minSignalSeparationBars, s.minSignalSeparationAtr, s.resetDistanceAtr, s.maxOpenSignals, s.allowHedge,
            s.maxZoneAgeBars, s.zoneExpiryBars, s.invalidateBufferAtr, s.minFamiliesPerZone, s.maxSpreadAtr,
            s.requireCosts, engines,
        ).joinToString("|")
        return fnvHex(text)
    }

    companion object {
        fun fnvHex(text: String): String {
            var h = -0x340d631b7bdddcdbL
            for (ch in text) {
                h = h xor ch.code.toLong()
                h *= 0x100000001b3L
            }
            return java.lang.Long.toHexString(h)
        }
    }
}

/** Validation gate computed from immutable resolved records only. */
data class EvidenceGate(
    val engine: NumerologyEngine,
    val resolved: Int,
    val wins: Int,
    val losses: Int,
    val winRate: Double?,
    val wilsonLow: Double?,
    val wilsonHigh: Double?,
    val expectancyR: Double?,
    val profitFactor: Double?,
    val requiredSamples: Int,
    val validated: Boolean,
    val reason: String,
    /** Payoff and cost break-even win rate implied by the records. */
    val breakEvenWinRate: Double? = null,
    /** Win-rate lower bound the Wilson interval must beat: max(break-even, configured floor). */
    val requiredWinRate: Double? = null,
    /** Autocorrelation-adjusted effective sample size used by the block bootstrap. */
    val effectiveSample: Double = 0.0,
    /** Lower bound of the 95% block-bootstrap interval of mean net R. */
    val netCiLow: Double? = null,
    /** True when every resolved record carries a non-zero spread or commission. */
    val costsCovered: Boolean = false,
) {
    val readiness: EngineReadiness get() = if (validated) EngineReadiness.VALIDATED else EngineReadiness.EXPERIMENTAL
}

/** Statistics snapshot for a set of signals. All values are recomputed from records. */
data class PerformanceStats(
    val total: Int = 0,
    val wins: Int = 0,
    val losses: Int = 0,
    val expiredProfit: Int = 0,
    val expiredLoss: Int = 0,
    val expiredFlat: Int = 0,
    val voids: Int = 0,
    val unresolved: Int = 0,
    val winRatePercent: Double? = null,
    val wilsonLowPercent: Double? = null,
    val wilsonHighPercent: Double? = null,
    val profitFactor: Double? = null,
    val expectancyR: Double? = null,
    val expectancyCiLowR: Double? = null,
    val expectancyCiHighR: Double? = null,
    val totalNetR: Double = 0.0,
    /** Sum of gross R before costs, so gross and net are reconciled separately. */
    val totalGrossR: Double = 0.0,
    /** Payoff and cost break-even win rate; null when there are no closed outcomes. */
    val breakEvenWinRatePercent: Double? = null,
    /** Lag-1 autocorrelation-adjusted effective sample size of the net R series. */
    val effectiveSample: Double = 0.0,
    /** True when every closed record carries a non-zero spread or commission. */
    val costsCovered: Boolean = false,
    val maxDrawdownR: Double = 0.0,
    val longestLosingRun: Int = 0,
    val averageWinR: Double? = null,
    val averageLossR: Double? = null,
    val firstTimeMs: Long? = null,
    val lastTimeMs: Long? = null,
    val sampleSufficient: Boolean = false,
    /** Denominator disclosure line for the panel. */
    val denominatorNote: String = "",
) {
    val resolved: Int get() = wins + losses
    val closedAll: Int get() = wins + losses + expiredProfit + expiredLoss + expiredFlat + voids
}

/** Forecast accuracy snapshot, also recomputed from records. */
data class ForecastStats(
    val total: Int = 0,
    val resolved: Int = 0,
    val interacted: Int = 0,
    val missed: Int = 0,
    val missedExpired: Int = 0,
    val interactionRatePercent: Double? = null,
    val directionalTotal: Int = 0,
    val directionalCorrect: Int = 0,
    val directionalAccuracyPercent: Double? = null,
    val brierScore: Double? = null,
    val calibrationError: Double? = null,
    val calibrationBins: List<CalibrationBin> = emptyList(),
    val averageTimingErrorBars: Double? = null,
    val averageProjectionErrorAtr: Double? = null,
    val falsePositiveRatePercent: Double? = null,
)

data class CalibrationBin(
    val lowPredicted: Double,
    val highPredicted: Double,
    val count: Int,
    val meanPredicted: Double?,
    val observedRate: Double?,
)

data class CalibrationReport(
    val brierScore: Double?,
    val expectedCalibrationError: Double?,
    val bins: List<CalibrationBin>,
    val sample: Int,
)
