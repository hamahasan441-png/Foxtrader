package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrCalibrationHealth
import com.foxtrader.app.domain.usecase.snromega.model.SnrContactFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrFactor
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcome
import com.foxtrader.app.domain.usecase.snromega.model.SnrProbability
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Deterministic evidence baseline.
 *
 * Each factor pushes toward the zone holding (positive) or failing (negative).
 * The two totals are reported separately and do not add up to 100 on purpose:
 * they are scores, and must never be read as probabilities. They describe what
 * is happening at the zone; validation found no evidence that they forecast it.
 */
internal object SnrEvidence {
    const val MODEL_VERSION = "snr-evidence-1"

    class Score(val factors: List<SnrFactor>) {
        val reversal: Int
        val breakout: Int

        /** 0..100, with 50 meaning the evidence is balanced. */
        val net: Int

        init {
            val total = factors.sumOf { it.weight }
            var hold = 0.0
            var fail = 0.0
            for (factor in factors) {
                if (factor.push > 0.0) hold += factor.push * factor.weight else fail -= factor.push * factor.weight
            }
            reversal = (100.0 * SnrMath.ratio(hold, total)).roundToInt().coerceIn(0, 100)
            breakout = (100.0 * SnrMath.ratio(fail, total)).roundToInt().coerceIn(0, 100)
            net = (50.0 + 50.0 * SnrMath.ratio(hold - fail, total)).roundToInt().coerceIn(0, 100)
        }
    }

    fun score(approach: SnrApproachFeatures, contact: SnrContactFeatures?): Score {
        val factors = ArrayList<SnrFactor>(20)
        // An unmeasurable factor is left out, not counted as neutral evidence.
        fun add(name: String, weight: Double, push: Double) {
            if (push.isFinite()) factors += SnrFactor(name, SnrMath.unit(push), weight)
        }
        add("Origin timeframe", 1.0, (approach.timeframeRank - 1.0) / 2.0)
        add("Origin displacement", 0.8, (approach.originDisplacementAtr - 2.0) / 2.0)
        add("Repeated tests", 0.8, -(approach.encounterCount - 1.0) / 3.0)
        add("Reaction decay", 1.0, -approach.reactionDecay / 0.6)
        add("Approach speed", 1.0, -approach.velocity / 0.30)
        add("Approach efficiency", 0.6, -(approach.efficiency - 0.45) / 0.35)
        add("Body expansion", 0.6, -(approach.bodyExpansion - 1.0) / 0.8)
        add("Loitering at the zone", 0.8, -(approach.timeNearZone - 0.25) / 0.40)
        add("Chart trend", 0.8, approach.trendAlignment)
        add("Higher-timeframe trend", 1.2, approach.higherTrendAlignment)
        if (contact != null) {
            add("Rejection wick", 1.2, (contact.rejectionStrength - 0.35) / 0.35)
            add("Close location", 1.2, (contact.closeLocation - 0.5) / 0.4)
            add("Closes beyond", 1.5, if (contact.closesBeyond > 0.0) -1.0 else 0.0)
            add("Sweep and reclaim", 1.0, if (contact.reclaimed > 0.0) 1.0 else 0.0)
            add("Time inside", 0.8, -(contact.closesInside - 1.0) / 4.0)
        }
        return Score(factors)
    }
}

/**
 * Outcome probabilities, anchored to chance and corrected by measurement.
 *
 * The anchor is the probability that a driftless random walk reaches the hold
 * barrier before the fail barrier, which depends only on where price stands
 * between them. That is a measured choice: on five years of XAUUSD M5 followed
 * by eighteen unseen months, models using every feature the engine computes did
 * not beat it (see SNR_OMEGA_VALIDATION.md). What the book adds is the average
 * amount by which this series' own finished encounters departed from chance.
 *
 * An outcome enters the book only when it resolves, so an estimate can never
 * use an encounter that was still open when the estimate was made. Nothing is
 * quoted until enough encounters have resolved.
 */
internal class SnrCalibrationBook(private val minSamples: Int) {

    private class Cell {
        var breakouts = 0
        var reversals = 0
        var unresolved = 0
        var chanceSum = 0.0
        var reached = 0
        var missed = 0
        val resolved: Int get() = breakouts + reversals + unresolved
    }

    private val cells = Array(SnrStage.entries.size) { Array(BINS) { Cell() } }
    private val pooled = Array(SnrStage.entries.size) { Cell() }

    private var scored = 0
    private var brier = 0.0
    private var baseline = 0.0
    private val reliabilityCount = IntArray(RELIABILITY_BINS)
    private val reliabilityForecast = DoubleArray(RELIABILITY_BINS)
    private val reliabilityHits = IntArray(RELIABILITY_BINS)

