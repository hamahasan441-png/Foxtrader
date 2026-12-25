package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Resonance scoring. The score is a composite of convergence, shrunk
 * historical reliability, cycle/phase agreement and cluster stability. It is
 * bounded to 0..100 and is NOT a win probability. Probabilities live only in
 * [PerformanceStats], [ForecastStats] and calibrated [NumerologyForecast] fields.
 *
 * Convergence must be fed the number of independent evidence families, not
 * the raw engine count: correlated formulas share a family and count once.
 */
object ResonanceScoring {
    const val W_CONVERGENCE = 0.45
    const val W_RELIABILITY = 0.25
    const val W_PHASE = 0.15
    const val W_STABILITY = 0.15
    const val CONVERGENCE_SCALE = 2.5
    const val PSEUDOCOUNT = 2.5

    /** 1 distinct family gives 0.33, 2 gives 0.55, 3 gives 0.70, 4 gives 0.80. */
    fun convergence(distinctEngines: Int): Double = 1.0 - exp(-distinctEngines.coerceAtLeast(0) / CONVERGENCE_SCALE)

    /** Convergence from independent evidence families (never more than four price families). */
    fun convergenceFamilies(families: Int): Double = convergence(families.coerceIn(0, 4))

    /** Beta-shrunk historical hit share; 0 resolved gives 0.5. */
    fun reliability(wins: Int, resolved: Int): Double =
        (wins.coerceAtLeast(0) + PSEUDOCOUNT) / (resolved.coerceAtLeast(0) + 2.0 * PSEUDOCOUNT)

    /** 1 when the cluster is a single line, 0 when its half-width reaches the tolerance. */
    fun clusterStability(halfSpreadAtr: Double, toleranceAtr: Double): Double {
        if (!halfSpreadAtr.isFinite() || !toleranceAtr.isFinite() || toleranceAtr <= 0.0) return 0.0
        return (1.0 - halfSpreadAtr / (toleranceAtr * 2.0)).coerceIn(0.0, 1.0)
    }

    /** 0..1 freshness of a zone after [ageBars] bars without a touch. */
    fun freshness(ageBars: Int, halfLifeBars: Int = 32): Double {
        if (ageBars <= 0) return 1.0
        if (halfLifeBars <= 0) return 1.0
        return exp(-ageBars.toDouble() / (halfLifeBars * 2.0)).coerceIn(0.0, 1.0)
    }

    /** 0..1 cycle alignment: full when locked, partial otherwise. */
    fun phaseAlignment(aligned: Boolean, cycleLock: Double, scaleLock: Double): Double {
        if (aligned) return 1.0
        val partial = (cycleLock.coerceIn(0.0, 1.0) * 0.5 + scaleLock.coerceIn(0.0, 1.0) * 0.5) * 0.6
        return partial.coerceIn(0.0, 1.0)
    }

    fun score(convergence: Double, reliability: Double, phaseAlignment: Double, stability: Double): Double =
        100.0 * (
            W_CONVERGENCE * convergence.coerceIn(0.0, 1.0) +
                W_RELIABILITY * reliability.coerceIn(0.0, 1.0) +
                W_PHASE * phaseAlignment.coerceIn(0.0, 1.0) +
                W_STABILITY * stability.coerceIn(0.0, 1.0)
            )
}

