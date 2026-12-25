package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

/**
 * Optional symbolic research for Deep Numerology (engines 19 and 20).
 *
 * Runs only when research is enabled, on closed candles, inside the configured
 * budget, on the IO dispatcher. Features are causal transforms of past bars;
 * the target is the next-bar return. Training, validation and holdout ranges
 * are chronological; the holdout is read once after selection and never used
 * to choose a champion. The result is an experiment record — not a signal.
 */
object NumerologyResearch {
    val featureNames: List<String> = listOf("ret1", "sin20", "cos20", "dev5", "dr9", "range")

    fun run(candles: List<Candle>, settings: DeepNumerologySettings): ResearchReport {
        val cfg = settings.sanitized()
        val budget = cfg.budget
        val bars = candles
            .asSequence()
            .filter { it.close.isFinite() && it.close > 0.0 && it.high.isFinite() && it.low.isFinite() && it.high >= it.low }
            .sortedBy { it.timestamp }
            .distinctBy { it.timestamp }
            .toList()
            .takeLast(budget.maxDatasetBars)
        if (bars.size < MIN_BARS) {
            return ResearchReport(
                datasetHash = "",
                seed = budget.seed,
                note = "Need at least $MIN_BARS closed bars for research (have ${bars.size}).",
                stoppedBy = "insufficient_data",
            )
        }
        val n = bars.size
        val close = DoubleArray(n) { bars[it].close }
        val features = ArrayList<DoubleArray>(featureNames.size)
        features += DoubleArray(n) { t -> if (t >= 1 && close[t - 1] > 0.0) close[t] / close[t - 1] - 1.0 else 0.0 }
        features += DoubleArray(n) { t -> sin(2.0 * PI * t / 20.0) }
        features += DoubleArray(n) { t -> cos(2.0 * PI * t / 20.0) }
        features += DoubleArray(n) { t ->
            if (t < 4) 0.0 else (close[t] - (close[t] + close[t - 1] + close[t - 2] + close[t - 3] + close[t - 4]) / 5.0) / close[t]
        }
        features += DoubleArray(n) { t -> DigitalRoot.of(t.toLong()) / 9.0 }
        features += DoubleArray(n) { t -> if (close[t] > 0.0) (bars[t].high - bars[t].low) / close[t] else 0.0 }

        val dataset = RegressionDataset.nextReturn(
            rawFeatures = features,
            closes = close,
            warmup = WARMUP,
            trainFraction = 0.6,
            validationFraction = 0.2,
        )
        val limits = ExprLimits(featureCount = featureNames.size)
        val evolutionBudget = EvolutionBudget(
            maxPopulation = budget.maxPopulation,
            maxGenerations = budget.maxGenerations,
            maxEvaluations = budget.maxEvaluations,
            maxTimeMs = budget.maxTimeMs,
            seed = budget.seed,
        )
        val result = NumericalEvolution.run(dataset, limits, evolutionBudget)
        val champion = result.champion
        val holdout = champion?.let { NumericalEvolution.evaluateHoldout(it, dataset, limits, evolutionBudget.complexityPenalty) }
        val formula = champion?.let { SymbolicRegression.describe(it.expr, featureNames) }.orEmpty()
        val note = when {
            champion == null ->
                "No formula beat the baseline on validation (${result.evaluations} evaluations, stopped by ${result.stoppedBy}). Research only — never used for live signals."
            result.championChanged ->
                "Champion on validation: $formula · holdout R² ${fmt(holdout?.rSquared)} (read once, not used for selection). Research only — never used for live signals."
            else ->
                "Champion kept: $formula · holdout R² ${fmt(holdout?.rSquared)}. Research only — never used for live signals."
        }
        return ResearchReport(
            datasetHash = result.datasetHash,
            seed = budget.seed,
            gene = champion?.expr,
            formula = formula,
            trainScore = champion?.trainScore ?: Double.NaN,
            validationScore = champion?.validationScore ?: Double.NaN,
            holdoutScore = holdout?.rSquared,
            holdoutEvaluated = holdout != null,
            baselineScore = 0.0,
            promoted = result.championChanged && champion != null,
            evaluations = result.evaluations,
            generations = result.generations,
            stoppedBy = result.stoppedBy,
            records = result.records,
            note = note,
        )
    }

    private fun fmt(v: Double?): String = if (v == null || !v.isFinite()) "n/a" else "%.3f".format(v)

    const val WARMUP = 26
    const val MIN_BARS = 120

    /** Natural log helper kept for callers that want normalised returns (unused in features). */
    internal fun logReturn(prev: Double, next: Double): Double =
        if (prev > 0.0 && next > 0.0) ln(next / prev) else 0.0
}
