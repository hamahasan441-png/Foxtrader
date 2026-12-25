package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.max

/**
 * Controlled research loop for Deep Numerology.
 *
 * - purged, embargoed walk-forward folds;
 * - moving-block bootstrap and Monte Carlo robustness;
 * - a price-action-only baseline to test whether numerology adds value;
 * - a persistent Negative Knowledge Registry of rejected hypotheses;
 * - a deterministic champion/challenger comparison.
 *
 * None of these functions feeds live inference. They read closed records only.
 */
object NumerologyResearchLoop {

    data class FoldResult(
        val index: Int,
        val trainSignals: Int,
        val purgedSignals: Int,
        val testStartMs: Long,
        val testEndMs: Long,
        val outOfSample: PerformanceStats,
    )

    data class PurgedWalkForwardReport(
        val folds: List<FoldResult>,
        val outOfSample: PerformanceStats,
        val robust: Boolean,
        val note: String,
    )

    /**
     * Chronological purged walk-forward with an embargo.
     *
     * Signals are split into [folds] contiguous test blocks by confirmation
     * time. For each block, training uses only signals confirmed before
     * `testStartMs - embargoMs` whose outcome window (expiry) ended before
     * `testStartMs`; overlapping labels are purged, never trained on. The test
     * block is scored as out-of-sample. Out-of-sample rows from every fold are
     * pooled for the final report.
     */
    fun purgedWalkForward(
        signals: List<NumerologySignal>,
        barMs: Long,
        folds: Int = 5,
        embargoBars: Int = 2,
        minSamples: Int = 30,
    ): PurgedWalkForwardReport? {
        val closed = signals
            .filter { it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
            .sortedBy { it.confirmationTimeMs }
        if (closed.size < folds.coerceAtLeast(2) * 2 || barMs <= 0L) return null
        val k = folds.coerceIn(2, 10)
        val embargoMs = max(0, embargoBars) * barMs
        val out: List<FoldResult> = (0 until k).map { f ->
            val startIdx = (closed.size * f) / k
            val endIdx = (closed.size * (f + 1)) / k
            val test = closed.subList(startIdx, endIdx)
            if (test.isEmpty()) {
                FoldResult(f, 0, 0, 0L, 0L, PerformanceStats())
            } else {
                val testStart = test.first().confirmationTimeMs
                val testEnd = test.last().confirmationTimeMs
                val trainCandidates = closed.subList(0, startIdx).filter { it.confirmationTimeMs < testStart - embargoMs }
                val train = trainCandidates.filter { it.expiryTimeMs < testStart }
                val purged = trainCandidates.size - train.size
                FoldResult(f, train.size, purged, testStart, testEnd, NumerologyStats.performance(test, minSamples))
            }
        }
        val oosRows = ArrayList<NumerologySignal>()
        for (f in 0 until k) {
            val startIdx = (closed.size * f) / k
            val endIdx = (closed.size * (f + 1)) / k
            oosRows += closed.subList(startIdx, endIdx)
        }
        val oos = NumerologyStats.performance(oosRows, minSamples)
        val robust = oos.resolved >= minSamples &&
            (oos.expectancyR ?: Double.NEGATIVE_INFINITY) > 0.0 &&
            (oos.profitFactor ?: Double.NEGATIVE_INFINITY) >= 1.0 &&
            (oos.effectiveSample >= minSamples * 0.5)
        val note = when {
            oos.resolved < minSamples -> "Purged walk-forward has ${oos.resolved} binary out-of-sample outcomes; needs $minSamples."
            robust -> "Purged walk-forward holds on ${oos.resolved} out-of-sample outcomes (n_eff ${"%.1f".format(oos.effectiveSample)})."
            else -> "Purged walk-forward does not confirm an edge (expectancy ${"%.3f".format(oos.expectancyR ?: 0.0)}R, n_eff ${"%.1f".format(oos.effectiveSample)})."
        }
        return PurgedWalkForwardReport(out, oos, robust, note)
    }

    /** Monte Carlo resampling of closed signals: total R and worst drawdown percentiles. */
    data class MonteCarloReport(
        val trials: Int,
        val seed: Long,
        val totalRLow: Double,
        val totalRMedian: Double,
        val totalRHigh: Double,
        val maxDrawdownMedian: Double,
        val maxDrawdownHigh: Double,
        val probabilityOfLoss: Double,
    )

    fun monteCarlo(signals: List<NumerologySignal>, trials: Int = 400, seed: Long = 20_260_101L): MonteCarloReport? {
        val rs = signals
            .filter { it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
            .sortedBy { it.resolvedAtMs ?: Long.MAX_VALUE }
            .mapNotNull { it.rNet ?: it.rGross }
        if (rs.size < 5) return null
        val t = trials.coerceIn(50, 2_000)
        val n = rs.size
        val blockSize = max(2, kotlin.math.sqrt(n.toDouble()).toInt()).coerceAtMost(n)
        val blocks = n - blockSize + 1
        val rng = kotlin.random.Random(seed)
        val totals = DoubleArray(t)
        val dds = DoubleArray(t)
        var losses = 0
        for (tr in 0 until t) {
            var cum = 0.0
            var peak = 0.0
            var dd = 0.0
            var taken = 0
            while (taken < n) {
                val start = rng.nextInt(blocks)
                val take = minOf(blockSize, n - taken)
                for (k in 0 until take) {
                    cum += rs[start + k]
                    if (cum > peak) peak = cum
                    if (peak - cum > dd) dd = peak - cum
                }
                taken += take
            }
            totals[tr] = cum
            dds[tr] = dd
            if (cum < 0.0) losses++
        }
        totals.sort()
        dds.sort()
        fun q(a: DoubleArray, p: Double): Double = a[((a.size - 1) * p).toInt().coerceIn(0, a.size - 1)]
        return MonteCarloReport(
            trials = t,
            seed = seed,
            totalRLow = q(totals, 0.05),
            totalRMedian = q(totals, 0.5),
            totalRHigh = q(totals, 0.95),
            maxDrawdownMedian = q(dds, 0.5),
            maxDrawdownHigh = q(dds, 0.95),
            probabilityOfLoss = losses.toDouble() / t,
        )
    }

    /** Price-action-only comparator: enter in the same direction and exit at the signal horizon close. */
    data class PriceActionBaselineReport(
        val signals: Int,
        val numerologyExpectancyR: Double?,
        val baselineExpectancyR: Double?,
        val incrementalR: Double?,
        val note: String,
    )

    /**
     * Compares the numerology signals with a price-action-only baseline that
     * uses the same direction, entry, horizon and costs but exits at the
     * horizon close (no stop, no target, no numerical zone). Positive
     * [incrementalR] means the signal bracket added value over simply holding
     * the direction to the horizon.
     */
    fun priceActionBaseline(
        candles: List<Candle>,
        signals: List<NumerologySignal>,
        barMs: Long,
    ): PriceActionBaselineReport? {
        if (candles.isEmpty() || signals.isEmpty() || barMs <= 0L) return null
        val bars = candles.sortedBy { it.timestamp }
        val indexByTime = HashMap<Long, Int>(bars.size * 2)
        bars.forEachIndexed { i, c -> indexByTime[c.timestamp] = i }
        val rows = ArrayList<Pair<Double, Double>>()
        for (s in signals) {
            if (s.outcome == SignalOutcome.UNRESOLVED || s.outcome == SignalOutcome.VOID) continue
            val net = s.rNet ?: s.rGross ?: continue
            if (!s.risk.isFinite() || s.risk <= 0.0) continue
            val entryIdx = indexByTime[s.barOpenTimeMs] ?: continue
            val exitIdx = (entryIdx + s.horizonBars).coerceAtMost(bars.lastIndex)
            if (exitIdx <= entryIdx) continue
            val exitPrice = bars[exitIdx].close
            val gross = s.direction.sign * (exitPrice - s.entry) / s.risk
            val baselineNet = gross - s.costPerUnit / s.risk
            rows += net to baselineNet
        }
        if (rows.isEmpty()) return null
        val num = rows.map { it.first }
        val base = rows.map { it.second }
        val numMean = num.average()
        val baseMean = base.average()
        val incremental = numMean - baseMean
        val note = "Numerology net ${"%.3f".format(numMean)}R vs price-action hold ${"%.3f".format(baseMean)}R over ${rows.size} signals " +
            "(incremental ${"%+.3f".format(incremental)}R). A positive number means the stop/target bracket beat holding to the horizon; " +
            "it is not proof of predictive edge."
        return PriceActionBaselineReport(rows.size, numMean, baseMean, incremental, note)
    }

    /** Champion/challenger promotion rule: a challenger must beat the champion on validation and on holdout. */
    fun shouldPromote(champion: ResearchReport?, challenger: ResearchReport): Boolean {
        if (!challenger.promoted) return false
        if (challenger.evaluations <= 0 || challenger.formula.isBlank()) return false
        if (champion == null || champion.formula.isBlank()) return true
        val champVal = champion.validationScore.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val chalVal = challenger.validationScore.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val champHold = champion.holdoutScore ?: Double.NEGATIVE_INFINITY
        val chalHold = challenger.holdoutScore ?: Double.NEGATIVE_INFINITY
        return chalVal > champVal && chalHold > champHold
    }

    // ---- Negative Knowledge Registry ----

    data class NegativeFinding(
        val id: String,
        val engine: String,
        val hypothesis: String,
        val datasetHash: String,
        val reason: String,
        val formulaVersion: String = NumerologySpec.FORMULA_VERSION,
    )

    data class NegativeKnowledgeRegistry(val findings: List<NegativeFinding> = emptyList()) {
        fun add(finding: NegativeFinding): NegativeKnowledgeRegistry =
            if (findings.any { it.id == finding.id }) this
            else NegativeKnowledgeRegistry((findings + finding).sortedBy { it.id })
    }

    private const val NK_HEADER = "NK1"

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
    private fun dec(v: String): String = URLDecoder.decode(v, "UTF-8")

    fun encodeNegativeKnowledge(registry: NegativeKnowledgeRegistry): String = buildString {
        appendLine(NK_HEADER)
        registry.findings.forEach { f ->
            appendLine(listOf("N", enc(f.id), enc(f.engine), enc(f.hypothesis), enc(f.datasetHash), enc(f.reason), enc(f.formulaVersion)).joinToString("|"))
        }
    }

    fun decodeNegativeKnowledge(text: String?): NegativeKnowledgeRegistry {
        if (text.isNullOrBlank()) return NegativeKnowledgeRegistry()
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.firstOrNull()?.trim() != NK_HEADER) return NegativeKnowledgeRegistry()
        val out = ArrayList<NegativeFinding>()
        for (line in lines.drop(1)) {
            if (!line.startsWith("N|")) continue
            runCatching {
                val p = line.split("|")
                if (p.size < 7) return@runCatching
                out += NegativeFinding(dec(p[1]), dec(p[2]), dec(p[3]), dec(p[4]), dec(p[5]), dec(p[6]))
            }
        }
        return NegativeKnowledgeRegistry(out.distinctBy { it.id }.sortedBy { it.id })
    }

    /** Adds every rejected experiment record of a research report to the registry. */
    fun registerRejected(report: ResearchReport, previous: NegativeKnowledgeRegistry): NegativeKnowledgeRegistry {
        var reg = previous
        for (e in report.records.filter { !it.accepted }) {
            reg = reg.add(
                NegativeFinding(
                    id = "${e.datasetHash.take(16)}|${e.formula}",
                    engine = "G19/G20",
                    hypothesis = e.formula,
                    datasetHash = e.datasetHash,
                    reason = e.reason,
                ),
            )
        }
        return reg
    }

    /** Number of independent numerical hypotheses tested in a research report (Benjamini-Hochberg denominator). */
    fun hypothesisCount(report: ResearchReport?): Int = report?.records?.size ?: 0

    /** Absolute price distance between two levels in ATR units, bounded; helper for representation tests. */
    fun distanceAtr(a: Double, b: Double, atr: Double): Double? =
        if (atr.isFinite() && atr > 0.0 && a.isFinite() && b.isFinite()) abs(a - b) / atr else null

    // ---- Price-representation sensitivity ----

    data class RepresentationReport(
        val baseSignals: Int,
        val rescaledSignals: Int,
        val matchedTimestamps: Int,
        val matchedFraction: Double?,
        val note: String,
    )

    /**
     * Re-runs the same scan after the quote representation is rescaled (default x100,
     * like a 2-decimal quote versus a 4-decimal quote). Tick-grid engines (digital
     * root, modular arithmetic, 3-6-9, primes) depend on the tick index and are
     * expected to change; this diagnostic measures how much of the result survives.
     * A low matched fraction means the apparent relationships are representation
     * artefacts and must not be treated as stable evidence.
     */
    fun representationSensitivity(
        symbol: String,
        timeframeLabel: String,
        provider: String,
        candles: List<Candle>,
        barMs: Long,
        settings: DeepNumerologySettings,
        scale: Double = 100.0,
    ): RepresentationReport? {
        if (candles.isEmpty() || barMs <= 0L || !scale.isFinite() || scale <= 0.0) return null
        val cfg = settings.sanitized()
        val base = DeepNumerologyEngine.analyse(symbol, timeframeLabel, provider, candles, barMs, cfg)
        val scaledCandles = candles.map {
            it.copy(open = it.open * scale, high = it.high * scale, low = it.low * scale, close = it.close * scale)
        }
        val scaledCfg = if (cfg.tickSize > 0.0) cfg.copy(tickSize = cfg.tickSize * scale) else cfg
        val rescaled = DeepNumerologyEngine.analyse(symbol, timeframeLabel, provider, scaledCandles, barMs, scaledCfg)
        val baseKeys = base.signals.map { it.confirmationTimeMs to it.direction }.toSet()
        val scaledKeys = rescaled.signals.map { it.confirmationTimeMs to it.direction }.toSet()
        val matched = baseKeys.intersect(scaledKeys).size
        val fraction = if (baseKeys.isEmpty() && scaledKeys.isEmpty()) null else
            matched.toDouble() / max(1, baseKeys.size + scaledKeys.size - matched)
        val note = "Representation x$scale: base ${baseKeys.size} signals, rescaled ${scaledKeys.size}, " +
            "matched $matched" + (fraction?.let { " (Jaccard ${"%.2f".format(it)})" } ?: "") +
            ". Low overlap means tick-grid relationships do not survive a quote change."
        return RepresentationReport(base.signals.size, rescaled.signals.size, matched, fraction, note)
    }
}
