package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.max
import kotlin.random.Random

/**
 * Engine 20 - bounded numerical evolution.
 *
 * A population of formula trees is evolved with deterministic seeds inside a
 * strict budget (population, generations, evaluations, nodes, wall time). Every
 * candidate is logged with its lineage and a reason, including rejected and
 * invalid formulas. A challenger replaces the champion only when it beats the
 * champion on the chronological validation range and clears a minimum margin
 * over the trivial baseline. The final holdout range is never read here.
 * Nothing in this object is wired to live signal generation.
 */
data class EvolutionBudget(
    val maxPopulation: Int = 24,
    val maxGenerations: Int = 8,
    val maxEvaluations: Int = 400,
    val maxTimeMs: Long = 1_500,
    val elite: Int = 3,
    val tournament: Int = 3,
    val complexityPenalty: Double = 0.01,
    val minValidationImprovement: Double = 0.01,
    val promotionMargin: Double = 0.02,
    val seed: Long = 20_260_101L,
)

/** One evaluated candidate in the champion/challenger process. */
data class EvolutionCandidate(
    val id: String,
    val generation: Int,
    val expr: NumExpr,
    val canonical: String,
    val nodes: Int,
    val trainScore: Double,
    val validationScore: Double,
    val directionHit: Double,
    val coverage: Double,
    val valid: Boolean,
    val origin: String,
    val parents: List<String>,
)

/** One accepted or rejected hypothesis, kept forever in the experiment registry. */
data class ExperimentRecord(
    val id: String,
    val formula: String,
    val generation: Int,
    val seed: Long,
    val datasetHash: String,
    val trainScore: Double,
    val validationScore: Double,
    val baselineScore: Double,
    val accepted: Boolean,
    val reason: String,
    val evaluatedAtMs: Long,
)

data class EvolutionResult(
    val champion: EvolutionCandidate?,
    val championChanged: Boolean,
    val previousChampionId: String?,
    val candidates: List<EvolutionCandidate>,
    val records: List<ExperimentRecord>,
    val evaluations: Int,
    val generations: Int,
    val stoppedBy: String,
    val budget: EvolutionBudget,
    val datasetHash: String,
)

object NumericalEvolution {
    const val REJECT_INVALID = "invalid_or_low_coverage"
    const val REJECT_BASELINE = "does_not_beat_baseline"
    const val REJECT_CHAMPION = "below_champion"
    const val ACCEPT_PROMOTED = "promoted_challenger"
    const val ACCEPT_CHAMPION = "kept_champion"

