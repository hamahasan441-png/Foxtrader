package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrEvidenceStatus
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcome
import com.foxtrader.app.domain.usecase.snromega.model.SnrPattern
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrSnapshot
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import com.foxtrader.app.domain.model.Timeframe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SnrOmegaPredictionTest {

    /** Support at 96..97 with price stepping down to it from well outside. */
    private fun approach(stride: Double = 0.5) = SnrFixtures.withSupport().walk(104.0).walk(97.5, stride)

    @Test
    fun `each approach stage is recorded once, in order, before contact`() {
        val result = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3))
        val mine = result.snapshots.filter { it.zoneId == result.zones.first { z -> z.lower == 96.0 }.id }
        assertEquals(
            listOf(SnrStage.APPROACH_FAR, SnrStage.APPROACH_MID, SnrStage.APPROACH_NEAR, SnrStage.CONTACT),
            mine.map { it.stage },
        )
        assertTrue(mine.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp })
        assertEquals("one approach", 1, mine.map { it.episode }.distinct().size)
        for (snapshot in mine) {
            val distance = snapshot.approach.distanceAtr
            when (snapshot.stage) {
                SnrStage.APPROACH_FAR -> assertTrue(distance <= 3.0 && distance > 2.0)
                SnrStage.APPROACH_MID -> assertTrue(distance <= 2.0 && distance > 1.0)
                SnrStage.APPROACH_NEAR -> assertTrue(distance <= 1.0)
                else -> Unit
            }
        }
    }

    @Test
    fun `a bar that jumps stages is not credited with the ones it skipped`() {
        val tape = SnrFixtures.withSupport().walk(104.0).bar(104.0, 104.1, 97.7, 97.8)
        val stages = SnrFixtures.run(tape).snapshots.filter { it.zoneId.contains(":S:") }.map { it.stage }
        assertEquals(listOf(SnrStage.APPROACH_NEAR), stages)
    }

    @Test
    fun `pre-arrival snapshots carry no contact measurement and cannot be made to`() {
        val result = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3))
        val before = result.snapshots.first { it.stage == SnrStage.APPROACH_NEAR }
        val touch = result.snapshots.first { it.stage == SnrStage.CONTACT }
        assertNull(before.contact)
        assertNotNull(touch.contact)
        assertThrows(IllegalArgumentException::class.java) { before.copy(contact = touch.contact) }
    }

    @Test
    fun `a snapshot is the same whatever happens next`() {
        val shared = approach().candles
        val holds = SnrFixtures.Tape().apply { candles += shared }.bar(97.5, 97.7, 96.8, 97.3).walk(106.0)
        val fails = SnrFixtures.Tape().apply { candles += shared }.bar(97.5, 97.7, 96.8, 97.3).walk(88.0)
        val cutoff = shared.last().timestamp
        val a = SnrFixtures.run(holds).snapshots.filter { it.timestamp <= cutoff }
        val b = SnrFixtures.run(fails).snapshots.filter { it.timestamp <= cutoff }
        assertTrue(a.isNotEmpty())
        assertEquals(a, b)
    }

    @Test
    fun `without enough resolved encounters there is a score and no probability`() {
        val prediction = SnrFixtures.run(approach()).snapshots.last().prediction
        assertEquals(SnrEvidenceStatus.SCORE_ONLY, prediction.status)
        assertNull(prediction.probability)
    }

    @Test
    fun `holding resolves as reversal and failing as breakout`() {
        val held = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3).walk(100.0))
        assertEquals(setOf(SnrOutcome.REVERSAL), held.outcomes.filter { it.reached }.map { it.outcome }.toSet())
        val broke = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3).walk(93.0))
        assertEquals(setOf(SnrOutcome.BREAKOUT), broke.outcomes.filter { it.zoneId.contains(":S:") }.map { it.outcome }.toSet())
    }

    @Test
    fun `one bar spanning both barriers is ambiguous, not a win for either side`() {
        val result = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3).bar(97.3, 101.0, 92.0, 97.4))
        val outcomes = result.outcomes.filter { it.reached }
        assertTrue(outcomes.isNotEmpty())
        assertTrue(outcomes.all { it.outcome == SnrOutcome.UNRESOLVED && it.ambiguous })
    }

    @Test
    fun `neither barrier within the horizon is unresolved`() {
        val config = SnrFixtures.chartOnly.copy(outcomeHorizonBars = 5)
        val tape = approach().bar(97.5, 97.7, 96.8, 97.3)
        repeat(6) { tape.bar(97.3, 97.5, 97.0, 97.3) }
        val outcomes = SnrFixtures.run(tape, config).outcomes.filter { it.reached }
        assertTrue(outcomes.isNotEmpty())
        assertTrue(outcomes.all { it.outcome == SnrOutcome.UNRESOLVED && !it.ambiguous })
    }

    @Test
    fun `an approach that never arrives is recorded as not reached`() {
        val config = SnrFixtures.chartOnly.copy(reachHorizonBars = 4)
        val tape = SnrFixtures.withSupport().walk(104.0).walk(99.0, 0.5)
        repeat(6) { tape.bar(99.0, 99.3, 98.7, 99.0) }
        val missed = SnrFixtures.run(tape, config).outcomes.filter { it.zoneId.contains(":S:") && !it.reached }
        assertTrue(missed.isNotEmpty())
        assertTrue(missed.all { it.outcome == null })
    }

    @Test
    fun `chance is the position between the barriers`() {
        assertEquals(0.5, SnrCalibrationBook.chance(10.0, 5.0, 15.0), 1e-12)
        assertEquals(0.8, SnrCalibrationBook.chance(13.0, 5.0, 15.0), 1e-12)
        assertEquals("already failed", 0.0, SnrCalibrationBook.chance(1.0, 5.0, 15.0), 0.0)
        assertTrue(SnrCalibrationBook.chance(1.0, 5.0, 5.0).isNaN())
    }

    @Test
    fun `measured probabilities appear at the sample floor, add up to one and track frequency`() {
        val book = SnrCalibrationBook(minSamples = 60)
        repeat(59) { book.resolve(SnrStage.CONTACT, 0.6, null, SnrOutcome.REVERSAL) }
        assertNull(book.estimate(SnrStage.CONTACT, 0.6))
        // 1,000 encounters at chance 0.6 that hold 75% of the time and never stall.
        val seen = SnrCalibrationBook(minSamples = 60)
        repeat(1_000) {
            val outcome = if (it % 4 == 0) SnrOutcome.BREAKOUT else SnrOutcome.REVERSAL
            seen.resolve(SnrStage.CONTACT, 0.6, seen.estimate(SnrStage.CONTACT, 0.6), outcome)
        }
        val p = requireNotNull(seen.estimate(SnrStage.CONTACT, 0.6))
        assertEquals(1.0, p.breakout + p.reversal + p.unresolved, 1e-12)
        // lift = (750 - 600) / (1000 + 100)
        assertEquals(0.6 + 150.0 / 1_100.0, p.reversal, 1e-9)
        assertEquals(0.6, p.chanceReversal, 1e-12)
        assertTrue(p.reversalLow < p.reversal && p.reversal < p.reversalHigh)
        assertNull("contact already happened", p.reach)
        assertNull("other stages learn nothing from this", seen.estimate(SnrStage.APPROACH_NEAR, 0.6))
        val health = seen.health()
        assertEquals("only issued forecasts are scored", 940, health.resolved)
        assertTrue("beats chance where a real tendency exists", requireNotNull(health.skill) > 0.0)
    }

    @Test
    fun `on a driftless walk the engine reports that it knows nothing beyond chance`() {
        val config = SnrFixtures.chartOnly.copy(minProbabilitySamples = 60)
        val session = SnrFixtures.session(config)
        SnrFixtures.randomWalk(30_000, seed = 77, ticks = 60, bursts = false).forEach { session.append(it) }
        val health = session.analysis().calibration
        assertTrue("${health.resolved}", health.resolved > 3_000)
        assertTrue("skill ${health.skill}", abs(requireNotNull(health.skill)) < 0.005)
        assertTrue("calibration error ${health.calibrationError}", requireNotNull(health.calibrationError) < 0.03)
    }

    @Test
    fun `every measured probability is a distribution`() {
        val session = SnrFixtures.session()
        SnrFixtures.randomWalk(12_000, seed = 4).forEach { session.append(it) }
        val issued = session.analysis().snapshots.mapNotNull { s -> s.prediction.probability?.let { s to it } }
        assertTrue(issued.size > 500)
        for ((snapshot, p) in issued) {
            assertEquals(1.0, p.breakout + p.reversal + p.unresolved, 1e-9)
            assertTrue(listOf(p.breakout, p.reversal, p.unresolved, p.reversalLow, p.reversalHigh).all { it in 0.0..1.0 })
            assertEquals(snapshot.stage.isPreArrival, p.reach != null)
            assertTrue(p.samples >= 60)
        }
    }

    @Test
    fun `features stay finite wherever they are measurable`() {
        val session = SnrFixtures.session()
        SnrFixtures.randomWalk(6_000, seed = 12).forEach { session.append(it) }
        val mayBeMissing = setOf(
            "firstReactionAtr", "latestReactionAtr", "meanReactionAtr", "medianReactionAtr", "reactionDecay",
            "atrPercentile", "higherTrendAlignment", "opposingDistanceAtr", "restingSwingDistanceAtr", "tickVolumeRatio",
        )
        val getters = SnrApproachFeatures::class.java.declaredFields.filter { it.type == java.lang.Double.TYPE }
            .onEach { it.isAccessible = true }
        for (snapshot in session.analysis().snapshots) {
            for (field in getters) {
                val value = field.getDouble(snapshot.approach)
                assertFalse("${field.name} infinite", value.isInfinite())
                assertTrue("${field.name} missing", !value.isNaN() || field.name in mayBeMissing)
            }
        }
    }

    @Test
    fun `without provider volume the tick proxy is missing, not zero`() {
        assertTrue(SnrFixtures.run(approach()).snapshots.all { it.approach.tickVolumeRatio.isNaN() })
    }

    @Test
    fun `scores are bounded, deterministic and leave out what is missing`() {
        val snapshot: SnrSnapshot = SnrFixtures.run(approach().bar(97.5, 97.7, 96.8, 97.3)).snapshots.last()
        val a = SnrEvidence.score(snapshot.approach, snapshot.contact)
        val b = SnrEvidence.score(snapshot.approach, snapshot.contact)
        assertEquals(a.factors, b.factors)
        assertTrue(a.reversal in 0..100 && a.breakout in 0..100 && a.net in 0..100)
        assertTrue(a.factors.none { it.name == "Higher-timeframe trend" })
        assertTrue(a.factors.all { it.push in -1.0..1.0 })
    }

    @Test
    fun `reaction windows end where the next visit begins`() {
        val zone = ZoneTrack(
            id = "z", originTimeframe = Timeframe.H1, role = SnrRole.SUPPORT, pattern = SnrPattern.SWING_SUPPORT,
            lower = 96.0, upper = 97.0, originTimestamp = 0, atrAtCreation = 1.0, excursion = 2.0, bornSeq = 0,
            candidateDeadline = 0, maxAgeBars = 100, parentId = null, generation = 0,
        )
        val visit = EncounterTrack(zone, 1, 10, 0, 2.0, 1.0, null)
        visit.observeReaction(10, highO = 105.0, closeO = 98.0, windowBars = 20)
        visit.observeReaction(11, highO = 101.0, closeO = 100.0, windowBars = 20)
        assertNull(visit.reaction)
        visit.closeReaction()
        assertEquals("the contact bar's own high is not counted", (101.0 - 97.0) / 2.0, requireNotNull(visit.reaction), 1e-12)
        visit.observeReaction(12, highO = 120.0, closeO = 119.0, windowBars = 20)
        assertEquals(listOf(2.0), zone.reactions)
    }

}
