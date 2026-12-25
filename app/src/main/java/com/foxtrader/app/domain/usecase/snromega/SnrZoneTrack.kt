package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrContactFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounter
import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounterResult
import com.foxtrader.app.domain.usecase.snromega.model.SnrInvalidation
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcome
import com.foxtrader.app.domain.usecase.snromega.model.SnrPattern
import com.foxtrader.app.domain.usecase.snromega.model.SnrProbability
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import com.foxtrader.app.domain.usecase.snromega.model.SnrTransition
import kotlin.math.max
import kotlin.math.min

/**
 * Prices are multiplied by the zone's [sign] everywhere below, so support and
 * resistance share one implementation: in these "oriented" prices every zone is
 * a support, the near edge is above the far edge, and a break is a move down.
 */
internal class ZoneTrack(
    val id: String,
    val originTimeframe: Timeframe,
    val role: SnrRole,
    val pattern: SnrPattern,
    val lower: Double,
    val upper: Double,
    val originTimestamp: Long,
    val atrAtCreation: Double,
    /** Furthest move away from the near edge so far, in price. */
    var excursion: Double,
    val bornSeq: Int,
    val candidateDeadline: Int,
    val maxAgeBars: Int,
    val parentId: String?,
    val generation: Int,
) {
    val sign = if (role == SnrRole.SUPPORT) 1.0 else -1.0
    val near = if (role == SnrRole.SUPPORT) upper else -lower
    val far = if (role == SnrRole.SUPPORT) lower else -upper
    val width = upper - lower

    var state = SnrLifecycle.CANDIDATE
        private set
    var invalidation: SnrInvalidation? = null
    var confirmedSeq = -1
    var confirmedTimestamp: Long? = null
    var updatedTimestamp = originTimestamp
    var brokenSeq = -1
    var touches = 0
    var encounters = 0
    var episode = 0
    var current: EncounterTrack? = null

    /** The encounter that finished on the bar being processed, if any. */
    var justEnded: EncounterTrack? = null
    val reactions = ArrayList<Double>(4)
    val confluent = LinkedHashSet<Timeframe>()
    val transitions = ArrayList<SnrTransition>(6)

    /** An approach stage may be recorded again only after price has moved back out past it. */
    val stageArmed = BooleanArray(APPROACH_STAGES)

    fun moveTo(next: SnrLifecycle, timestamp: Long) {
        if (next == state) return
        // A first visit can go straight to critical or broken within one bar;
        // the history still records that the zone was tested on the way.
        if (next !in state.allowedNext && SnrLifecycle.TESTED in state.allowedNext && next in SnrLifecycle.TESTED.allowedNext) {
            moveTo(SnrLifecycle.TESTED, timestamp)
        }
        check(next in state.allowedNext) { "Illegal zone transition $state -> $next" }
        transitions += SnrTransition(state, next, timestamp)
        if (transitions.size > MAX_TRANSITIONS) transitions.removeAt(0)
        state = next
        updatedTimestamp = timestamp
    }

    fun overlaps(low: Double, high: Double, minimumShare: Double): Boolean {
        val shared = min(upper, high) - max(lower, low)
        val narrower = min(width, high - low)
        return shared > 0.0 && narrower > 0.0 && shared / narrower >= minimumShare
    }

    companion object {
        const val APPROACH_STAGES = 3
        private const val MAX_TRANSITIONS = 60
    }
}

/** A snapshot waiting to learn what happened. */
internal class PendingSnapshot(
    val id: String,
    val zone: ZoneTrack,
    val stage: SnrStage,
    val chance: Double,
    val issued: SnrProbability?,
    val seq: Int,
    val reachDeadline: Int,
)

/** One visit to a zone, from first touch to departure or break. */
internal class EncounterTrack(
    val zone: ZoneTrack,
    val ordinal: Int,
    val startSeq: Int,
    val startTimestamp: Long,
    val atr: Double,
    barrierAtr: Double,
    /** What was known on the bar before contact, or null right after warm-up. */
    val approach: SnrApproachFeatures?,
) {
    val id = "${zone.id}#$ordinal"

    // Visit
    var bars = 0
    var closesInside = 0
    var closesBeyond = 0
    var extreme = Double.POSITIVE_INFINITY
    var swept = false
    var reclaimed = false
    var endTimestamp: Long? = null
    var result = SnrEncounterResult.ONGOING
    var signalled = false
    var contact: SnrContactFeatures? = null

    // Reaction: maximum favourable excursion inside a fixed window
    private var bestMove = 0.0
    var reaction: Double? = null
        private set

    // Outcome: first passage of two barriers
    val holdBarrier = zone.near + barrierAtr * atr
    val failBarrier = zone.far - barrierAtr * atr
    var outcome: SnrOutcome? = null
        private set
    var ambiguous = false
        private set
    var counted = false
    val waiting = ArrayList<PendingSnapshot>(5)

    val maxPenetrationAtr: Double get() = max(0.0, zone.near - extreme) / atr
    val settled: Boolean get() = reaction != null && outcome != null

    /**
     * Track the best move away from the zone.
     *
     * On the contact bar only the close is certain to come after the touch; its
     * high may have been printed on the way in.
     */
    fun observeReaction(seq: Int, highO: Double, closeO: Double, windowBars: Int) {
        if (reaction != null) return
        bestMove = max(bestMove, (if (seq == startSeq) closeO else highO) - zone.near)
        if (seq - startSeq >= windowBars) closeReaction()
    }

    /** Ends the measurement early: a break or a new visit makes later movement a different event. */
    fun closeReaction() {
        if (reaction == null) {
            reaction = bestMove / atr
            zone.reactions += bestMove / atr
        }
    }

    /**
     * Which barrier was passed first.
     *
     * If one bar spans both, OHLC cannot say which came first, so the encounter
     * is unresolved and marked ambiguous instead of being given to either side.
     */
    fun observeOutcome(seq: Int, highO: Double, lowO: Double, closeO: Double, horizonBars: Int) {
        if (outcome != null) return
        val failed = lowO <= failBarrier
        val held = (if (seq == startSeq) closeO else highO) >= holdBarrier
        when {
            failed && held -> {
                ambiguous = true
                outcome = SnrOutcome.UNRESOLVED
            }
            failed -> outcome = SnrOutcome.BREAKOUT
            held -> outcome = SnrOutcome.REVERSAL
            seq - startSeq >= horizonBars -> outcome = SnrOutcome.UNRESOLVED
        }
    }

    fun toModel() = SnrEncounter(
        id = id,
        zoneId = zone.id,
        ordinal = ordinal,
        startTimestamp = startTimestamp,
        endTimestamp = endTimestamp,
        bars = bars,
        maxPenetrationAtr = maxPenetrationAtr,
        swept = swept,
        reclaimed = reclaimed,
        result = result,
        reactionAtr = reaction,
    )
}
