package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.usecase.snromega.model.SnrEntryStyle
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrOmegaSignalTest {

    /** The rally to 104 first, so its turn leaves room above the zone. */
    private fun touched() = SnrFixtures.withSupport().walk(104.0).walk(97.5).bar(97.5, 97.6, 96.8, 97.4)

    /** Closes above the last two highs, back out of the zone. */
    private fun rejected() = touched().bar(97.4, 98.9, 97.3, 98.8)

    private fun broken() = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 93.9, 94.0)

    @Test
    fun `support that holds is a buy with its stop beyond the zone`() {
        val tape = rejected()
        val signal = SnrFixtures.run(tape).signals.single()
        assertEquals(SnrSetup.SUPPORT_REVERSAL, signal.setup)
        assertEquals(SnrEntryStyle.REJECTION, signal.style)
        assertEquals(Direction.BULLISH, signal.direction)
        assertEquals(tape.candles.last().timestamp, signal.timestamp)
        assertEquals(98.8, signal.entry, 1e-9)
        assertEquals("quarter ATR under the zone", 96.0 - 0.25 * signal.atr, signal.stopLoss, 1e-9)
        assertEquals(1.0, signal.rewardRisk, 1e-9)
    }

    @Test
    fun `resistance that holds is the mirrored sell`() {
        val buy = SnrFixtures.run(rejected()).signals.single()
        val sell = SnrFixtures.run(rejected().mirrored()).signals.single()
        assertEquals(SnrSetup.RESISTANCE_REVERSAL, sell.setup)
        assertEquals(Direction.BEARISH, sell.direction)
        assertEquals(200.0 - buy.stopLoss, sell.stopLoss, 1e-9)
        assertEquals(200.0 - buy.takeProfit, sell.takeProfit, 1e-9)
        assertEquals(buy.evidence, sell.evidence)
    }

    @Test
    fun `touching or approaching a zone is never a signal by itself`() {
        assertTrue(SnrFixtures.run(SnrFixtures.withSupport().walk(97.5)).signals.isEmpty())
        val result = SnrFixtures.run(touched())
        assertTrue(result.signals.isEmpty())
        assertTrue(SnrRejection.NO_REJECTION in result.waitReasons)
    }

    @Test
    fun `leaving the zone without beating the prior bars waits`() {
        val result = SnrFixtures.run(touched().bar(97.4, 97.95, 97.3, 97.9))
        assertTrue(result.signals.isEmpty())
        assertTrue(SnrRejection.NO_STRUCTURE_RESPONSE in result.waitReasons)
    }

    @Test
    fun `a sweep reclaimed on a close is labelled as one and stops beyond the wick`() {
        val tape = SnrFixtures.withSupport().walk(104.0).walk(97.5).bar(97.5, 97.6, 95.0, 97.4).bar(97.4, 98.9, 97.3, 98.8)
        val signal = SnrFixtures.run(tape).signals.single()
        assertEquals(SnrEntryStyle.SWEEP_RECLAIM, signal.style)
        assertEquals(95.0 - 0.25 * signal.atr, signal.stopLoss, 1e-9)
    }

    @Test
    fun `a wick beyond the zone is not a breakout signal`() {
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 93.0, 97.0)
        assertTrue(SnrFixtures.run(tape).signals.none { it.setup == SnrSetup.SUPPORT_BREAKOUT })
    }

    @Test
    fun `accepted breaks trade in the direction of the break`() {
        val sell = SnrFixtures.run(broken()).signals.single()
        assertEquals(SnrSetup.SUPPORT_BREAKOUT, sell.setup)
        assertEquals(SnrEntryStyle.ACCEPTANCE, sell.style)
        assertEquals(Direction.BEARISH, sell.direction)
        assertTrue(sell.stopLoss > 97.0)
        val buy = SnrFixtures.run(broken().mirrored()).signals.single()
        assertEquals(SnrSetup.RESISTANCE_BREAKOUT, buy.setup)
        assertEquals(Direction.BULLISH, buy.direction)
    }

    @Test
    fun `the shipped default waits for the retest instead of chasing the break`() {
        val config = SnrFixtures.chartOnly.copy(breakoutEntry = SnrBreakoutEntry.RETEST)
        assertTrue(SnrFixtures.run(broken(), config).signals.isEmpty())

        val tape = broken().bar(94.0, 94.1, 93.0, 93.1).bar(93.1, 94.6, 93.0, 94.5).bar(94.5, 96.4, 94.4, 95.6)
            .bar(95.6, 95.7, 92.6, 92.7)
        val signal = SnrFixtures.run(tape, config).signals.single()
        assertEquals(SnrSetup.SUPPORT_BREAKOUT, signal.setup)
        assertEquals(SnrEntryStyle.RETEST, signal.style)
        assertEquals(Direction.BEARISH, signal.direction)
    }

    @Test
    fun `one encounter publishes once however long it goes on`() {
        val config = SnrFixtures.chartOnly.copy(signalSpacingBars = 0, departureAtr = 5.0)
        val tape = SnrFixtures.withSupport().walk(103.6).walk(97.5).bar(97.5, 97.6, 96.8, 97.4)
            .bar(97.4, 98.9, 97.3, 98.8).bar(98.8, 99.4, 98.7, 99.3).bar(99.3, 99.9, 99.2, 99.8)
        val result = SnrFixtures.run(tape, config)
        assertEquals(1, result.signals.size)
        assertTrue(SnrRejection.DUPLICATE in result.waitReasons)
    }

    @Test
    fun `evidence below the floor waits and says so`() {
        val result = SnrFixtures.run(rejected(), SnrFixtures.chartOnly.copy(minEvidence = 95))
        assertTrue(result.signals.isEmpty())
        assertTrue(SnrRejection.WEAK_EVIDENCE in result.waitReasons)
    }

    @Test
    fun `a stop wider than allowed waits`() {
        val result = SnrFixtures.run(rejected(), SnrFixtures.chartOnly.copy(maxStopAtr = 1.0))
        assertTrue(SnrRejection.STOP_TOO_WIDE in result.waitReasons)
    }

    @Test
    fun `an opposing zone in the way of the target waits`() {
        // Price turned at 100.1 on the way down, which leaves too little room for a buy from 98.8.
        val tape = SnrFixtures.withSupport().walk(97.5).bar(97.5, 97.6, 96.8, 97.4).bar(97.4, 98.9, 97.3, 98.8)
        val result = SnrFixtures.run(tape)
        assertTrue(result.signals.isEmpty())
        assertTrue("${result.waitReasons}", SnrRejection.NO_ROOM in result.waitReasons)
    }

    @Test
    fun `right after a hole in the data nothing is published`() {
        val before = touched().candles
        val session = SnrFixtures.session()
        before.forEach { session.append(it) }
        val bar = rejected().candles.last()
        session.append(bar.copy(timestamp = bar.timestamp + 5 * SnrFixtures.M5))
        val result = session.analysis()
        assertTrue(result.signals.isEmpty())
        assertTrue(SnrRejection.DATA_GAP in result.waitReasons)
    }

    @Test
    fun `results fill at the next open and take the stop first when a bar spans both`() {
        val signal = SnrFixtures.run(rejected()).signals.single()
        assertEquals(SnrExit.OPEN, SnrFixtures.run(rejected()).results.getValue(signal.id).exit)
        assertNull(SnrFixtures.run(rejected()).results.getValue(signal.id).fillPrice)

        val both = SnrFixtures.run(rejected().bar(99.0, 110.0, 90.0, 99.0)).results.getValue(signal.id)
        assertEquals(SnrExit.STOP, both.exit)
        assertEquals(99.0, requireNotNull(both.fillPrice), 0.0)
        assertEquals(signal.stopLoss, requireNotNull(both.exitPrice), 1e-9)
        assertEquals((signal.stopLoss - 99.0) / signal.risk, requireNotNull(both.grossR), 1e-9)

        val gapped = SnrFixtures.run(rejected().bar(90.0, 91.0, 89.0, 90.0)).results.getValue(signal.id)
        assertEquals("a gap fills at the worse price", 90.0, requireNotNull(gapped.exitPrice), 0.0)
        val won = SnrFixtures.run(rejected().bar(98.8, 110.0, 98.7, 109.0)).results.getValue(signal.id)
        assertEquals(SnrExit.TARGET, won.exit)
    }

    @Test
    fun `losing signals stay in the record`() {
        val session = SnrFixtures.session()
        SnrFixtures.randomWalk(15_000, seed = 33).forEach { session.append(it) }
        val result = session.analysis()
        assertTrue(result.stats.signals > 50)
        assertEquals(result.stats.signals, result.signals.size)
        assertEquals(result.stats.stops, result.results.values.count { it.exit == SnrExit.STOP })
        assertTrue(result.stats.stops > 0)
    }

    @Test
    fun `identity, spacing and geometry hold for every signal`() {
        val config = SnrFixtures.chartOnly
        val session = SnrFixtures.session(config)
        val bars = SnrFixtures.randomWalk(15_000, seed = 34)
        bars.forEach { session.append(it) }
        val result = session.analysis()
        assertEquals(result.signals.size, result.signals.map { it.id }.distinct().size)
        assertEquals(result.signals.size, result.signals.map { it.encounterId }.distinct().size)
        val index = bars.withIndex().associate { it.value.timestamp to it.index }
        for (side in result.signals.groupBy { it.direction }.values) {
            side.zipWithNext { a, b ->
                assertTrue(index.getValue(b.timestamp) - index.getValue(a.timestamp) > config.signalSpacingBars)
            }
        }
        for (s in result.signals) {
            val up = s.direction == Direction.BULLISH
            assertTrue(if (up) s.stopLoss < s.entry && s.takeProfit > s.entry else s.stopLoss > s.entry && s.takeProfit < s.entry)
            assertTrue(s.rewardRisk >= config.minRewardRisk - 1e-9)
            assertTrue(s.risk <= config.maxStopAtr * s.atr + 1e-9)
        }
    }
}
