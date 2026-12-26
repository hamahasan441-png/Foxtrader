package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.domain.model.Bias
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquidityLevel
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweep
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepSignal
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepBias
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepEntryType
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepOutcome
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the engine says about now, and what it says each signal did afterwards:
 * the status never passes an old arrow off as new, a waiting setup is reported
 * as waiting, and every outcome is read from later bars with doubts settled
 * against the trade.
 */
class LiquiditySweepLiveStateTest {

    private val engine = LiquiditySweepEngine(AnalyzeMarketStructureUseCase())

    private fun analyze(candles: List<Candle>, config: LiquiditySweepConfig = LiquiditySweepConfig()) =
        engine.analyze(LiquiditySweepFixtures.SYMBOL, Timeframe.M5, candles, config)

    // ------------------------------------------------------------------
    // The status is about the newest bar
    // ------------------------------------------------------------------

    @Test
    fun `a signal is entry ready only on the bar it confirms`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val signals = analyze(candles).signals
        assertTrue("fixture must produce signals", signals.size >= 3)

        signals.take(3).forEach { signal ->
            val onIt = analyze(candles.take(signal.entryIndex + 1))
            assertEquals(SweepState.ENTRY_READY, onIt.state)
            assertTrue(onIt.statusText, onIt.statusText.contains("confirmed on the last closed bar"))

            val nextNew = signals.any { it.entryIndex == signal.entryIndex + 1 }
            if (!nextNew && signal.entryIndex + 2 <= candles.size) {
                val after = analyze(candles.take(signal.entryIndex + 2))
                assertTrue("an arrow one bar old was still called entry ready", after.state != SweepState.ENTRY_READY)
                assertFalse("an old arrow was described as confirmed now", after.statusText.contains("confirmed"))
            }
        }
    }

    @Test
    fun `the setup behind a retest entry is reported as waiting on the bars before it`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val delayed = analyze(candles).signals.filter { it.entryIndex > it.sweep.reclaimIndex }
        assertTrue("fixture must produce retest entries", delayed.isNotEmpty())

        var checked = 0
        delayed.forEach { signal ->
            val before = analyze(candles.take(signal.sweep.reclaimIndex + 1))
            val pending = before.pending ?: return@forEach
            if (pending.sweep.sweepIndex != signal.sweep.sweepIndex) return@forEach
            checked++
            assertEquals(signal.direction, pending.direction)
            assertTrue("the setup expired before its own entry", pending.expiresAtIndex >= signal.entryIndex)
            assertTrue("a waiting setup was published as a signal", before.signals.none { it.entryIndex > signal.sweep.reclaimIndex })
            assertEquals(signal.stop, pending.invalidation, 1e-12)
            assertNotNull("a retest setup must say what price it waits for", pending.retestTrigger)
        }
        assertTrue("no waiting setup was observed", checked > 0)
    }

    @Test
    fun `a setup is never waiting once its window has passed`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 2)
        val config = LiquiditySweepConfig()
        listOf(1_500, 1_900, 2_300, 2_700, 3_000).forEach { cutoff ->
            val analysis = analyze(candles.take(cutoff), config)
            val pending = analysis.pending ?: return@forEach
            val last = cutoff - 1
            assertTrue("expired setup reported as waiting", pending.expiresAtIndex > last)
            assertTrue(
                "a setup whose stop traded is still waiting",
                ((pending.sweep.reclaimIndex + 1)..last).none {
                    if (pending.direction == Direction.BULLISH) {
                        candles[it].low <= pending.invalidation
                    } else {
                        candles[it].high >= pending.invalidation
                    }
                },
            )
            assertTrue(
                "a waiting setup must show in the state unless a signal confirmed on this bar",
                analysis.state == SweepState.WAIT_ENTRY || analysis.state == SweepState.ENTRY_READY,
            )
        }
    }

    @Test
    fun `reclaim mode never waits`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val config = LiquiditySweepConfig(entryMode = EntryMode.RECLAIM)
        listOf(1_500, 2_000, 2_500, 3_000).forEach { cutoff ->
            assertNull(analyze(candles.take(cutoff), config).pending)
        }
    }

    // ------------------------------------------------------------------
    // Outcomes
    // ------------------------------------------------------------------

    @Test
    fun `every signal has an outcome and the record adds them up`() {
        val analysis = analyze(LiquiditySweepFixtures.m5Walk(6_000, seed = 1))
        assertTrue(analysis.signals.isNotEmpty())
        analysis.signals.forEach { assertNotNull("signal without outcome", analysis.results[it.key]) }

        val results = analysis.results.values
        val record = analysis.record
        assertEquals(results.size, record.signals)
        assertEquals(results.count { it.outcome == SweepOutcome.TARGET }, record.targets)
        assertEquals(results.count { it.outcome == SweepOutcome.STOP }, record.stops)
        assertEquals(results.count { it.outcome == SweepOutcome.OPEN }, record.open)
        assertEquals(results.sumOf { it.r ?: 0.0 }, record.totalR, 1e-9)
        assertTrue("the fixture must finish some trades", record.resolved > 0)
        assertTrue(record.summary(), record.summary().contains("before costs"))
    }

    @Test
    fun `an outcome is a later fact that a shorter series agrees with`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 3)
        val full = analyze(candles)
        val finished = full.results.values.filter { it.exitIndex != null }.take(4)
        assertTrue(finished.isNotEmpty())

        finished.forEach { result ->
            val exit = result.exitIndex!!
            val atExit = analyze(candles.take(exit + 1))
            assertEquals(result.outcome, atExit.results[result.signalKey]?.outcome)
            val beforeExit = analyze(candles.take(exit))
            assertEquals(
                "the outcome was known before the bar that decided it",
                SweepOutcome.OPEN,
                beforeExit.results[result.signalKey]?.outcome,
            )
        }
    }

    @Test
    fun `a bar that reaches stop and target counts as the stop`() {
        val signal = bullishSignal(entry = 1.1000, stop = 1.0990, target = 1.1020)
        val candles = listOf(
            LiquiditySweepFixtures.bar(0, 1.0995, 1.1001, 1.0994, 1.1000),
            LiquiditySweepFixtures.bar(1, 1.1000, 1.1025, 1.0985, 1.1010),
        )
        val result = LiquiditySweepOutcomes.resolve(signal, candles)
        assertEquals(SweepOutcome.STOP, result.outcome)
        assertEquals(-1.0, result.r!!, 1e-9)
    }

    @Test
    fun `a gap through the stop fills at the open and a gap through the target is only credited the target`() {
        val signal = bullishSignal(entry = 1.1000, stop = 1.0990, target = 1.1020)
        val entryBar = LiquiditySweepFixtures.bar(0, 1.0995, 1.1001, 1.0994, 1.1000)

        val gapDown = LiquiditySweepOutcomes.resolve(
            signal,
            listOf(entryBar, LiquiditySweepFixtures.bar(1, 1.0980, 1.0985, 1.0975, 1.0982)),
        )
        assertEquals(SweepOutcome.STOP, gapDown.outcome)
        assertEquals(1.0980, gapDown.exitPrice!!, 1e-12)
        assertEquals(-2.0, gapDown.r!!, 1e-9)

        val gapUp = LiquiditySweepOutcomes.resolve(
            signal,
            listOf(entryBar, LiquiditySweepFixtures.bar(1, 1.1040, 1.1050, 1.1035, 1.1045)),
        )
        assertEquals(SweepOutcome.TARGET, gapUp.outcome)
        assertEquals(2.0, gapUp.r!!, 1e-9)
    }

    @Test
    fun `nothing is counted on the entry bar and an untouched trade stays open`() {
        val signal = bullishSignal(entry = 1.1000, stop = 1.0990, target = 1.1020)
        val candles = listOf(
            // The entry bar itself reached the target; its close is the entry, so it does not count.
            LiquiditySweepFixtures.bar(0, 1.0995, 1.1030, 1.0994, 1.1000),
            LiquiditySweepFixtures.bar(1, 1.1000, 1.1010, 1.0995, 1.1005),
        )
        val result = LiquiditySweepOutcomes.resolve(signal, candles)
        assertEquals(SweepOutcome.OPEN, result.outcome)
        assertNull(result.r)
        assertNull(result.exitIndex)
    }

    @Test
    fun `the record says so when nothing has finished`() {
        val record = LiquiditySweepOutcomes.record(emptyList())
        assertNull(record.winRate)
        assertNull(record.expectancyR)
        assertTrue(record.summary().startsWith("No finished trades"))
    }

    @Test
    fun `the record gives the median stop size so costs can be judged`() {
        // Stops of 0.10%, 0.20% and 0.40% of a 1.0 entry: the median is 0.20%.
        val signals = listOf(0.001, 0.002, 0.004).map { risk -> bullishSignal(1.0, 1.0 - risk, 1.0 + 3 * risk) }
        assertEquals(0.2, LiquiditySweepOutcomes.medianRiskPercent(signals)!!, 1e-9)
        assertEquals(0.15, LiquiditySweepOutcomes.medianRiskPercent(signals.take(2))!!, 1e-9)
        assertNull(LiquiditySweepOutcomes.medianRiskPercent(emptyList()))

        val record = com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepTrackRecord(
            signals = 3, targets = 1, stops = 1, open = 1, totalR = 2.0, medianRiskPercent = 0.2,
        )
        val summary = record.summary()
        assertTrue(summary, summary.contains("1 open"))
        assertTrue(summary, summary.endsWith("median stop 0.20% of price"))
    }

    @Test
    fun `the cost note says what a typical cost takes from each R`() {
        val note = com.foxtrader.app.feature.chart.presentation.costNote(0.2)!!
        assertTrue(note, note.contains("takes 0.50R"))
        assertNull(com.foxtrader.app.feature.chart.presentation.costNote(0.0))
        assertNull(com.foxtrader.app.feature.chart.presentation.costNote(Double.NaN))
    }

    @Test
    fun `the settling distance is reported`() {
        val analysis = analyze(LiquiditySweepFixtures.m5Walk(2_000, seed = 1))
        assertEquals(2 * LiquiditySweepConfig().maxLevelAgeBars, analysis.settledFromIndex)
        assertEquals(analysis.settledFromIndex, engine.settledFromIndex())
    }

    // ------------------------------------------------------------------

    private fun bullishSignal(entry: Double, stop: Double, target: Double): LiquiditySweepSignal {
        val level = LiquidityLevel(
            source = LevelSource.MTF_SWING,
            timeframe = Timeframe.M15,
            aboveMarket = false,
            price = 1.0995,
            knownFromIndex = 0,
            touches = 1,
        )
        val sweep = LiquiditySweep(
            level = level,
            direction = Direction.BULLISH,
            sweepIndex = 0,
            reclaimIndex = 0,
            extreme = 1.0991,
            reclaimClose = entry,
            timestamp = LiquiditySweepFixtures.START_TIME,
        )
        return LiquiditySweepSignal(
            symbol = LiquiditySweepFixtures.SYMBOL,
            executionTimeframe = Timeframe.M5,
            bias = SweepBias(Bias.BULLISH, Timeframe.H1, Timeframe.M15, 0, "test"),
            sweep = sweep,
            entryType = SweepEntryType.RECLAIM_CLOSE,
            entryIndex = 0,
            timestamp = LiquiditySweepFixtures.START_TIME,
            entry = entry,
            stop = stop,
            target = target,
            reasons = emptyList(),
        )
    }
}