object NumerologyStats {
    /** Wilson score interval for a binomial proportion; null when there are no trials. */
    fun wilson(wins: Int, trials: Int, z: Double = 1.959963984540054): Pair<Double, Double>? {
        if (trials <= 0) return null
        val n = trials.toDouble()
        val p = wins.coerceIn(0, trials) / n
        val z2 = z * z
        val denom = 1.0 + z2 / n
        val center = (p + z2 / (2.0 * n)) / denom
        val half = z * sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n)) / denom
        return (center - half).coerceIn(0.0, 1.0) to (center + half).coerceIn(0.0, 1.0)
    }

    /** Mean and 95% normal-approximation confidence interval of a sample. */
    fun meanCi(values: List<Double>): Triple<Double, Double, Double>? {
        if (values.isEmpty()) return null
        val mean = values.sum() / values.size
        if (values.size < 2) return Triple(mean, mean, mean)
        val sd = sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
        val half = 1.959963984540054 * sd / sqrt(values.size.toDouble())
        return Triple(mean, mean - half, mean + half)
    }

    /**
     * Payoff and cost break-even win rate: average net loss / (average net win + average net loss).
     * It replaces a fixed 50% requirement: a 1.5R strategy with no losses needs no minimum win
     * rate, while a 1R strategy with costs needs more than half. Null when there are no outcomes.
     */
    fun payoffBreakEven(netRs: List<Double>): Double? {
        if (netRs.isEmpty()) return null
        val wins = netRs.filter { it > 0.0 }
        val losses = netRs.filter { it < 0.0 }
        if (losses.isEmpty()) return 0.0
        val avgWin = if (wins.isEmpty()) 0.0 else wins.average()
        val avgLoss = -losses.average()
        val total = avgWin + avgLoss
        return if (total > 0.0) avgLoss / total else null
    }

    /** Lag-1 autocorrelation-adjusted effective sample size, bounded to [1, n]. */
    fun effectiveSampleSize(values: List<Double>): Double {
        val n = values.size
        if (n < 3) return n.toDouble()
        val mean = values.average()
        val denom = values.sumOf { (it - mean) * (it - mean) }
        if (denom <= 1e-15) return n.toDouble()
        var cov = 0.0
        for (i in 0 until n - 1) cov += (values[i] - mean) * (values[i + 1] - mean)
        val rho = (cov / denom).coerceIn(-0.5, 0.95)
        val eff = n * (1.0 - rho) / (1.0 + rho)
        return eff.coerceIn(1.0, n.toDouble())
    }

    /**
     * Moving-block bootstrap confidence interval of the mean. Blocks keep serial
     * dependence inside the resample, so a run of correlated wins cannot pass as
     * independent evidence. Deterministic for a fixed [seed].
     */
    fun blockBootstrapCi(
        values: List<Double>,
        trials: Int = 200,
        seed: Long = 20_260_101L,
        confidence: Double = 0.95,
    ): Triple<Double, Double, Double>? {
        val n = values.size
        if (n == 0) return null
        val mean = values.average()
        if (n < 4) return Triple(mean, mean, mean)
        val blockSize = max(2, sqrt(n.toDouble()).toInt()).coerceAtMost(n)
        val blocks = n - blockSize + 1
        val rng = Random(seed)
        val means = DoubleArray(trials.coerceIn(20, 1_000))
        for (trial in means.indices) {
            var sum = 0.0
            var count = 0
            while (count < n) {
                val start = rng.nextInt(blocks)
                val take = min(blockSize, n - count)
                for (k in 0 until take) sum += values[start + k]
                count += take
            }
            means[trial] = sum / count
        }
        means.sort()
        val alpha = ((1.0 - confidence) / 2.0).coerceIn(0.0, 0.5)
        val loIndex = (alpha * (means.size - 1)).toInt().coerceIn(0, means.size - 1)
        val hiIndex = ((1.0 - alpha) * (means.size - 1)).toInt().coerceIn(0, means.size - 1)
        return Triple(mean, means[loIndex], means[hiIndex])
    }

    /**
     * Recomputes every performance metric from immutable signal records.
     * Win rate uses binary TP wins over (TP wins + SL losses) only. Expired,
     * flat, void and unresolved outcomes are counted and displayed separately
     * and never counted as wins. Gross and net R are tracked separately.
     */
    fun performance(signals: List<NumerologySignal>, minSamples: Int = 30, filter: SignalFilter = SignalFilter()): PerformanceStats {
        val rows = signals.filter { filter.matches(it) }.sortedWith(compareBy({ it.resolvedAtMs ?: Long.MAX_VALUE }, { it.confirmationTimeMs }))
        if (rows.isEmpty()) {
            return PerformanceStats(
                sampleSufficient = false,
                denominatorNote = "Win rate = TP wins / (TP wins + SL losses). Expired, void and unresolved outcomes are listed separately.",
            )
        }
        var wins = 0
        var losses = 0
        var expProfit = 0
        var expLoss = 0
        var expFlat = 0
        var voids = 0
        var unresolved = 0
        val netRs = ArrayList<Double>()
        val grossRs = ArrayList<Double>()
        val winRs = ArrayList<Double>()
        val lossRs = ArrayList<Double>()
        val closedRows = ArrayList<NumerologySignal>()
        var cum = 0.0
        var peak = 0.0
        var maxDd = 0.0
        var losingRun = 0
        var longestRun = 0
        for (s in rows) {
            when (s.outcome) {
                SignalOutcome.UNRESOLVED -> {
                    unresolved++
                    continue
                }
                SignalOutcome.VOID -> {
                    voids++
                    continue
                }
                SignalOutcome.WIN -> wins++
                SignalOutcome.LOSS -> losses++
                SignalOutcome.EXPIRED_PROFIT -> expProfit++
                SignalOutcome.EXPIRED_LOSS -> expLoss++
                SignalOutcome.EXPIRED_FLAT -> expFlat++
            }
            val r = s.rNet ?: s.rGross ?: continue
            netRs += r
            grossRs += s.rGross ?: r
            closedRows += s
            if (r > 0.0) winRs += r
            if (r < 0.0) lossRs += r
            cum += r
            peak = max(peak, cum)
            maxDd = max(maxDd, peak - cum)
            if (r < 0.0) {
                losingRun++
                longestRun = max(longestRun, losingRun)
            } else if (r > 0.0) {
                losingRun = 0
            }
        }
        val binary = wins + losses
        val wilson = wilson(wins, binary)
        val winRate = if (binary > 0) wins * 100.0 / binary else null
        val grossProfit = winRs.sum()
        val grossLoss = -lossRs.sum()
        val profitFactor = if (grossLoss > 0.0) grossProfit / grossLoss else null
        val mean = meanCi(netRs)
        val closed = rows.count { it.outcome != SignalOutcome.UNRESOLVED }
        val breakEven = payoffBreakEven(netRs)
        val costsCovered = closedRows.isNotEmpty() && closedRows.all { it.spread + it.commission + it.slippage > 0.0 }
        return PerformanceStats(
            total = rows.size,
            wins = wins,
            losses = losses,
            expiredProfit = expProfit,
            expiredLoss = expLoss,
            expiredFlat = expFlat,
            voids = voids,
            unresolved = unresolved,
            winRatePercent = winRate,
            wilsonLowPercent = wilson?.first?.times(100.0),
            wilsonHighPercent = wilson?.second?.times(100.0),
            profitFactor = profitFactor,
            expectancyR = mean?.first,
            expectancyCiLowR = mean?.second,
            expectancyCiHighR = mean?.third,
            totalNetR = netRs.sum(),
            maxDrawdownR = maxDd,
            longestLosingRun = longestRun,
            averageWinR = winRs.takeIf { it.isNotEmpty() }?.average(),
            averageLossR = lossRs.takeIf { it.isNotEmpty() }?.average(),
            firstTimeMs = rows.filter { it.outcome != SignalOutcome.UNRESOLVED }.minOfOrNull { it.confirmationTimeMs },
            lastTimeMs = rows.maxOfOrNull { it.confirmationTimeMs },
            sampleSufficient = binary >= minSamples,
            denominatorNote = "Win rate = $wins TP wins / ($wins TP wins + $losses SL losses)" +
                (if (binary > 0) "" else " (no binary outcome yet)") +
                ". Expired $expProfit/$expLoss/$expFlat, void $voids, unresolved $unresolved excluded from win rate; " +
                "expectancy uses $closed closed records at net R.",
            totalGrossR = grossRs.sum(),
            breakEvenWinRatePercent = breakEven?.times(100.0),
            effectiveSample = effectiveSampleSize(netRs),
            costsCovered = costsCovered,
        )
    }

    /** Forecast accuracy, calibration and error metrics from immutable forecast records. */
    fun forecasts(
        forecasts: List<NumerologyForecast>,
        signals: List<NumerologySignal> = emptyList(),
        barMs: Long = 0L,
        atr: Double = 0.0,
        minSamples: Int = 30,
    ): ForecastStats {
        if (forecasts.isEmpty()) return ForecastStats()
        val resolved = forecasts.filter { it.resolved }
        val interacted = resolved.filter { it.interacted == true }
        val missed = resolved.filter { it.interacted == false }
        val directional = resolved.filter { it.directionBias != null && it.reactionDirection != null }
        val correct = directional.count { it.directionBias == it.reactionDirection }
        val pairs = resolved.filter { it.probabilityIsCalibrated && it.interacted != null }
            .map { (it.interactionProbability ?: 0.0) to (it.interacted == true) }
        val calibration = calibration(pairs)
        val timingErrors: List<Double> = if (barMs > 0L) {
            interacted.mapNotNull {
                val t = it.interactionTimeMs ?: return@mapNotNull null
                val center = (it.earliestInteractionMs + it.latestInteractionMs) / 2.0
                abs(t.toDouble() - center) / barMs
            }
        } else emptyList()
        val projectionErrors: List<Double> = if (atr > 0.0) {
            signals.filter { it.outcome != SignalOutcome.UNRESOLVED }.map { abs(it.entry - it.zoneCenter) / atr }
        } else emptyList()
        val nonProfitable = signals.count { it.outcome == SignalOutcome.LOSS || it.outcome == SignalOutcome.EXPIRED_LOSS }
        val closedSignals = signals.count { it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
        return ForecastStats(
            total = forecasts.size,
            resolved = resolved.size,
            interacted = interacted.size,
            missed = missed.size,
            missedExpired = missed.count { it.resolutionNote.contains("expired", ignoreCase = true) },
            interactionRatePercent = if (resolved.isNotEmpty()) interacted.size * 100.0 / resolved.size else null,
            directionalTotal = directional.size,
            directionalCorrect = correct,
            directionalAccuracyPercent = if (directional.isNotEmpty()) correct * 100.0 / directional.size else null,
            brierScore = calibration.brierScore,
            calibrationError = calibration.expectedCalibrationError,
            calibrationBins = calibration.bins,
            averageTimingErrorBars = timingErrors.takeIf { it.isNotEmpty() }?.average(),
            averageProjectionErrorAtr = projectionErrors.takeIf { it.isNotEmpty() }?.average(),
            falsePositiveRatePercent = if (closedSignals > 0) nonProfitable * 100.0 / closedSignals else null,
        )
    }

    /** Binary calibration: mean squared error (Brier) and equal-width reliability bins. */
    fun calibration(pairs: List<Pair<Double, Boolean>>, bins: Int = 5): CalibrationReport {
        val valid = pairs.filter { it.first.isFinite() && it.first in 0.0..1.0 }
        if (valid.isEmpty()) return CalibrationReport(null, null, emptyList(), 0)
        val brier = valid.sumOf { (p, y) ->
            val o = if (y) 1.0 else 0.0
            (p - o) * (p - o)
        } / valid.size
        val out = ArrayList<CalibrationBin>(bins)
        var weighted = 0.0
        var population = 0
        for (b in 0 until bins) {
            val lo = b.toDouble() / bins
            val hi = (b + 1).toDouble() / bins
            val inBin = valid.filter { (p, _) -> p >= lo && (p < hi || (b == bins - 1 && p <= 1.0)) }
            if (inBin.isNotEmpty()) {
                val meanP = inBin.sumOf { it.first } / inBin.size
                val obs = inBin.count { it.second }.toDouble() / inBin.size
                weighted += inBin.size * abs(meanP - obs)
                population += inBin.size
                out += CalibrationBin(lo, hi, inBin.size, meanP, obs)
            } else {
                out += CalibrationBin(lo, hi, 0, null, null)
            }
        }
        return CalibrationReport(
            brierScore = brier,
            expectedCalibrationError = if (population > 0) weighted / population else null,
            bins = out,
            sample = valid.size,
        )
    }

    /** Inputs of the evidence gate, shared by the online counters and archive-based gates. */
    internal data class GateInput(
        val engine: NumerologyEngine,
        val enabled: Boolean,
        val resolvedCount: Int,
        val wins: Int,
        val losses: Int,
        val netRs: List<Double>,
        val profitFactor: Double?,
        val costsCovered: Boolean,
        val cfg: DeepNumerologySettings,
    )

    internal fun evaluateGate(input: GateInput): EvidenceGate {
        val cfg = input.cfg
        val e = input.engine
        val binary = input.wins + input.losses
        val w = wilson(input.wins, binary)
        val meanNet = input.netRs.takeIf { it.isNotEmpty() }?.average()
        val breakEven = payoffBreakEven(input.netRs)
        val required = max(breakEven ?: 0.0, cfg.minWinRateLowerBound)
        val enough = input.resolvedCount >= cfg.minSamplesForValidation && binary >= cfg.minSamplesForValidation
        val costsOk = !cfg.requireCosts || input.costsCovered
        val wilsonOk = w != null && w.first >= required - 1e-12
        val expectancyOk = meanNet != null && meanNet >= cfg.minExpectancyR
        val effective = effectiveSampleSize(input.netRs)
        val ci = if (input.netRs.size >= 2) blockBootstrapCi(input.netRs, trials = 120, seed = 20_260_101L) else null
        val ciOk = ci != null && ci.second > 0.0
        val validated = input.enabled && enough && costsOk && wilsonOk && expectancyOk && ciOk
        val reason = when {
            !input.enabled -> "Disabled in settings"
            input.resolvedCount == 0 -> "Experimental: no resolved record yet (needs ${cfg.minSamplesForValidation})"
            !enough -> "Experimental: ${input.resolvedCount} resolved, needs ${cfg.minSamplesForValidation}"
            !costsOk -> "Experimental: no trading costs recorded (spread and commission are 0)"
            !wilsonOk -> "Experimental: win-rate lower bound ${
                "%.0f".format((w?.first ?: 0.0) * 100)
            }% below required ${"%.0f".format(required * 100)}% (break-even ${"%.0f".format((breakEven ?: 0.0) * 100)}%)"
            !expectancyOk -> "Experimental: net expectancy below threshold"
            !ciOk -> "Experimental: net R block-bootstrap interval includes zero (n_eff ${"%.0f".format(effective)})"
            else -> "Validated on ${input.resolvedCount} resolved records"
        }
        return EvidenceGate(
            engine = e,
            resolved = input.resolvedCount,
            wins = input.wins,
            losses = input.losses,
            winRate = if (binary > 0) input.wins.toDouble() / binary else null,
            wilsonLow = w?.first,
            wilsonHigh = w?.second,
            expectancyR = meanNet,
            profitFactor = input.profitFactor,
            requiredSamples = cfg.minSamplesForValidation,
            validated = validated,
            reason = reason,
            breakEvenWinRate = breakEven,
            requiredWinRate = required,
            effectiveSample = effective,
            netCiLow = ci?.second,
            costsCovered = input.costsCovered,
        )
    }

    /**
     * Validation gate for one engine, computed only from immutable resolved
     * records of signals that carried that engine. The win-rate requirement is
     * the payoff/cost break-even rate, the net R confidence interval comes from
     * a moving-block bootstrap, and zero-cost records cannot validate an engine.
     */
    fun evidenceGate(engine: NumerologyEngine, signals: List<NumerologySignal>, settings: DeepNumerologySettings): EvidenceGate {
        val cfg = settings.sanitized()
        val rows = signals
            .filter { engine in it.engines && it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
            .sortedWith(compareBy({ it.resolvedAtMs ?: Long.MAX_VALUE }, { it.confirmationTimeMs }))
        val wins = rows.count { it.outcome == SignalOutcome.WIN }
        val losses = rows.count { it.outcome == SignalOutcome.LOSS }
        val net = rows.mapNotNull { it.rNet ?: it.rGross }
        val grossProfit = net.filter { it > 0.0 }.sum()
        val grossLoss = -net.filter { it < 0.0 }.sum()
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else null
        val costsCovered = rows.isNotEmpty() && rows.all { it.spread + it.commission + it.slippage > 0.0 }
        return evaluateGate(
            GateInput(
                engine = engine,
                enabled = engine in cfg.enabledEngines,
                resolvedCount = rows.size,
                wins = wins,
                losses = losses,
                netRs = net,
                profitFactor = pf,
                costsCovered = costsCovered,
                cfg = cfg,
            ),
        )
    }

    /** Gate for every inference engine, in enum order. */
    fun gates(signals: List<NumerologySignal>, settings: DeepNumerologySettings): Map<NumerologyEngine, EvidenceGate> =
        NumerologyEngine.inferenceEngines.associateWith { evidenceGate(it, signals, settings) }

    /** Normalised distance in ATR units, bounded; null when ATR is not usable. */
    fun distanceAtr(a: Double, b: Double, atr: Double): Double? =
        if (atr.isFinite() && atr > 0.0 && a.isFinite() && b.isFinite()) abs(a - b) / atr else null

    /** Jensen-Shannon-like divergence guard: keeps small differences from crossing thresholds. */
    internal fun clamp01(v: Double): Double = when {
        !v.isFinite() -> 0.0
        else -> min(1.0, max(0.0, v))
    }
}