    /** Null until [minSamples] encounters seen from this stage, at similar odds, have resolved. */
    fun estimate(stage: SnrStage, chance: Double): SnrProbability? {
        val cell = cells[stage.ordinal][bin(chance)]
        val pool = pooled[stage.ordinal]
        val samples = cell.resolved
        if (!chance.isFinite() || samples < minSamples) return null

        val poolUnresolved = SnrMath.ratio(pool.unresolved.toDouble(), pool.resolved.toDouble())
        val unresolved = (cell.unresolved + PRIOR_STRENGTH * poolUnresolved) / (samples + PRIOR_STRENGTH)
        val decided = 1.0 - unresolved
        val lift = (cell.reversals - decided * cell.chanceSum) / (samples + PRIOR_STRENGTH)
        val floor = MIN_SHARE * decided
        val reversal = SnrMath.clamp(chance * decided + lift, floor, decided - floor)
        val reach = if (stage.isPreArrival) {
            val poolRate = SnrMath.ratio(pool.reached.toDouble(), (pool.reached + pool.missed).toDouble(), 0.5)
            (cell.reached + PRIOR_STRENGTH * poolRate) / (cell.reached + cell.missed + PRIOR_STRENGTH)
        } else {
            null
        }
        val interval = SnrMath.wilson(reversal, samples.toDouble())
        return SnrProbability(
            reach = reach,
            breakout = decided - reversal,
            reversal = reversal,
            unresolved = unresolved,
            samples = samples,
            reversalLow = interval.first,
            reversalHigh = interval.second,
            chanceReversal = chance * decided,
        )
    }

    fun resolve(stage: SnrStage, chance: Double, issued: SnrProbability?, outcome: SnrOutcome) {
        if (issued != null) score(issued, outcome)
        if (!chance.isFinite()) return
        for (cell in arrayOf(cells[stage.ordinal][bin(chance)], pooled[stage.ordinal])) {
            when (outcome) {
                SnrOutcome.BREAKOUT -> cell.breakouts++
                SnrOutcome.REVERSAL -> cell.reversals++
                SnrOutcome.UNRESOLVED -> cell.unresolved++
            }
            cell.chanceSum += chance
            cell.reached++
        }
    }

    fun missed(stage: SnrStage, chance: Double) {
        if (!chance.isFinite()) return
        cells[stage.ordinal][bin(chance)].missed++
        pooled[stage.ordinal].missed++
    }

    fun health(): SnrCalibrationHealth {
        if (scored == 0) return SnrCalibrationHealth.NONE
        var error = 0.0
        for (b in 0 until RELIABILITY_BINS) {
            if (reliabilityCount[b] > 0) error += abs(reliabilityForecast[b] - reliabilityHits[b]) / scored
        }
        return SnrCalibrationHealth(scored, brier / scored, baseline / scored, error)
    }

    private fun score(issued: SnrProbability, outcome: SnrOutcome) {
        val hit = DoubleArray(3) { if (it == outcome.ordinal) 1.0 else 0.0 }
        brier += square(issued.breakout - hit[0]) + square(issued.reversal - hit[1]) + square(issued.unresolved - hit[2])
        val chanceBreakout = 1.0 - issued.unresolved - issued.chanceReversal
        baseline += square(chanceBreakout - hit[0]) + square(issued.chanceReversal - hit[1]) +
            square(issued.unresolved - hit[2])
        val b = (issued.reversal * RELIABILITY_BINS).toInt().coerceIn(0, RELIABILITY_BINS - 1)
        reliabilityCount[b]++
        reliabilityForecast[b] += issued.reversal
        if (outcome == SnrOutcome.REVERSAL) reliabilityHits[b]++
        scored++
    }

    private fun bin(chance: Double): Int = when {
        !chance.isFinite() || chance < LOW_EDGE -> 0
        chance < HIGH_EDGE -> 1
        else -> 2
    }

    private fun square(v: Double) = v * v

    companion object {
        private const val BINS = 3
        private const val LOW_EDGE = 0.55
        private const val HIGH_EDGE = 0.72
        private const val PRIOR_STRENGTH = 100.0
        private const val MIN_SHARE = 0.02
        private const val RELIABILITY_BINS = 10

        /**
         * Chance that a driftless walk at [price] touches [hold] before [fail].
         * All three in oriented prices, so [fail] is below [hold]. NaN if they coincide.
         */
        fun chance(price: Double, fail: Double, hold: Double): Double {
            val position = SnrMath.ratio(price - fail, hold - fail, Double.NaN)
            return if (position.isNaN()) position else SnrMath.clamp(position, 0.0, 1.0)
        }
    }
}
