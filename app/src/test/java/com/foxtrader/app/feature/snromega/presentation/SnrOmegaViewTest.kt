package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrVisualMode
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrOmegaViewTest {
    private val session = SnrFixtures.session().also { s ->
        SnrFixtures.randomWalk(3_000, seed = 7).forEach(s::append)
    }
    private val analysis = session.analysis()
    private val config = SnrFixtures.chartOnly

    @Test
    fun `smart shows the few nearest zones that can still be traded`() {
        val zones = SnrOmegaView.zones(analysis, config.copy(visualMode = SnrVisualMode.SMART, maxVisibleZones = 3))
        assertTrue(zones.size in 1..3)
        assertTrue(zones.all { it.lifecycle.isTradable })
    }

    @Test
    fun `research also shows finished zones, and candidates stay out of pro`() {
        val research = SnrOmegaView.zones(analysis, config.copy(visualMode = SnrVisualMode.RESEARCH))
        assertTrue(research.any { it.lifecycle.isTerminal })
        val pro = SnrOmegaView.zones(analysis, config.copy(visualMode = SnrVisualMode.PRO))
        assertTrue(pro.none { it.lifecycle == SnrLifecycle.CANDIDATE || it.lifecycle.isTerminal })
    }

    @Test
    fun `the side switches hide one side only`() {
        val all = config.copy(visualMode = SnrVisualMode.RESEARCH)
        assertTrue(SnrOmegaView.zones(analysis, all.copy(showSupport = false)).all { it.role == SnrRole.RESISTANCE })
        assertTrue(SnrOmegaView.zones(analysis, all.copy(showResistance = false)).all { it.role == SnrRole.SUPPORT })
        assertTrue(SnrOmegaView.zones(analysis, all.copy(showFlips = false)).none { it.pattern.isFlip })
    }

    @Test
    fun `a tap selects only a zone that is drawn there`() {
        val zone = SnrOmegaView.zones(analysis, config).first()
        val known = SnrOmegaView.visibleFrom(zone)
        val list = listOf(zone)
        assertEquals(zone.id, SnrOmegaView.zoneAt(list, zone.mid, known, 0.0)?.id)
        assertNull("not known yet on that bar", SnrOmegaView.zoneAt(list, zone.mid, known - 1, 0.0))
        assertNull(SnrOmegaView.zoneAt(list, zone.upper + 0.5, known, 0.1))
        assertNotNull("the slack helps a finger", SnrOmegaView.zoneAt(list, zone.upper + 0.05, known, 0.1))
        assertNull(SnrOmegaView.zoneAt(emptyList(), zone.mid, known, 1.0))
    }

    @Test
    fun `the tally counts every signal once, losses included`() {
        val tally = SnrOmegaView.tally(analysis)
        assertEquals(analysis.signals.size, tally.finished + tally.open)
        assertTrue("the fixture has losing trades", tally.stops > 0)
        val sum = analysis.signals.mapNotNull { analysis.results[it.id] }.filter { it.exit != SnrExit.OPEN }.sumOf { it.grossR ?: 0.0 }
        assertEquals(sum, tally.grossR, 1e-9)
    }

    @Test
    fun `hiding zones never changes the results`() {
        val hidden = SnrOmegaConfig(showSupport = false, showResistance = false)
        assertTrue(SnrOmegaView.zones(analysis, hidden).isEmpty())
        assertTrue(SnrOmegaView.tally(analysis).finished > 0)
    }
}
