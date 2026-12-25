package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import kotlin.math.max
import kotlin.random.Random

/**
 * Scientific validation helpers: chronological walk-forward, matched random
 * controls, multiple-hypothesis correction and zone ablation. These functions
 * read records and completed candles only; none of them feeds live inference.
 */
object NumerologyValidation {
    data class WalkForwardReport(
        val inSample: PerformanceStats,
        val outOfSample: PerformanceStats,
        val splitTimeMs: Long,
        val robust: Boolean,
        val note: String,
    )

    /**
     * Splits resolved signals by confirmation time (60/40 by default) and
     * compares in-sample with out-of-sample performance. Robust only when the
     * out-of-sample slice has enough binary outcomes, non-negative net
     * expectancy and a profit factor of at least 1.
     */
    fun walkForward(signals: List<NumerologySignal>, trainFraction: Double = 0.6, minSamples: Int = 30): WalkForwardReport? {
        val closed = signals.filter { it.outcome != SignalOutcome.UNRESOLVED }.sortedBy { it.confirmationTimeMs }
        if (closed.size < 4) return null
        val fraction = trainFraction.takeIf { it.isFinite() }?.coerceIn(0.2, 0.8) ?: 0.6
        val splitIndex = (closed.size * fraction).toInt().coerceIn(1, closed.size - 1)
        val splitTime = closed[splitIndex].confirmationTimeMs
        val inSample = NumerologyStats.performance(closed.filter { it.confirmationTimeMs < splitTime }, minSamples)
        val out = NumerologyStats.performance(closed.filter { it.confirmationTimeMs >= splitTime }, minSamples)
        val profitFactorOk = out.profitFactor?.let { it >= 1.0 } ?: (out.losses == 0 && out.wins > 0)
        val robust = out.resolved >= minSamples.coerceAtMost(max(5, closed.size / 4)) &&
            (out.expectancyR ?: Double.NEGATIVE_INFINITY) >= 0.0 &&
            profitFactorOk
        val note = if (out.resolved < max(5, closed.size / 4)) {
            "Out-of-sample slice has only ${out.resolved} binary outcomes; treat the result as provisional."
        } else if (robust) {
            "Out-of-sample slice holds up: ${out.resolved} binary outcomes, expectancy ${"%.2f".format(out.expectancyR ?: 0.0)}R."
        } else {
            "Out-of-sample slice does not confirm the in-sample result; keep the engines experimental."
        }
        return WalkForwardReport(inSample, out, splitTime, robust, note)
    }

    data class RandomControlReport(
        val forecasts: Int,
        val actualInteractions: Int,
        val actualRate: Double?,
        val randomInteractionsMean: Double,
        val randomRateMean: Double,
        val randomRateMax: Double,
        val trials: Int,
        val seed: Long,
        val pValue: Double,
        val matchedZoneHalfWidthAtr: Double,
        val matchedHorizonBars: Int,
        val note: String,
    )

