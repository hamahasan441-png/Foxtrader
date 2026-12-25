package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrVisualMode
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import kotlin.math.abs

/**
 * What of an analysis reaches the screen.
 *
 * Drawing and tapping use the same list, so a tap can only ever select a zone
 * the trader sees. Hiding here is a view choice: it changes no result, and
 * results of finished signals, losses included, are never filtered.
 */
object SnrOmegaView {
    private const val RESEARCH_ZONES = 60

    fun zones(analysis: SnrOmegaAnalysis, config: SnrOmegaConfig): List<SnrZone> {
        val cfg = config.sanitized()
        fun wanted(zone: SnrZone) = (cfg.showFlips || !zone.pattern.isFlip) &&
            if (zone.role == SnrRole.SUPPORT) cfg.showSupport else cfg.showResistance

        // The engine lists live zones nearest first.
        val live = analysis.zones.filter(::wanted)
        return when (cfg.visualMode) {
            SnrVisualMode.SMART -> live.filter { it.lifecycle.isTradable }.take(cfg.maxVisibleZones)
            SnrVisualMode.PRO ->
                live.filter { it.lifecycle != SnrLifecycle.CANDIDATE }.take(2 * cfg.maxVisibleZones)
            SnrVisualMode.RESEARCH ->
                (live + analysis.archivedZones.asReversed().filter(::wanted)).take(RESEARCH_ZONES)
        }
    }

    /**
     * The zone under a tap, or null.
     *
     * @param time open time of the candle under the finger.
     * @param tolerance extra price on both sides, so a thin zone can be hit.
     */
    fun zoneAt(zones: List<SnrZone>, price: Double, time: Long, tolerance: Double): SnrZone? = zones
        .filter { zone ->
            price in (zone.lower - tolerance)..(zone.upper + tolerance) && time >= visibleFrom(zone) &&
                (visibleUntil(zone)?.let { time <= it } ?: true)
        }
        .minWithOrNull(compareBy({ it.lifecycle.isTerminal }, { abs(price - it.mid) }))

    /** A zone is drawn from the bar on which it became known, not from the swing it came from. */
    fun visibleFrom(zone: SnrZone): Long = zone.confirmedTimestamp ?: zone.originTimestamp

    fun visibleUntil(zone: SnrZone): Long? = zone.updatedTimestamp.takeIf { zone.lifecycle.isTerminal }

    data class Tally(val targets: Int, val stops: Int, val timeouts: Int, val open: Int, val grossR: Double) {
        val finished: Int get() = targets + stops + timeouts
    }

    fun tally(analysis: SnrOmegaAnalysis): Tally {
        val exits = analysis.signals.map { analysis.results[it.id] }
        return Tally(
            targets = exits.count { it?.exit == SnrExit.TARGET },
            stops = exits.count { it?.exit == SnrExit.STOP },
            timeouts = exits.count { it?.exit == SnrExit.TIMEOUT },
            open = exits.count { it == null || it.exit == SnrExit.OPEN },
            grossR = exits.sumOf { it?.takeIf { r -> r.exit != SnrExit.OPEN }?.grossR ?: 0.0 },
        )
    }
}
