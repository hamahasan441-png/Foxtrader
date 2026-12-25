package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrContactFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounter
import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounterResult
import com.foxtrader.app.domain.usecase.snromega.model.SnrEvidenceStatus
import com.foxtrader.app.domain.usecase.snromega.model.SnrInvalidation
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcome
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcomeRecord
import com.foxtrader.app.domain.usecase.snromega.model.SnrPattern
import com.foxtrader.app.domain.usecase.snromega.model.SnrPrediction
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import com.foxtrader.app.domain.usecase.snromega.model.SnrSnapshot
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import com.foxtrader.app.domain.usecase.snromega.model.SnrStats
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** How much finished history a session keeps. Limits memory, never results. */
data class SnrRetention(
    val zones: Int = 400,
    val encounters: Int = 1_000,
    val snapshots: Int = 1_500,
    val signals: Int = 1_000,
) {
    companion object {
        val UNLIMITED = SnrRetention(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
    }
}

/**
 * The canonical SNR OMEGA computation: one closed bar in, updated state out.
 *
 * Live chart, replay, scanner and backtest all fold bars through this class,
 * so they cannot disagree. It is also why the engine cannot repaint: at bar `t`
 * nothing after `t` has been handed over, so nothing after `t` can be read.
 *
 * Work per bar is bounded by the active-zone limit, not by history length.
 * Not thread safe; [SnrOmegaEngine] serialises access.
 */
internal class SnrOmegaSession(
    val symbol: String,
    val provider: String,
    val timeframe: Timeframe,
    config: SnrOmegaConfig,
    private val tickSize: Double?,
    private val retention: SnrRetention = SnrRetention(),
) {
    enum class Append { ACCEPTED, DUPLICATE, OUT_OF_ORDER, INVALID }

    val config: SnrOmegaConfig = config.engineKey()
    val configVersion: String = this.config.version()

    private val ladder = this.config.ladderFor(timeframe)
    private val barMillis = timeframe.minutes * 60_000L
    private val bars = BarWindow(
        max(SnrFeatureReader.VOLATILITY_WINDOW, this.config.atrPeriod) + 60 +
            this.config.swingLeftBars + this.config.swingRightBars,
        this.config.atrPeriod,
    )
    private val scanner = PivotScanner(this.config.swingLeftBars, this.config.swingRightBars)
    private val structure = StructureTracker()
    private val features = SnrFeatureReader(bars)
    private val higher = ladder.map {
        HigherTimeframe(
            it, timeframe.minutes, this.config.swingLeftBars, this.config.swingRightBars, this.config.atrPeriod,
        )
    }

    private val zones = ArrayList<ZoneTrack>()
    private val open = ArrayList<EncounterTrack>()
    private val awaitingReach = ArrayList<PendingSnapshot>()
    private val restingHighs = ArrayList<Double>()
    private val restingLows = ArrayList<Double>()
    private val book = SnrCalibrationBook(this.config.minProbabilitySamples)
    private val desk = SnrSignalDesk(this.config, symbol, provider, timeframe, configVersion, retention.signals)

    private val archivedZones = ArrayDeque<SnrZone>()
    private val finishedEncounters = ArrayDeque<SnrEncounter>()
    private val snapshots = ArrayDeque<SnrSnapshot>()
    private val outcomes = ArrayDeque<SnrOutcomeRecord>()

    private var zonesConfirmed = 0
    private var encounterCount = 0
    private val outcomeCounts = IntArray(SnrOutcome.entries.size)
    private var waitReasons: List<SnrRejection> = listOf(SnrRejection.WARM_UP)
    private var context: SnrContext? = null
    private var lastGapSeq = 0
    private val missingBars = ArrayDeque<Pair<Int, Int>>()

    val size: Int get() = bars.count

    /** Encounters still being measured. Bounded: each settles within its own horizon. */
    val openEncounterCount: Int get() = open.size
    val lastTimestamp: Long? get() = if (bars.count == 0) null else bars.ts(bars.count - 1)

    fun append(bar: Candle): Append {
        if (!isValid(bar)) return Append.INVALID
        val last = lastTimestamp
        if (last != null) {
            if (bar.timestamp == last) return Append.DUPLICATE
            if (bar.timestamp < last) return Append.OUT_OF_ORDER
        }
        noteGap(bar, last)
        bars.add(bar)
        process(bar, bars.count - 1)
        return Append.ACCEPTED
    }

    private fun process(bar: Candle, seq: Int) {
        val atr = bars.atr(seq)
        // Existing state first, new zones last: a zone can never be tested by the
        // bar that confirmed it.
        for (zone in zones) zone.justEnded = null
        if (usable(atr)) {
            observeOpenEncounters(bar, seq)
            desk.observe(bar, seq)
            val flips = ArrayList<ZoneTrack>(0)
            for (zone in zones) advanceZone(zone, bar, seq, atr, flips)
            flips.forEach { admit(it, bar, seq) }
        }
        structure.onClose(bar.close, seq)
        sweepRestingSwings(bar)
        discover(bar, seq)
        if (usable(atr)) confirmCandidates(bar, seq, atr)
        context = if (features.ready(seq)) readContext(bar, seq) else null

        val now = context
        waitReasons = if (now == null || !usable(atr)) {
            listOf(SnrRejection.WARM_UP)
        } else {
            expireReach(bar, seq)
            for (zone in zones) recordApproach(zone, bar, seq, atr, now)
            readContacts(bar, seq, now)
            desk.evaluate(
                SnrSignalDesk.Moment(
                    seq = seq,
                    bar = bar,
                    atr = atr,
                    bars = bars,
                    zones = zones,
                    barsSinceGap = seq - lastGapSeq,
                    predict = { zone, stage, score, scale -> predict(stage, score, chanceOf(zone, stage, bar.close, scale)) },
                    approach = { zone -> approachOf(zone, seq, now) },
                ),
            )
        }
        retire(bar, seq)
    }

    // ---------------------------------------------------------------- data

    private fun isValid(bar: Candle): Boolean =
        bar.open.isFinite() && bar.high.isFinite() && bar.low.isFinite() && bar.close.isFinite() &&
            bar.low > 0.0 && bar.high >= bar.low && bar.open in bar.low..bar.high && bar.close in bar.low..bar.high &&
            (bar.volume.isFinite() && bar.volume >= 0.0)

    private fun noteGap(bar: Candle, last: Long?) {
        if (last == null) return
        val skipped = (bar.timestamp - last) / barMillis - 1
        if (skipped <= 0) return
        lastGapSeq = bars.count
        // The daily settlement break and the weekend are closures, not lost data.
        if (!spansDailyBreak(last + barMillis, bar.timestamp)) {
            missingBars.addLast(bars.count to skipped.coerceAtMost(QUALITY_WINDOW.toLong()).toInt())
        }
    }

    private fun spansDailyBreak(from: Long, to: Long): Boolean {
        val day = 86_400_000L
        val hour = 3_600_000L
        val nextBreak = Math.floorDiv(from - BREAK_END_HOUR * hour, day) + 1
        return nextBreak * day + BREAK_START_HOUR * hour <= to
    }

    private fun missingRatio(seq: Int): Double {
        while (missingBars.isNotEmpty() && seq - missingBars.first().first >= QUALITY_WINDOW) missingBars.removeFirst()
        val missing = missingBars.sumOf { it.second }
        return missing.toDouble() / (missing + QUALITY_WINDOW)
    }

    // ---------------------------------------------------------- discovery

    private fun discover(bar: Candle, seq: Int) {
        for (series in higher) {
            for (pivot in series.onBar(bar)) propose(pivot, series.timeframe, seq)
        }
        for (pivot in scanner.scan(bars)) {
            structure.onPivot(pivot)
            val resting = if (pivot.role == SnrRole.RESISTANCE) restingHighs else restingLows
            resting += pivot.extreme
            if (resting.size > MAX_RESTING_SWINGS) resting.removeAt(0)
            if (config.useExecutionZones || higher.isEmpty()) propose(pivot, timeframe, seq)
        }
    }

    private fun propose(pivot: ConfirmedPivot, origin: Timeframe, seq: Int) {
        val support = pivot.role == SnrRole.SUPPORT
        val floor = max(config.minWidthAtr * pivot.atr, 2.0 * (tickSize ?: 0.0))
        val cap = max(floor, config.maxWidthAtr * pivot.atr)
        val width = abs(pivot.body - pivot.extreme).coerceIn(floor, cap)
        val lower = if (support) pivot.extreme else pivot.extreme - width
        val upper = if (support) pivot.extreme + width else pivot.extreme
        if (lower <= 0.0) return
        val ratio = max(1, origin.minutes / timeframe.minutes)
        zones += ZoneTrack(
            id = zoneId(origin, pivot.role, pivot.originTimestamp, 0),
            originTimeframe = origin,
            role = pivot.role,
            pattern = if (support) SnrPattern.SWING_SUPPORT else SnrPattern.SWING_RESISTANCE,
            lower = lower,
            upper = upper,
            originTimestamp = pivot.originTimestamp,
            atrAtCreation = pivot.atr,
            excursion = max(0.0, pivot.excursion - width),
            bornSeq = seq,
            candidateDeadline = seq + config.maxCandidateBars * ratio,
            maxAgeBars = saturatingProduct(config.maxZoneAgeBars, ratio),
            parentId = null,
            generation = 0,
        )
    }

    private fun zoneId(origin: Timeframe, role: SnrRole, originTimestamp: Long, generation: Int): String =
        listOf(provider, symbol, timeframe.name, origin.name, role.name.first(), originTimestamp, "g$generation")
            .joinToString(":")

    /** A candidate becomes a zone once price has moved away from it and closed clear of it. */
    private fun confirmCandidates(bar: Candle, seq: Int, atr: Double) {
        for (index in zones.indices) {
            val zone = zones[index]
            if (zone.state != SnrLifecycle.CANDIDATE) continue
            val closeO = zone.sign * bar.close
            zone.excursion = max(zone.excursion, orientedHigh(zone, bar) - zone.near)
            when {
                closeO < zone.far -> drop(zone, SnrInvalidation.CLOSED_THROUGH_BEFORE_CONFIRMATION, bar.timestamp)
                zone.excursion >= config.minDisplacementAtr * zone.atrAtCreation &&
                    closeO - zone.near >= config.departureAtr * atr -> {
                    if (!mergeIntoExisting(zone, bar.timestamp)) confirm(zone, bar, seq, atr) else {
                        drop(zone, SnrInvalidation.MERGED, bar.timestamp)
                    }
                }
                seq >= zone.candidateDeadline -> drop(zone, SnrInvalidation.NO_DISPLACEMENT, bar.timestamp)
            }
        }
    }

    private fun confirm(zone: ZoneTrack, bar: Candle, seq: Int, atr: Double) {
        zone.moveTo(SnrLifecycle.CONFIRMED, bar.timestamp)
        zone.confirmedSeq = seq
        zone.confirmedTimestamp = bar.timestamp
        zonesConfirmed++
        val distance = (zone.sign * bar.close - zone.near) / atr
        for (k in stageDistances.indices) zone.stageArmed[k] = distance >= stageDistances[k] + STAGE_HYSTERESIS_ATR
    }

    private fun drop(zone: ZoneTrack, reason: SnrInvalidation, timestamp: Long) {
        zone.invalidation = reason
        zone.moveTo(SnrLifecycle.EXPIRED, timestamp)
    }

    /**
     * One band, one zone.
     *
     * Existing bounds never move to absorb a newcomer: a zone the trader has
     * already seen must stay where it was drawn. A newcomer from the same or a
     * lower timeframe is recorded as confluence on the zone already there; one
     * from a higher timeframe takes over and the lesser zones it covers retire.
     */
    private fun mergeIntoExisting(zone: ZoneTrack, timestamp: Long): Boolean {
        val rivals = zones.filter {
            it !== zone && it.role == zone.role && it.state.isTradable &&
                it.overlaps(zone.lower, zone.upper, config.mergeOverlap)
        }
        val host = rivals.firstOrNull { it.originTimeframe.minutes >= zone.originTimeframe.minutes }
        if (host != null) {
            if (zone.originTimeframe != host.originTimeframe) host.confluent += zone.originTimeframe
            return true
        }
        for (lesser in rivals) {
            zone.confluent += lesser.originTimeframe
            // A visit in progress is left to finish; the two then coexist briefly.
            if (lesser.current == null) drop(lesser, SnrInvalidation.SUPERSEDED, timestamp)
        }
        return false
    }

    private fun admit(flip: ZoneTrack, bar: Candle, seq: Int) {
        if (mergeIntoExisting(flip, bar.timestamp)) return
        zones += flip
        confirm(flip, bar, seq, bars.atr(seq))
    }

    // ---------------------------------------------------------- lifecycle

    private fun advanceZone(zone: ZoneTrack, bar: Candle, seq: Int, atr: Double, flips: MutableList<ZoneTrack>) {
        if (zone.state == SnrLifecycle.BROKEN) {
            followBreak(zone, bar, seq, atr, flips)
            return
        }
        if (!zone.state.isTradable) return
        val lowO = orientedLow(zone, bar)
        val closeO = zone.sign * bar.close
        val touching = lowO <= zone.near
        if (touching) zone.touches++

        var visit = zone.current
        if (visit == null) {
            if (!touching) {
                settleState(zone, null, closeO, bar.timestamp)
                return
            }
            visit = beginEncounter(zone, bar, seq, atr)
        }
        visit.bars++
        visit.extreme = minOf(visit.extreme, lowO)
        if (visit.startSeq == seq) {
            visit.observeReaction(seq, orientedHigh(zone, bar), closeO, config.reactionWindowBars)
            visit.observeOutcome(seq, orientedHigh(zone, bar), lowO, closeO, config.outcomeHorizonBars)
        }
        val broken = readBreak(zone, visit, lowO, closeO, atr)
        when {
            broken -> {
                endEncounter(zone, visit, SnrEncounterResult.BROKEN, bar.timestamp)
                visit.closeReaction()
                zone.brokenSeq = seq
                zone.invalidation = SnrInvalidation.ACCEPTED_BREAK
                zone.moveTo(SnrLifecycle.BROKEN, bar.timestamp)
                followBreak(zone, bar, seq, atr, flips)
            }
            closeO - zone.near >= config.departureAtr * atr -> {
                endEncounter(zone, visit, SnrEncounterResult.HELD, bar.timestamp)
                settleState(zone, null, closeO, bar.timestamp)
            }
            else -> settleState(zone, visit, closeO, bar.timestamp)
        }
    }

    private fun beginEncounter(zone: ZoneTrack, bar: Candle, seq: Int, atr: Double): EncounterTrack {
        // The previous visit's reaction window ends where this visit begins.
        open.forEach { if (it.zone === zone) it.closeReaction() }
        // Read before the encounter is counted, so it holds only what was known on the way in.
        val before = context?.let { approachOf(zone, seq - 1, it) }
        zone.encounters++
        encounterCount++
        val visit = EncounterTrack(zone, zone.encounters, seq, bar.timestamp, atr, config.outcomeBarrierAtr, before)
        zone.current = visit
        open += visit
        val mine = awaitingReach.filter { it.zone === zone }
        visit.waiting += mine
        awaitingReach.removeAll(mine.toSet())
        zone.stageArmed.fill(false)
        return visit
    }

    /**
     * Acceptance beyond the far edge.
     *
     * Only closes count. Between the edge and the buffer nothing changes either
     * way, so price oscillating on the line cannot flicker the state.
     */
    private fun readBreak(zone: ZoneTrack, visit: EncounterTrack, lowO: Double, closeO: Double, atr: Double): Boolean {
        val beyond = (zone.far - closeO) / atr
        when {
            beyond >= config.acceptanceBufferAtr -> visit.closesBeyond++
            beyond <= 0.0 -> {
                if (visit.closesBeyond > 0 || lowO < zone.far) visit.reclaimed = true
                visit.closesBeyond = 0
                if (closeO <= zone.near) visit.closesInside++
            }
        }
        if (lowO < zone.far) visit.swept = true
        return visit.closesBeyond >= config.acceptanceCloses ||
            (visit.closesBeyond > 0 && beyond >= config.decisiveBreakAtr)
    }

    private fun endEncounter(zone: ZoneTrack, visit: EncounterTrack, result: SnrEncounterResult, timestamp: Long) {
        visit.result = result
        visit.endTimestamp = timestamp
        zone.current = null
        zone.justEnded = visit
        zone.episode++
    }

    private fun settleState(zone: ZoneTrack, visit: EncounterTrack?, closeO: Double, timestamp: Long) {
        val target = when {
            visit != null && visit.closesBeyond > 0 -> SnrLifecycle.BREAK_PENDING
            visit != null && (closeO < (zone.near + zone.far) / 2.0 || visit.swept) -> SnrLifecycle.CRITICAL
            zone.encounters == 0 -> SnrLifecycle.FRESH
            zone.reactions.size < 2 -> SnrLifecycle.TESTED
            else -> {
                val decay = SnrMath.reactionDecay(zone.reactions)
                when {
                    decay >= WEAKENING_DECAY -> SnrLifecycle.WEAKENING
                    decay <= 0.0 -> SnrLifecycle.STRENGTHENING
                    else -> SnrLifecycle.TESTED
                }
            }
        }
        zone.moveTo(target, timestamp)
    }

    /** After a break: a clean move away creates the flipped zone; anything else retires this one. */
    private fun followBreak(zone: ZoneTrack, bar: Candle, seq: Int, atr: Double, flips: MutableList<ZoneTrack>) {
        val closeO = zone.sign * bar.close
        when {
            zone.far - closeO >= config.departureAtr * atr -> {
                zone.moveTo(SnrLifecycle.INVERTED, bar.timestamp)
                if (zone.generation < MAX_FLIPS) flips += flipOf(zone, seq, atr, zone.far - closeO)
            }
            closeO > zone.near -> drop(zone, SnrInvalidation.BREAK_RECLAIMED, bar.timestamp)
            seq - zone.brokenSeq >= config.inversionWindowBars -> drop(zone, SnrInvalidation.BREAK_STALLED, bar.timestamp)
        }
    }

    private fun flipOf(zone: ZoneTrack, seq: Int, atr: Double, departure: Double): ZoneTrack {
        val role = zone.role.opposite
        return ZoneTrack(
            id = zoneId(zone.originTimeframe, role, zone.originTimestamp, zone.generation + 1),
            originTimeframe = zone.originTimeframe,
            role = role,
            pattern = if (role == SnrRole.RESISTANCE) {
                SnrPattern.SUPPORT_TURNED_RESISTANCE
            } else {
                SnrPattern.RESISTANCE_TURNED_SUPPORT
            },
            lower = zone.lower,
            upper = zone.upper,
            originTimestamp = zone.originTimestamp,
            atrAtCreation = atr,
            excursion = departure,
            bornSeq = seq,
            candidateDeadline = seq,
            maxAgeBars = zone.maxAgeBars,
            parentId = zone.id,
            generation = zone.generation + 1,
        )
    }

    // ------------------------------------------- reactions and outcomes

    private fun observeOpenEncounters(bar: Candle, seq: Int) {
        for (visit in open) {
            val zone = visit.zone
            val high = orientedHigh(zone, bar)
            val low = orientedLow(zone, bar)
            val close = zone.sign * bar.close
            visit.observeReaction(seq, high, close, config.reactionWindowBars)
            visit.observeOutcome(seq, high, low, close, config.outcomeHorizonBars)
        }
    }

    private fun publishOutcome(visit: EncounterTrack, bar: Candle, seq: Int) {
        val outcome = visit.outcome ?: return
        if (!visit.counted) {
            visit.counted = true
            outcomeCounts[outcome.ordinal]++
        }
        if (visit.waiting.isEmpty()) return
        for (pending in visit.waiting) {
            book.resolve(pending.stage, pending.chance, pending.issued, outcome)
            keep(
                outcomes,
                SnrOutcomeRecord(
                    pending.id, pending.zone.id, pending.stage, true, outcome, visit.ambiguous,
                    bar.timestamp, seq - pending.seq,
                ),
                retention.snapshots,
            )
        }
        visit.waiting.clear()
    }

    private fun expireReach(bar: Candle, seq: Int) {
        if (awaitingReach.isEmpty()) return
        val late = awaitingReach.filter { seq >= it.reachDeadline }
        for (pending in late) {
            book.missed(pending.stage, pending.chance)
            keep(
                outcomes,
                SnrOutcomeRecord(
                    pending.id, pending.zone.id, pending.stage, false, null, false, bar.timestamp, seq - pending.seq,
                ),
                retention.snapshots,
            )
        }
        if (late.isNotEmpty()) awaitingReach.removeAll(late.toSet())
    }

    // -------------------------------------------------------- prediction

    private val stageDistances = doubleArrayOf(
        this.config.approachFarAtr, this.config.approachMidAtr, this.config.approachNearAtr,
    )

    private fun recordApproach(zone: ZoneTrack, bar: Candle, seq: Int, atr: Double, now: SnrContext) {
        if (!zone.state.isTradable || zone.current != null || zone.justEnded != null || zone.confirmedSeq >= seq) return
        val distance = (zone.sign * bar.close - zone.near) / atr
        // A bar that jumps several stages is recorded at the closest one only: it
        // was never observed at the others.
        var reached = -1
        for (k in stageDistances.indices) {
            if (distance >= stageDistances[k] + STAGE_HYSTERESIS_ATR) {
                zone.stageArmed[k] = true
            } else if (zone.stageArmed[k] && distance <= stageDistances[k]) {
                zone.stageArmed[k] = false
                reached = k
            }
        }
        if (reached < 0) return
        if (reached == 0) zone.episode++
        val pending = record(zone, SnrStage.entries[reached], bar, seq, atr, approachOf(zone, seq, now), null)
        awaitingReach += pending
    }

    private fun readContacts(bar: Candle, seq: Int, now: SnrContext) {
        val iterator = open.iterator()
        while (iterator.hasNext()) {
            val visit = iterator.next()
            val zone = visit.zone
            val live = zone.current === visit || zone.justEnded === visit
            if (live) {
                visit.contact = features.contact(visit, seq)
                val age = seq - visit.startSeq
                val stage = when (age) {
                    0 -> SnrStage.CONTACT
                    config.postContactBars -> SnrStage.POST_CONTACT
                    else -> null
                }
                // Once the outcome is known there is nothing left to predict.
                if (stage != null && visit.outcome == null) {
                    val approach = visit.approach ?: approachOf(zone, seq, now)
                    visit.waiting += record(zone, stage, bar, seq, visit.atr, approach, visit.contact)
                }
            }
            publishOutcome(visit, bar, seq)
            if (visit.settled && !live) {
                keep(finishedEncounters, visit.toModel(), retention.encounters)
                iterator.remove()
            }
        }
    }

    @Suppress("LongParameterList")
    private fun record(
        zone: ZoneTrack,
        stage: SnrStage,
        bar: Candle,
        seq: Int,
        atr: Double,
        approach: SnrApproachFeatures,
        contact: SnrContactFeatures?,
    ): PendingSnapshot {
        val score = SnrEvidence.score(approach, contact)
        val chance = chanceOf(zone, stage, bar.close, atr)
        val prediction = predict(stage, score, chance)
        val id = "${zone.id}@${stage.name}:${bar.timestamp}"
        keep(
            snapshots,
            SnrSnapshot(
                id = id, zoneId = zone.id, stage = stage, episode = zone.episode, timestamp = bar.timestamp,
                price = bar.close, atr = atr, approach = approach, contact = contact, prediction = prediction,
                engineVersion = SNR_OMEGA_ENGINE_VERSION, configVersion = configVersion,
            ),
            retention.snapshots,
        )
        return PendingSnapshot(id, zone, stage, chance, prediction.probability, seq, seq + config.reachHorizonBars)
    }

    /** Before arrival the walk is taken to start at the near edge, because the outcome is conditional on getting there. */
    private fun chanceOf(zone: ZoneTrack, stage: SnrStage, close: Double, atr: Double): Double {
        val barrier = config.outcomeBarrierAtr * atr
        val from = if (stage.isPreArrival) zone.near else zone.sign * close
        return SnrCalibrationBook.chance(from, zone.far - barrier, zone.near + barrier)
    }

    private fun predict(stage: SnrStage, score: SnrEvidence.Score, chance: Double): SnrPrediction {
        val probability = book.estimate(stage, chance)
        return SnrPrediction(
            breakoutPressure = score.breakout,
            reversalEvidence = score.reversal,
            status = if (probability != null) SnrEvidenceStatus.MEASURED else SnrEvidenceStatus.SCORE_ONLY,
            probability = probability,
            modelVersion = SnrEvidence.MODEL_VERSION,
        )
    }

    private fun approachOf(zone: ZoneTrack, seq: Int, now: SnrContext): SnrApproachFeatures {
        val price = zone.sign * bars.close(seq)
        var opposing = Double.NaN
        for (other in zones) {
            if (other.role == zone.role || !other.state.isTradable) continue
            // The other zone's near edge faces price from the far side.
            val gap = zone.sign * (if (zone.role == SnrRole.SUPPORT) other.lower else other.upper) - price
            if (gap >= 0.0 && (opposing.isNaN() || gap < opposing)) opposing = gap
        }
        var resting = Double.NaN
        for (swing in if (zone.role == SnrRole.SUPPORT) restingLows else restingHighs) {
            val gap = zone.far - zone.sign * swing
            if (gap >= 0.0 && (resting.isNaN() || gap < resting)) resting = gap
        }
        return features.approach(zone, seq, now, rankOf(zone.originTimeframe), opposing, resting)
    }

    private fun readContext(bar: Candle, seq: Int): SnrContext {
        val known = higher.filter { it.structure.trend != 0 }
        return SnrContext(
            atrPercentile = features.atrPercentile(seq),
            trend = structure.trend,
            higherTrend = if (known.isEmpty()) Double.NaN else known.sumOf { it.structure.trend }.toDouble() / known.size,
            barsSinceBreak = if (structure.lastBreak < 0) MAX_BREAK_AGE else (seq - structure.lastBreak).coerceAtMost(MAX_BREAK_AGE),
            sessionOrdinal = sessionOf(bar.timestamp),
            missingBarRatio = missingRatio(seq),
            tickVolumeRatio = features.tickVolumeRatio(seq),
        )
    }

    private fun rankOf(origin: Timeframe): Int = if (origin == timeframe) 0 else ladder.indexOf(origin) + 1

    private fun sweepRestingSwings(bar: Candle) {
        restingHighs.removeAll { bar.high >= it }
        restingLows.removeAll { bar.low <= it }
    }

    // --------------------------------------------------------- retirement

    private fun retire(bar: Candle, seq: Int) {
        for (zone in zones) {
            if (zone.state.isTerminal || zone.state == SnrLifecycle.CANDIDATE || zone.current != null) continue
            when {
                zone.state == SnrLifecycle.BROKEN -> Unit
                seq - zone.confirmedSeq > zone.maxAgeBars -> drop(zone, SnrInvalidation.TOO_OLD, bar.timestamp)
                zone.encounters >= config.maxEncounters -> drop(zone, SnrInvalidation.TOO_MANY_TESTS, bar.timestamp)
            }
        }
        val live = zones.count { it.state.isTradable }
        if (live > config.maxActiveZones) {
            // The furthest execution-timeframe zones go first: they are the cheapest to rediscover.
            zones.filter { it.state.isTradable && it.current == null }
                .sortedWith(
                    compareBy<ZoneTrack> { rankOf(it.originTimeframe) }
                        .thenByDescending { abs(bar.close - (it.lower + it.upper) / 2.0) }
                        .thenBy { it.id },
                )
                .take(live - config.maxActiveZones)
                .forEach { drop(it, SnrInvalidation.CAPACITY, bar.timestamp) }
        }
        val iterator = zones.iterator()
        while (iterator.hasNext()) {
            val zone = iterator.next()
            if (!zone.state.isTerminal) continue
            // A retired zone is no longer visited each bar, so nothing else would clear this.
            zone.justEnded = null
            // Candidates that never became zones are not history worth keeping.
            if (zone.confirmedTimestamp != null) keep(archivedZones, model(zone, null, null), retention.zones)
            iterator.remove()
        }
    }

    // ------------------------------------------------------------- output

    fun analysis(): SnrOmegaAnalysis {
        val seq = bars.count - 1
        val now = context
        val close = if (seq >= 0) bars.close(seq) else null
        val live = zones
            .filter { !it.state.isTerminal }
            .map { zone ->
                val score = if (now != null && zone.state.isTradable) {
                    SnrEvidence.score(approachOf(zone, seq, now), zone.current?.contact)
                } else {
                    null
                }
                model(zone, score, zone.current?.contact)
            }
            .sortedWith(compareBy<SnrZone> { zone -> close?.let { distance(zone, it) } ?: 0.0 }.thenBy { it.id })
        return SnrOmegaAnalysis(
            symbol = symbol,
            provider = provider,
            timeframe = timeframe,
            lastBarTimestamp = lastTimestamp,
            lastClose = close,
            atr = if (seq >= 0) bars.atr(seq).takeIf { usable(it) } else null,
            zones = live,
            archivedZones = archivedZones.toList(),
            encounters = finishedEncounters + open.map { it.toModel() },
            snapshots = snapshots.toList(),
            outcomes = outcomes.toList(),
            signals = desk.signals(),
            results = desk.results(),
            waitReasons = waitReasons,
            rejections = desk.rejections(),
            calibration = book.health(),
            stats = SnrStats(
                bars = bars.count,
                zonesConfirmed = zonesConfirmed,
                encounters = encounterCount,
                breakouts = outcomeCounts[SnrOutcome.BREAKOUT.ordinal],
                reversals = outcomeCounts[SnrOutcome.REVERSAL.ordinal],
                unresolved = outcomeCounts[SnrOutcome.UNRESOLVED.ordinal],
                signals = desk.emitted,
                targets = desk.targets,
                stops = desk.stops,
                timeouts = desk.timeouts,
                grossR = desk.grossR,
            ),
            engineVersion = SNR_OMEGA_ENGINE_VERSION,
            modelVersion = SnrEvidence.MODEL_VERSION,
            configVersion = configVersion,
        )
    }

    private fun model(zone: ZoneTrack, score: SnrEvidence.Score?, contact: SnrContactFeatures?) = SnrZone(
        id = zone.id,
        symbol = symbol,
        provider = provider,
        timeframe = timeframe,
        originTimeframe = zone.originTimeframe,
        role = zone.role,
        pattern = zone.pattern,
        lower = zone.lower,
        upper = zone.upper,
        originTimestamp = zone.originTimestamp,
        confirmedTimestamp = zone.confirmedTimestamp,
        updatedTimestamp = zone.updatedTimestamp,
        atrAtCreation = zone.atrAtCreation,
        touchCount = zone.touches,
        encounterCount = zone.encounters,
        reactionsAtr = zone.reactions.toList(),
        strength = strengthOf(zone),
        lifecycle = zone.state,
        breakoutPressure = score?.breakout ?: 0,
        reversalEvidence = score?.reversal ?: 0,
        factors = score?.factors.orEmpty(),
        invalidation = zone.invalidation,
        parentId = zone.parentId,
        confluentTimeframes = zone.confluent.toSet(),
        transitions = zone.transitions.toList(),
        engineVersion = SNR_OMEGA_ENGINE_VERSION,
        configVersion = configVersion,
    )

    /** How well established the zone is. Says nothing about where price goes next. */
    private fun strengthOf(zone: ZoneTrack): Int {
        val timeframePart = 30.0 * (rankOf(zone.originTimeframe) + 1) / (ladder.size + 1)
        val displacementPart = 25.0 * SnrMath.clamp(zone.excursion / zone.atrAtCreation / 4.0, 0.0, 1.0)
        val confluencePart = 15.0 * SnrMath.clamp(zone.confluent.size / 2.0, 0.0, 1.0)
        val reactionPart = if (zone.reactions.isEmpty()) 15.0 else {
            30.0 * SnrMath.clamp(zone.reactions.average() / 3.0, 0.0, 1.0)
        }
        val decay = SnrMath.reactionDecay(zone.reactions).takeIf { it.isFinite() } ?: 0.0
        val penalty = 20.0 * SnrMath.clamp(decay, 0.0, 1.0)
        return (timeframePart + displacementPart + confluencePart + reactionPart - penalty).roundToInt().coerceIn(0, 100)
    }

    private fun distance(zone: SnrZone, price: Double): Double = when {
        price > zone.upper -> price - zone.upper
        price < zone.lower -> zone.lower - price
        else -> 0.0
    }

    private fun orientedLow(zone: ZoneTrack, bar: Candle) = if (zone.sign > 0) bar.low else -bar.high
    private fun orientedHigh(zone: ZoneTrack, bar: Candle) = if (zone.sign > 0) bar.high else -bar.low
    private fun usable(atr: Double) = atr.isFinite() && atr > 0.0

    private fun saturatingProduct(a: Int, b: Int): Int =
        (a.toLong() * b).coerceAtMost(Int.MAX_VALUE / 2L).toInt()

    private fun <T> keep(target: ArrayDeque<T>, item: T, limit: Int) {
        target.addLast(item)
        while (target.size > limit) target.removeFirst()
    }

    companion object {
        private const val STAGE_HYSTERESIS_ATR = 0.5
        private const val WEAKENING_DECAY = 0.40
        private const val MAX_FLIPS = 2
        private const val MAX_RESTING_SWINGS = 64
        private const val MAX_BREAK_AGE = 500
        private const val QUALITY_WINDOW = 100
        private const val BREAK_START_HOUR = 21L
        private const val BREAK_END_HOUR = 23L

        /** 0 Asia, 1 London, 2 London/New York overlap, 3 New York, 4 rollover. UTC, without daylight saving. */
        fun sessionOf(timestamp: Long): Int = when (Math.floorMod(timestamp / 3_600_000L, 24L).toInt()) {
            in 0..6 -> 0
            in 7..11 -> 1
            in 12..15 -> 2
            in 16..20 -> 3
            else -> 4
        }
    }
}