    /**
     * Matched random-level control: every resolved forecast zone is compared
     * with [trials] random zones of the same width over the same interaction
     * window. A random zone is centred on a uniformly drawn price from the 100
     * bars before the forecast. The p-value is the share of trials whose
     * interaction count is at least the actual count.
     */
    fun randomControl(
        candles: List<Candle>,
        forecasts: List<NumerologyForecast>,
        barMs: Long,
        atr: Double,
        seed: Long = 20_260_101L,
        trials: Int = 50,
    ): RandomControlReport? {
        if (candles.isEmpty() || barMs <= 0L || atr <= 0.0) return null
        val resolved = forecasts.filter { it.resolved && it.interacted != null }
        if (resolved.isEmpty()) return null
        val t = trials.coerceIn(5, 200)
        val rng = Random(seed)
        val actual = resolved.count { it.interacted == true }
        val indexByTime = HashMap<Long, Int>()
        candles.forEachIndexed { i, c -> indexByTime[c.timestamp] = i }
        val halfWidths = resolved.map { (it.zoneHigh - it.zoneLow) / 2.0 }.filter { it.isFinite() && it > 0.0 }
        val meanHalfWidthAtr = if (halfWidths.isNotEmpty() && atr > 0.0) halfWidths.average() / atr else 0.0
        val horizons = resolved.map { max(1, ((it.latestInteractionMs - it.createdAtMs) / barMs).toInt()) }.filter { it > 0 }
        val meanHorizon = if (horizons.isNotEmpty()) horizons.average().toInt() else 0
        val randomCounts = IntArray(t)
        for (trial in 0 until t) {
            var hits = 0
            for (f in resolved) {
                val at = indexByTime[f.createdAtMs] ?: candles.indexOfLast { it.timestamp < f.createdAtMs }.let { if (it < 0) 0 else it }
                val lookbackFrom = max(0, at - 100)
                var lo = Double.POSITIVE_INFINITY
                var hi = Double.NEGATIVE_INFINITY
                for (i in lookbackFrom..at.coerceAtMost(candles.lastIndex)) {
                    lo = kotlin.math.min(lo, candles[i].low)
                    hi = max(hi, candles[i].high)
                }
                if (!lo.isFinite() || !hi.isFinite() || hi <= lo) continue
                val half = (f.zoneHigh - f.zoneLow) / 2.0
                val center = lo + rng.nextDouble() * (hi - lo)
                val rLow = center - half
                val rHigh = center + half
                val endTime = f.latestInteractionMs
                var touched = false
                var i = at
                while (i < candles.size && candles[i].timestamp < endTime) {
                    if (candles[i].high >= rLow && candles[i].low <= rHigh) {
                        touched = true
                        break
                    }
                    i++
                }
                if (touched) hits++
            }
            randomCounts[trial] = hits
        }
        val randomMean = randomCounts.average()
        val randomMax = randomCounts.maxOrNull()?.toDouble() ?: 0.0
        val atLeast = randomCounts.count { it >= actual }
        val pValue = (1.0 + atLeast) / (t + 1.0)
        return RandomControlReport(
            forecasts = resolved.size,
            actualInteractions = actual,
            actualRate = actual.toDouble() / resolved.size,
            randomInteractionsMean = randomMean,
            randomRateMean = randomMean / resolved.size,
            randomRateMax = randomMax / resolved.size,
            trials = t,
            seed = seed,
            pValue = pValue,
            matchedZoneHalfWidthAtr = meanHalfWidthAtr,
            matchedHorizonBars = meanHorizon,
            note = "${resolved.size} forecasts vs $t random-zone trials (seed $seed). p = ${"%.3f".format(pValue)}; " +
                "a small p means the zones beat random placement of the same width and window.",
        )
    }

    /** Benjamini-Hochberg adjusted q-values for a list of p-values. */
    fun benjaminiHochberg(pValues: List<Double>): List<Double> {
        val m = pValues.size
        if (m == 0) return emptyList()
        val order = pValues.indices.sortedBy { pValues[it] }
        val q = DoubleArray(m)
        var running = 1.0
        for (rankIndex in order.indices.reversed()) {
            val i = order[rankIndex]
            val rank = rankIndex + 1
            val raw = pValues[i].coerceIn(0.0, 1.0) * m / rank
            running = kotlin.math.min(running, raw)
            q[i] = running.coerceIn(0.0, 1.0)
        }
        return q.toList()
    }

    /** Bonferroni threshold for [tests] hypotheses at family-wise error [alpha]. */
    fun bonferroniAlpha(tests: Int, alpha: Double = 0.05): Double = if (tests <= 0) alpha else alpha / tests

    /**
     * Ablation of one zone: how much the resonance score drops without [engine].
     * The remaining components are unchanged; convergence moves only when the
     * removed engine was the last member of its independent evidence family, so
     * a correlated formula shows zero incremental contribution.
     */
    fun ablate(zone: ResonanceZone, engine: NumerologyEngine): AblationResult? {
        if (engine !in zone.engines) return null
        val remaining = zone.engines - engine
        val conv = ResonanceScoring.convergenceFamilies(independentFamilies(remaining))
        val without = ResonanceScoring.score(conv, zone.reliability, zone.phaseAlignment, zone.stability)
        return AblationResult(engine, without, (zone.score - without).coerceAtLeast(0.0))
    }

    /** Ablation list for every engine in the zone, largest contribution first. */
    fun ablation(zone: ResonanceZone): List<AblationResult> =
        zone.engines.mapNotNull { ablate(zone, it) }.sortedByDescending { it.delta }

    /** Simple baseline: share of bars that closed in the same direction as the previous bar. */
    fun persistenceBaseline(returns: DoubleArray): Double = FractalMath.recurrenceRate(returns)

    /** Unconditional up-share over a return sample, a cheap directional baseline. */
    fun unconditionalUpRate(returns: DoubleArray): Double? {
        val valid = returns.filter { it.isFinite() && it != 0.0 }
        if (valid.isEmpty()) return null
        return valid.count { it > 0.0 }.toDouble() / valid.size
    }
}
