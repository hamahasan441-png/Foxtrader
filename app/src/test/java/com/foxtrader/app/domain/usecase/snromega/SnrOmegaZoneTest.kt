package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounterResult
import com.foxtrader.app.domain.usecase.snromega.model.SnrInvalidation
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrPattern
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrOmegaZoneTest {

    private val swingTime = SnrFixtures.START + (SnrFixtures.WARM_UP + 2) * SnrFixtures.M5
    private val supportId = "TEST:XAUUSD:M5:M5:S:$swingTime:g0"
    private val flippedId = "TEST:XAUUSD:M5:M5:R:$swingTime:g1"

    private fun SnrOmegaAnalysis.zone(id: String): SnrZone? = (zones + archivedZones).firstOrNull { it.id == id }
    private fun SnrOmegaAnalysis.support(): SnrZone = requireNotNull(zone(supportId)) { "support zone missing" }

    @Test
    fun `support is the band between the wick and the body of the swing candle`() {
        val zone = SnrFixtures.run(SnrFixtures.withSupport()).support()
        assertEquals(SnrRole.SUPPORT, zone.role)
        assertEquals(SnrPattern.SWING_SUPPORT, zone.pattern)
        assertEquals(96.0, zone.lower, 1e-9)
        assertEquals(97.0, zone.upper, 1e-9)
    }

    @Test
    fun `resistance is the mirror image`() {
        val tape = SnrFixtures.tape()
            .bar(100.0, 101.1, 99.9, 101.0).bar(101.0, 102.1, 100.9, 102.0).bar(102.0, 104.0, 101.9, 103.0)
            .bar(103.0, 103.1, 101.4, 101.5).bar(101.5, 101.6, 99.9, 100.0)
        val zone = SnrFixtures.run(tape).zones.single { it.confirmedTimestamp != null }
        assertEquals(SnrPattern.SWING_RESISTANCE, zone.pattern)
        assertEquals(103.0, zone.lower, 1e-9)
        assertEquals(104.0, zone.upper, 1e-9)
    }

    @Test
    fun `a zone does not exist before the bar that confirms its swing`() {
        val tape = SnrFixtures.withSupport()
        val session = SnrFixtures.session()
        tape.candles.dropLast(1).forEach { session.append(it) }
        assertTrue(session.analysis().zones.none { it.id == supportId })
        session.append(tape.candles.last())
        val zone = session.analysis().support()
        assertEquals(swingTime, zone.originTimestamp)
        assertEquals(tape.candles.last().timestamp, zone.confirmedTimestamp)
        assertEquals(SnrLifecycle.CONFIRMED, zone.lifecycle)
    }

    @Test
    fun `without displacement the swing stays a candidate and is dropped`() {
        val tape = SnrFixtures.tape()
            .bar(100.0, 100.1, 98.9, 99.0).bar(99.0, 99.1, 97.9, 98.0).bar(98.0, 98.1, 96.0, 97.0)
            .bar(97.0, 97.4, 96.9, 97.2).bar(97.2, 97.5, 96.9, 97.2)
        val waiting = SnrFixtures.run(tape).support()
        assertEquals(SnrLifecycle.CANDIDATE, waiting.lifecycle)
        assertNull(waiting.confirmedTimestamp)
        repeat(13) { tape.bar(97.2, 97.5, 96.9, 97.2) }
        assertNull(SnrFixtures.run(tape).zone(supportId))
    }

    @Test
    fun `untouched is fresh, and staying in contact is one encounter however long it lasts`() {
        val tape = SnrFixtures.withSupport().bar(100.0, 100.3, 99.8, 100.1)
        assertEquals(SnrLifecycle.FRESH, SnrFixtures.run(tape).support().lifecycle)

        tape.walk(97.5)
        repeat(4) { tape.bar(97.5, 97.7, 96.8, 97.3).bar(97.3, 97.6, 97.1, 97.5) }
        val zone = SnrFixtures.run(tape).support()
        assertEquals(1, zone.encounterCount)
        assertTrue("every touching bar is still counted", zone.touchCount >= 4)
    }

    @Test
    fun `a second encounter needs a real departure in between`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.7, 96.8, 97.4)
        // 0.4 above the zone is not a departure; ATR is close to 1.
        tape.bar(97.4, 97.6, 97.2, 97.4).bar(97.4, 97.6, 96.8, 97.4)
        assertEquals(1, SnrFixtures.run(tape).support().encounterCount)

        tape.walk(100.0).walk(97.5).bar(97.5, 97.7, 96.8, 97.4)
        assertEquals(2, SnrFixtures.run(tape).support().encounterCount)
    }

    @Test
    fun `a wick through the far edge is a sweep and never a break`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 93.0, 97.4)
        val result = SnrFixtures.run(tape)
        assertEquals(SnrLifecycle.CRITICAL, result.support().lifecycle)
        val visit = result.encounters.single { it.zoneId == supportId }
        assertTrue(visit.swept)
        assertTrue(visit.reclaimed)
        assertEquals(SnrEncounterResult.ONGOING, visit.result)
    }

    @Test
    fun `one modest close beyond is pending, and closing back inside undoes it`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 95.5, 95.6)
        assertEquals(SnrLifecycle.BREAK_PENDING, SnrFixtures.run(tape).support().lifecycle)
        tape.bar(95.6, 96.9, 95.5, 96.8)
        val zone = SnrFixtures.run(tape).support()
        assertTrue(zone.lifecycle.isTradable)
        assertFalse(zone.lifecycle == SnrLifecycle.BREAK_PENDING)
    }

    @Test
    fun `a close inside the buffer changes nothing either way`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 95.5, 95.6).bar(95.6, 96.0, 95.5, 95.98)
        assertEquals(SnrLifecycle.BREAK_PENDING, SnrFixtures.run(tape).support().lifecycle)
    }

    @Test
    fun `two accepted closes break the zone and moving on flips it into a new one`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 95.5, 95.6).bar(95.6, 95.8, 95.4, 95.5)
        val broken = SnrFixtures.run(tape).support()
        assertEquals(SnrLifecycle.BROKEN, broken.lifecycle)
        assertEquals(SnrInvalidation.ACCEPTED_BREAK, broken.invalidation)

        tape.bar(95.5, 95.6, 94.0, 94.1)
        val result = SnrFixtures.run(tape)
        assertEquals(SnrLifecycle.INVERTED, result.support().lifecycle)
        val flipped = requireNotNull(result.zone(flippedId))
        assertEquals(SnrPattern.SUPPORT_TURNED_RESISTANCE, flipped.pattern)
        assertEquals(supportId, flipped.parentId)
        assertEquals("same band, opposite role", 96.0 to 97.0, flipped.lower to flipped.upper)
        assertEquals("usable only from now", tape.candles.last().timestamp, flipped.confirmedTimestamp)
    }

    @Test
    fun `one decisive close is acceptance on its own`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 93.9, 94.0)
        assertEquals(SnrLifecycle.INVERTED, SnrFixtures.run(tape).support().lifecycle)
    }

    @Test
    fun `a break reclaimed before any departure does not create a flipped zone`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 95.5, 95.6).bar(95.6, 95.8, 95.4, 95.5)
            .bar(95.5, 98.0, 95.4, 97.9)
        val result = SnrFixtures.run(tape)
        assertEquals(SnrInvalidation.BREAK_RECLAIMED, result.support().invalidation)
        assertNull(result.zone(flippedId))
    }

    @Test
    fun `an overlapping newcomer neither duplicates nor moves the zone already drawn`() {
        val tape = SnrFixtures.withSupport().walk(98.5).bar(98.5, 98.6, 96.3, 97.2)
            .bar(97.2, 98.8, 97.1, 98.7).bar(98.7, 100.2, 98.6, 100.1)
        val result = SnrFixtures.run(tape)
        val supports = result.zones.filter { it.role == SnrRole.SUPPORT }
        assertEquals(listOf(supportId), supports.map { it.id })
        assertEquals(96.0 to 97.0, supports.single().lower to supports.single().upper)
    }

    @Test
    fun `reactions are measured in atr and only once their window has closed`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 96.8, 97.4).walk(100.0)
        assertTrue(SnrFixtures.run(tape).support().reactionsAtr.isEmpty())
        tape.flat(4)
        val result = SnrFixtures.run(tape)
        val reaction = result.support().reactionsAtr.single()
        val visit = result.encounters.single { it.zoneId == supportId }
        assertEquals(reaction, requireNotNull(visit.reactionAtr), 0.0)
        // Best high after contact is 100.5 and the near edge is 97. The 14 true ranges at
        // contact are 5 x 1.0, 1.2, 1.2, 2.1, 1.7, 1.7, 1.2, 1.2, 0.7, 0.8 = 16.8, so ATR is 1.2.
        assertEquals(3.5 / 1.2, reaction, 1e-9)
    }

    @Test
    fun `weaker reactions weaken the zone`() {
        val tape = SnrFixtures.withSupport()
            .walk(97.5).bar(97.5, 97.6, 96.8, 97.4).walk(103.0).flat(8, 103.0)
            .walk(97.5).bar(97.5, 97.6, 96.8, 97.4).walk(98.5).flat(8, 98.5)
        val zone = SnrFixtures.run(tape).support()
        assertEquals(2, zone.reactionsAtr.size)
        assertEquals(SnrLifecycle.WEAKENING, zone.lifecycle)
    }

    @Test
    fun `every recorded transition is a permitted one`() {
        val result = SnrFixtures.session(SnrFixtures.chartOnly).also { s ->
            SnrFixtures.randomWalk(6_000, seed = 21).forEach { s.append(it) }
        }.analysis()
        val zones = result.zones + result.archivedZones
        assertTrue(zones.size > 100)
        for (zone in zones) {
            for (step in zone.transitions) assertTrue("$step", step.to in step.from.allowedNext)
            zone.transitions.zipWithNext { a, b ->
                assertEquals(a.to, b.from)
                assertTrue(a.timestamp <= b.timestamp)
            }
            assertTrue(zone.lower < zone.upper)
            zone.confirmedTimestamp?.let { assertTrue("confirmed after its origin", it > zone.originTimestamp) }
        }
        assertEquals("ids are unique", zones.size, zones.map { it.id }.distinct().size)
        assertNotNull(zones.firstOrNull { it.lifecycle == SnrLifecycle.INVERTED })
    }

    @Test
    fun `terminal states lead nowhere and broken zones are not tradable`() {
        assertTrue(SnrLifecycle.entries.filter { it.isTerminal }.all { it.allowedNext.isEmpty() })
        assertFalse(SnrLifecycle.BROKEN.isTradable)
        assertFalse(SnrLifecycle.CANDIDATE.isTradable)
    }

    @Test
    fun `textbook patterns without a source are declared missing, not imitated`() {
        assertTrue(SnrzRulebook.missing.map { it.name }.containsAll(listOf("PO2", "PO2 Inversion", "SRR", "RSS", "GAP")))
        assertTrue(SnrzRulebook.entries.all { it.sourcePage == null })
        val shipped = SnrPattern.entries.map { it.name }
        assertTrue(shipped.none { it in setOf("PO2", "SRR", "RSS", "SBR", "RBS", "GAP") })
    }
}