    /**
     * Runs one bounded evolution. Training range: [validFrom, validationFrom - purge).
     * Validation range: [validationFrom, holdoutFrom). Holdout [holdoutFrom, size)
     * is never evaluated. Returns the champion and every record, good or bad.
     */
    fun run(
        dataset: RegressionDataset,
        limits: ExprLimits,
        budget: EvolutionBudget = EvolutionBudget(),
        previousChampion: EvolutionCandidate? = null,
        nowMs: () -> Long = { 0L },
    ): EvolutionResult {
        val startNs = System.nanoTime()
        val rng = Random(budget.seed)
        val trainFrom = dataset.validFrom
        val trainTo = max(trainFrom + 1, dataset.validationFrom - dataset.purgeBars.coerceAtLeast(1))
        val valFrom = dataset.validationFrom
        val valTo = dataset.holdoutFrom
        val hash = dataset.hash()
        var evaluations = 0
        var generations = 0
        var stoppedBy = "max_generations"
        val population = ArrayList<EvolutionCandidate>(budget.maxPopulation)
        val seen = HashMap<String, EvolutionCandidate>()
        val records = ArrayList<ExperimentRecord>()
        val all = ArrayList<EvolutionCandidate>()
        var champion = previousChampion?.takeIf { it.valid }
        val startChampionId = champion?.id
        var championChanged = false

        fun elapsedMs(): Long = (System.nanoTime() - startNs) / 1_000_000L

        fun budgetLeft(): Boolean = evaluations < budget.maxEvaluations && elapsedMs() < budget.maxTimeMs

        fun evaluateCandidate(expr: NumExpr, generation: Int, origin: String, parents: List<String>): EvolutionCandidate? {
            val clean = SymbolicRegression.sanitize(SymbolicRegression.simplify(expr), limits) ?: return null
            val canon = SymbolicRegression.canonical(clean)
            seen[canon]?.let { return it }
            if (!budgetLeft()) return null
            evaluations++
            val train = SymbolicRegression.score(clean, dataset, trainFrom, trainTo, limits, budget.complexityPenalty)
            val validation = SymbolicRegression.score(clean, dataset, valFrom, valTo, limits, budget.complexityPenalty)
            val valid = train.usable && validation.usable
            val cand = EvolutionCandidate(
                id = "g${generation}_${canon.hashCode().toUInt().toString(16)}_$evaluations",
                generation = generation,
                expr = clean,
                canonical = canon,
                nodes = clean.nodeCount(),
                trainScore = if (train.usable) train.penalized else Double.NEGATIVE_INFINITY,
                validationScore = if (validation.usable) validation.penalized else Double.NEGATIVE_INFINITY,
                directionHit = if (validation.usable) validation.directionHit else 0.0,
                coverage = validation.coverage,
                valid = valid,
                origin = origin,
                parents = parents,
            )
            seen[canon] = cand
            all += cand
            return cand
        }

        // Baseline: predicting the training mean gives R^2 = 0 on any range.
        val baselineScore = 0.0
        if (champion != null) records += record(champion, hash, budget.seed, baselineScore, accepted = true, reason = ACCEPT_CHAMPION, evaluatedAtMs = nowMs())

        // Seed the first population with random trees plus simple hand-written seeds.
        var generation = 0
        while (population.size < budget.maxPopulation && budgetLeft()) {
            val expr = if (population.isEmpty()) seedExpression(0) else SymbolicRegression.randomTree(rng, limits, maxDepth = 3)
            val cand = evaluateCandidate(expr, generation, if (all.isEmpty()) "seed" else "random", emptyList()) ?: break
            addUnique(population, cand, budget.maxPopulation)
        }
        generations = 1

        while (budgetLeft() && generation < budget.maxGenerations) {
            generation++
            generations = generation + 1
            val ranked = population.filter { it.valid }.sortedByDescending { it.validationScore }
            val parents = if (ranked.isEmpty()) population else ranked
            // Elitism: copy the best candidates into the next population.
            val next = ArrayList<EvolutionCandidate>()
            ranked.take(budget.elite).forEach { next += it }
            val children = ArrayList<EvolutionCandidate>()
            while (next.size + children.size < budget.maxPopulation && budgetLeft()) {
                val a = tournament(parents, rng, budget.tournament)
                val b = tournament(parents, rng, budget.tournament)
                val useCrossover = a !== b && rng.nextDouble() < 0.35
                val childExpr = if (useCrossover) {
                    SymbolicRegression.combine(a.expr, b.expr, rng, limits)
                } else {
                    SymbolicRegression.mutate(a.expr, rng, limits)
                }
                val cand = evaluateCandidate(
                    childExpr,
                    generation,
                    if (useCrossover) "crossover" else "mutation",
                    if (useCrossover) listOf(a.id, b.id) else listOf(a.id),
                )
                if (cand == null) {
                    if (!budgetLeft()) break
                    continue
                }
                val canon = cand.canonical
                if (next.any { it.canonical == canon } || children.any { it.canonical == canon }) continue
                children += cand
            }
            population.clear()
            population += (next + children).distinctBy { it.canonical }.take(budget.maxPopulation)
            if (children.isEmpty()) {
                stoppedBy = "stagnation"
                break
            }
        }
        if (evaluations >= budget.maxEvaluations) stoppedBy = "max_evaluations"
        else if (elapsedMs() >= budget.maxTimeMs) stoppedBy = "time_budget"

        // Champion/challenger: only valid candidates on the validation range compete.
        val best = all.filter { it.valid }.maxByOrNull { it.validationScore }
        val current = champion
        if (best != null) {
            val beatsBaseline = best.validationScore > baselineScore + budget.minValidationImprovement
            if (current == null) {
                if (beatsBaseline) {
                    champion = best
                    championChanged = true
                }
            } else if (best.id != current.id && best.validationScore > current.validationScore + budget.promotionMargin && beatsBaseline) {
                champion = best
                championChanged = true
            }
        }
        // Record every evaluated formula with its accept/reject reason.
        for (cand in all) {
            val reason: String
            val accepted: Boolean
            when {
                !cand.valid -> { reason = REJECT_INVALID; accepted = false }
                cand.id == champion?.id -> { reason = if (championChanged && cand.id != startChampionId) ACCEPT_PROMOTED else ACCEPT_CHAMPION; accepted = true }
                !cand.validationScore.isFinite() || cand.validationScore <= baselineScore + budget.minValidationImprovement -> {
                    reason = REJECT_BASELINE; accepted = false
                }
                else -> { reason = REJECT_CHAMPION; accepted = false }
            }
            records += record(cand, hash, budget.seed, baselineScore, accepted, reason, nowMs())
        }
        return EvolutionResult(
            champion = champion,
            championChanged = championChanged,
            previousChampionId = startChampionId,
            candidates = all.toList(),
            records = records,
            evaluations = evaluations,
            generations = generations,
            stoppedBy = stoppedBy,
            budget = budget,
            datasetHash = hash,
        )
    }

