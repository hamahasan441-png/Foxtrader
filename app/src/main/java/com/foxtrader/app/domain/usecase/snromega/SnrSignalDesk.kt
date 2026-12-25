package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrEntryStyle
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrPrediction
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrSetup
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignalResult
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import kotlin.math.abs
import kotlin.math.max

/**
 * Turns confirmed zone behaviour into setups, or into reasons to wait.
 *
 * Every setup needs a real encounter, a closed confirming bar, a structural
 * response, enough evidence and acceptable risk. A forecast alone is never
 * enough. Each encounter can publish once, for the life of the series.
 */
internal class SnrSignalDesk(
    private val config: SnrOmegaConfig,
    private val symbol: String,
    private val provider: String,
    private val timeframe: Timeframe,
    private val configVersion: String,
    private val retention: Int,
) {
    class Moment(
        val seq: Int,
        val bar: Candle,
        val atr: Double,
        val bars: BarWindow,
        val zones: List<ZoneTrack>,
        val barsSinceGap: Int,
        val predict: (ZoneTrack, SnrStage, SnrEvidence.Score, Double) -> SnrPrediction,
        val approach: (ZoneTrack) -> SnrApproachFeatures,
    )

    private class Proposal(val visit: EncounterTrack, val signal: SnrSignal, val rank: Int)

    private class OpenTrade(val signal: SnrSignal, val seq: Int) {
        var fill = Double.NaN
        var fillTimestamp = 0L
    }

    private val signals = ArrayDeque<SnrSignal>()
    private val results = LinkedHashMap<String, SnrSignalResult>()
    private val trades = ArrayList<OpenTrade>()
    private val rejected = HashMap<SnrRejection, Int>()
    private val lastSeq = IntArray(2) { NEVER }

    var emitted = 0
        private set
    var targets = 0
        private set
    var stops = 0
        private set
    var timeouts = 0
        private set
    var grossR = 0.0
        private set

    fun signals(): List<SnrSignal> = signals.toList()
    fun results(): Map<String, SnrSignalResult> = LinkedHashMap(results)
    fun rejections(): Map<SnrRejection, Int> = HashMap(rejected)

    /** Publishes at most one signal for this bar and returns why nothing was published otherwise. */
    fun evaluate(now: Moment): List<SnrRejection> {
        val reasons = LinkedHashSet<SnrRejection>()
        val proposals = ArrayList<Proposal>(1)
        var visiting = false
        for (zone in now.zones) {
            val visit = zone.current ?: zone.justEnded ?: continue
            visiting = true
            if (visit.signalled) {
                reasons += SnrRejection.DUPLICATE
                continue
            }
            val refusals = ArrayList<SnrRejection>(4)
            val proposal = if (zone.brokenSeq == now.seq) {
                breakout(zone, visit, now, refusals)
            } else if (zone.brokenSeq < 0) {
                reversal(zone, visit, now, refusals)
            } else {
                null
            }
            if (proposal != null) proposals += proposal
            reasons += refusals
        }
        if (!visiting) reasons += if (anyZoneNear(now)) SnrRejection.NO_ENCOUNTER else SnrRejection.NO_ZONE_NEARBY

        val chosen = choose(proposals, now, reasons)
        if (chosen == null) {
            // Being nowhere near a zone is the normal state, not a refusal worth counting.
            if (visiting) reasons.forEach { rejected.merge(it, 1, Int::plus) }
            return reasons.toList()
        }
        publish(chosen, now)
        return emptyList()
    }

    private fun choose(proposals: List<Proposal>, now: Moment, reasons: MutableSet<SnrRejection>): Proposal? {
        if (proposals.isEmpty()) return null
        if (proposals.map { it.signal.direction }.distinct().size > 1) {
            reasons += SnrRejection.DIRECTION_CONFLICT
            return null
        }
        // Overlapping zones describe one event: the best-established one speaks for it.
        val best = proposals.sortedWith(
            compareByDescending<Proposal> { it.rank }.thenByDescending { it.signal.evidence }.thenBy { it.signal.id },
        ).first()
        if (now.seq - lastSeq[best.signal.direction.ordinal] <= config.signalSpacingBars) {
            reasons += SnrRejection.TOO_SOON
            return null
        }
        // The others were the same opportunity, so they must not fire later on their own.
        proposals.forEach { it.visit.signalled = true }
        return best
    }

    private fun publish(chosen: Proposal, now: Moment) {
        val signal = chosen.signal
        lastSeq[signal.direction.ordinal] = now.seq
        emitted++
        signals.addLast(signal)
        results[signal.id] = SnrSignalResult(signal.id, SnrExit.OPEN, null, null, null, null, null, 0)
        while (signals.size > retention) results.remove(signals.removeFirst().id)
        trades += OpenTrade(signal, now.seq)
    }

    private fun reversal(
        zone: ZoneTrack,
        visit: EncounterTrack,
        now: Moment,
        refusals: MutableList<SnrRejection>,
    ): Proposal? {
        // The first return to a flipped zone is the retest entry of the breakout that made it.
        val retest = zone.pattern.isFlip && zone.encounters == 1
        if (retest) {
            if (!config.breakoutSignals || config.breakoutEntry == SnrBreakoutEntry.ACCEPTANCE) return null
        } else if (!config.reversalSignals) {
            return null
        }
        val s = zone.sign
        val closeO = s * now.bar.close
        val openO = s * now.bar.open
        val contact = visit.contact ?: return null

        if (closeO <= zone.near || closeO <= openO || contact.closeLocation < config.minCloseLocation) {
            refusals += SnrRejection.NO_REJECTION
            return null
        }
        if (!respondsAbovePriorBars(zone, now)) {
            refusals += SnrRejection.NO_STRUCTURE_RESPONSE
            return null
        }
        if (now.seq - visit.startSeq > config.maxConfirmationBars) {
            refusals += SnrRejection.CONFIRMATION_TOO_LATE
            return null
        }
        val style = when {
            retest -> SnrEntryStyle.RETEST
            visit.reclaimed -> SnrEntryStyle.SWEEP_RECLAIM
            else -> SnrEntryStyle.REJECTION
        }
        val setup = when {
            retest && zone.role == SnrRole.SUPPORT -> SnrSetup.RESISTANCE_BREAKOUT
            retest -> SnrSetup.SUPPORT_BREAKOUT
            zone.role == SnrRole.SUPPORT -> SnrSetup.SUPPORT_REVERSAL
            else -> SnrSetup.RESISTANCE_REVERSAL
        }
        val stopO = minOf(visit.extreme, zone.far) - config.stopBufferAtr * now.atr
        return propose(zone, visit, now, refusals, setup, style, zone.role.holdDirection, closeO, stopO, s, holds = true)
    }

    private fun breakout(
        zone: ZoneTrack,
        visit: EncounterTrack,
        now: Moment,
        refusals: MutableList<SnrRejection>,
    ): Proposal? {
        if (!config.breakoutSignals || config.breakoutEntry == SnrBreakoutEntry.RETEST) return null
        // Work in the breakout's own orientation: the trade direction is up.
        val s = -zone.sign
        val closeO = s * now.bar.close
        if (closeO <= s * now.bar.open) {
            refusals += SnrRejection.NO_ACCEPTANCE
            return null
        }
        val stopO = -zone.near - config.stopBufferAtr * now.atr
        val setup = if (zone.role == SnrRole.SUPPORT) SnrSetup.SUPPORT_BREAKOUT else SnrSetup.RESISTANCE_BREAKOUT
        return propose(
            zone, visit, now, refusals, setup, SnrEntryStyle.ACCEPTANCE, zone.role.breakDirection, closeO, stopO, s,
            holds = false,
        )
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun propose(
        zone: ZoneTrack,
        visit: EncounterTrack,
        now: Moment,
        refusals: MutableList<SnrRejection>,
        setup: SnrSetup,
        style: SnrEntryStyle,
        direction: Direction,
        entryO: Double,
        stopO: Double,
        s: Double,
        holds: Boolean,
    ): Proposal? {
        val approach = visit.approach ?: now.approach(zone)
        val score = SnrEvidence.score(approach, visit.contact)
        val evidence = if (holds) score.net else 100 - score.net
        if (now.barsSinceGap < MIN_BARS_AFTER_GAP) refusals += SnrRejection.DATA_GAP
        if (evidence < config.minEvidence) refusals += SnrRejection.WEAK_EVIDENCE
        val higher = if (holds) approach.higherTrendAlignment else -approach.higherTrendAlignment
        if (config.requireHigherTimeframeAgreement && !(higher > 0.0)) {
            refusals += SnrRejection.HIGHER_TIMEFRAME_CONFLICT
        }
        val risk = entryO - stopO
        if (!risk.isFinite() || risk <= 0.0) {
            refusals += SnrRejection.INVALID_RISK
            return null
        }
        if (risk > config.maxStopAtr * now.atr) refusals += SnrRejection.STOP_TOO_WIDE

        val room = roomAhead(zone, direction, now)
        val wanted = config.targetRewardRisk * risk
        val reward = if (room.isNaN()) wanted else minOf(wanted, room - TARGET_CLEARANCE_ATR * now.atr)
        if (reward < config.minRewardRisk * risk) refusals += SnrRejection.NO_ROOM
        val targetO = entryO + reward
        val stop = s * stopO
        val target = s * targetO
        if (stop <= 0.0 || target <= 0.0) refusals += SnrRejection.INVALID_RISK
        if (refusals.isNotEmpty()) return null

        val stage = if (now.seq == visit.startSeq) SnrStage.CONTACT else SnrStage.POST_CONTACT
        val prediction = now.predict(zone, stage, score, visit.atr)
        return Proposal(
            visit = visit,
            rank = zone.originTimeframe.minutes,
            signal = SnrSignal(
                id = "${visit.id}|${setup.name}|${SnrEvidence.MODEL_VERSION}|$configVersion",
                symbol = symbol,
                provider = provider,
                timeframe = timeframe,
                zoneId = zone.id,
                encounterId = visit.id,
                setup = setup,
                style = style,
                direction = direction,
                timestamp = now.bar.timestamp,
                entry = now.bar.close,
                stopLoss = stop,
                takeProfit = target,
                atr = now.atr,
                evidence = evidence,
                prediction = prediction,
                zoneLower = zone.lower,
                zoneUpper = zone.upper,
                pattern = zone.pattern,
                originTimeframe = zone.originTimeframe,
                reasons = reasonsFor(zone, visit, style, score, holds),
                engineVersion = SNR_OMEGA_ENGINE_VERSION,
                modelVersion = SnrEvidence.MODEL_VERSION,
                configVersion = configVersion,
            ),
        )
    }

    /** The confirming close must beat the bars it is reacting to, not merely leave the band. */
    private fun respondsAbovePriorBars(zone: ZoneTrack, now: Moment): Boolean {
        val closeO = zone.sign * now.bar.close
        return (1..RESPONSE_BARS).all { back ->
            val k = now.seq - back
            closeO > (if (zone.sign > 0) now.bars.high(k) else -now.bars.low(k))
        }
    }

    /** Distance to the nearest zone in the way that is at least as significant as this one. */
    private fun roomAhead(zone: ZoneTrack, direction: Direction, now: Moment): Double {
        val price = now.bar.close
        val up = direction == Direction.BULLISH
        val blocking = if (up) SnrRole.RESISTANCE else SnrRole.SUPPORT
        var room = Double.NaN
        for (other in now.zones) {
            if (other === zone || other.role != blocking || !other.state.isTradable) continue
            if (other.originTimeframe.minutes < zone.originTimeframe.minutes) continue
            val beyond = if (up) other.upper >= price else other.lower <= price
            if (!beyond) continue
            val gap = max(0.0, if (up) other.lower - price else price - other.upper)
            if (room.isNaN() || gap < room) room = gap
        }
        return room
    }

    private fun anyZoneNear(now: Moment): Boolean = now.zones.any { zone ->
        zone.state.isTradable && abs(zone.sign * now.bar.close - zone.near) <= config.approachFarAtr * now.atr
    }

    private fun reasonsFor(
        zone: ZoneTrack,
        visit: EncounterTrack,
        style: SnrEntryStyle,
        score: SnrEvidence.Score,
        holds: Boolean,
    ): List<String> = buildList {
        add("${zone.originTimeframe.label} ${zone.pattern.label.lowercase()}, visit ${visit.ordinal}")
        add(
            when (style) {
                SnrEntryStyle.REJECTION -> "Closed back out of the zone and beyond the prior bars"
                SnrEntryStyle.SWEEP_RECLAIM -> "Swept the far edge and reclaimed it on a close"
                SnrEntryStyle.ACCEPTANCE -> "Accepted beyond the far edge on closed bars"
                SnrEntryStyle.RETEST -> "First retest of the broken level held"
            },
        )
        score.factors
            .filter { (it.push > 0.0) == holds && abs(it.push) * it.weight >= MIN_REASON_PUSH }
            .sortedByDescending { abs(it.push) * it.weight }
            .take(MAX_REASONS)
            .forEach { add(it.name) }
    }

    /**
     * Follow published signals to their exit: next-bar-open fill, stop before
     * target when one bar spans both, and a gap through the stop filled at the
     * worse open.
     */
    fun observe(bar: Candle, seq: Int) {
        val iterator = trades.iterator()
        while (iterator.hasNext()) {
            val trade = iterator.next()
            val signal = trade.signal
            val s = if (signal.direction == Direction.BULLISH) 1.0 else -1.0
            val open = s * bar.open
            val low = if (s > 0) bar.low else -bar.high
            val high = if (s > 0) bar.high else -bar.low
            val stop = s * signal.stopLoss
            val target = s * signal.takeProfit
            if (trade.fill.isNaN()) {
                trade.fill = bar.open
                trade.fillTimestamp = bar.timestamp
            }
            val held = seq - trade.seq
            val exit: Pair<SnrExit, Double>? = when {
                open <= stop -> SnrExit.STOP to open
                low <= stop -> SnrExit.STOP to stop
                open >= target -> SnrExit.TARGET to open
                high >= target -> SnrExit.TARGET to target
                held >= config.maxHoldBars -> SnrExit.TIMEOUT to s * bar.close
                else -> null
            }
            if (exit == null) {
                if (results.containsKey(signal.id)) {
                    results[signal.id] = SnrSignalResult(
                        signal.id, SnrExit.OPEN, trade.fillTimestamp, trade.fill, null, null, null, held,
                    )
                }
                continue
            }
            val r = (exit.second - s * trade.fill) / signal.risk
            when (exit.first) {
                SnrExit.TARGET -> targets++
                SnrExit.STOP -> stops++
                else -> timeouts++
            }
            grossR += r
            if (results.containsKey(signal.id)) {
                results[signal.id] = SnrSignalResult(
                    signal.id, exit.first, trade.fillTimestamp, trade.fill, bar.timestamp, s * exit.second, r, held,
                )
            }
            iterator.remove()
        }
    }

    private companion object {
        const val NEVER = Int.MIN_VALUE / 2
        const val MIN_BARS_AFTER_GAP = 3
        const val RESPONSE_BARS = 2
        const val TARGET_CLEARANCE_ATR = 0.10
        const val MIN_REASON_PUSH = 0.25
        const val MAX_REASONS = 4
    }
}