    private fun record(c: EvolutionCandidate, hash: String, seed: Long, baseline: Double, accepted: Boolean, reason: String, evaluatedAtMs: Long) =
        ExperimentRecord(
            id = c.id,
            formula = c.canonical,
            generation = c.generation,
            seed = seed,
            datasetHash = hash,
            trainScore = c.trainScore,
            validationScore = c.validationScore,
            baselineScore = baseline,
            accepted = accepted,
            reason = reason,
            evaluatedAtMs = evaluatedAtMs,
        )

    private fun addUnique(population: MutableList<EvolutionCandidate>, cand: EvolutionCandidate, max: Int) {
        if (population.size >= max) return
        if (population.none { it.canonical == cand.canonical }) population += cand
    }

    private fun tournament(pool: List<EvolutionCandidate>, rng: Random, size: Int): EvolutionCandidate {
        var best = pool[rng.nextInt(pool.size)]
        repeat(size.coerceAtLeast(1)) {
            val c = pool[rng.nextInt(pool.size)]
            if (c.validationScore > best.validationScore) best = c
        }
        return best
    }

    /** Hand-written seed formulas: persistence, a sine cycle and a mean-reversion guess. */
    private fun seedExpression(index: Int): NumExpr = when (index) {
        0 -> NumExpr.Lag(1, NumExpr.Variable(0))
        1 -> NumExpr.Binary(BinaryOp.SUB, NumExpr.Variable(0), NumExpr.Rolling(RollingStat.MEAN, 5, NumExpr.Variable(0)))
        2 -> NumExpr.Unary(UnaryOp.SIN, NumExpr.Binary(BinaryOp.MUL, NumExpr.Const(6.283185), NumExpr.Variable(1)))
        else -> NumExpr.Const(0.0)
    }

    /**
     * Evaluates a champion once on the untouched holdout range. Only the release
     * validation phase calls this, never the evolution loop.
     */
    fun evaluateHoldout(champion: EvolutionCandidate, dataset: RegressionDataset, limits: ExprLimits, complexityPenalty: Double): SymbolicRegression.Score =
        SymbolicRegression.score(champion.expr, dataset, dataset.holdoutFrom, dataset.size, limits, complexityPenalty)
}
