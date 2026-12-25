package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.mtf.MultiTimeframeSeries
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrOmegaSeriesTest {

    @Test
    fun `atr is unknown until the period has filled and is the plain mean of true ranges`() {
        val window = BarWindow(20, 3)
        window.add(Candle(0, 10.0, 11.0, 9.0, 10.0, 0.0))
        window.add(Candle(1, 10.0, 12.0, 10.0, 11.0, 0.0)) // 2
        window.add(Candle(2, 11.0, 12.0, 11.0, 12.0, 0.0)) // 1
        assertTrue(window.atr(2).isNaN())
        window.add(Candle(3, 15.0, 15.5, 15.0, 15.0, 0.0)) // gap: 15.5 - 12 = 3.5
        assertEquals((2.0 + 1.0 + 3.5) / 3.0, window.atr(3), 1e-12)
    }

    @Test
    fun `atr does not depend on how much history was loaded before the window`() {
        val bars = SnrFixtures.randomWalk(400, seed = 3)
        val full = BarWindow(60, 14).also { w -> bars.forEach(w::add) }
        val late = BarWindow(60, 14).also { w -> bars.drop(300).forEach(w::add) }
        assertEquals(full.atr(399), late.atr(99), 0.0)
    }

    @Test
    fun `swings match the app's market structure rule and appear only when confirmed`() {
        val bars = SnrFixtures.randomWalk(600, seed = 5)
        val expected = AnalyzeMarketStructureUseCase()(bars, 3, 3)
        val window = BarWindow(40, 14)
        val scanner = PivotScanner(3, 3)
        val highs = ArrayList<Long>()
        val lows = ArrayList<Long>()
        bars.forEachIndexed { i, bar ->
            window.add(bar)
            for (pivot in scanner.scan(window)) {
                assertEquals("known exactly three bars after the swing", bars[i - 3].timestamp, pivot.originTimestamp)
                if (pivot.role == SnrRole.RESISTANCE) highs += pivot.originTimestamp else lows += pivot.originTimestamp
            }
        }
        val warm = bars[14 - 3].timestamp
        assertEquals(expected.swingHighs.map { it.timestamp }.filter { it >= warm }, highs)
        assertEquals(expected.swingLows.map { it.timestamp }.filter { it >= warm }, lows)
        assertTrue(highs.size > 20 && lows.size > 20)
    }

    @Test
    fun `higher timeframe bars close on the same execution bar as the shared contract`() {
        // Every seventh bar missing: sparse data is where bucket logic goes wrong.
        val bars = SnrFixtures.randomWalk(1_500, seed = 8).filterIndexed { i, _ -> i == 0 || i % 7 != 3 }
        val shared = MultiTimeframeSeries.from(bars, Timeframe.M5, Timeframe.H1)
        val mine = HigherTimeframe(Timeframe.H1, 5, 2, 2, 5)
        var seen = 0
        bars.forEachIndexed { i, bar ->
            mine.onBar(bar)
            assertEquals("bar $i", shared.countClosedAt(i), mine.window.count)
            if (mine.window.count > seen) {
                seen = mine.window.count
                val expected = shared.candles[seen - 1]
                assertEquals(expected.timestamp, mine.window.ts(seen - 1))
                assertEquals(expected.high, mine.window.high(seen - 1), 0.0)
                assertEquals(expected.low, mine.window.low(seen - 1), 0.0)
                assertEquals(expected.close, mine.window.close(seen - 1), 0.0)
            }
        }
        assertTrue(seen > 100)
    }

    @Test
    fun `a higher timeframe bucket joined part way through is discarded`() {
        val bars = SnrFixtures.randomWalk(100, seed = 9).drop(5)
        val series = HigherTimeframe(Timeframe.H1, 5, 2, 2, 5)
        bars.forEach { series.onBar(it) }
        assertEquals(SnrFixtures.START + 3_600_000L, series.window.ts(0))
    }

    @Test
    fun `numerics never return a non-finite value where one was not asked for`() {
        assertEquals(0.0, SnrMath.ratio(1.0, 0.0), 0.0)
        assertEquals(7.0, SnrMath.ratio(Double.NaN, 1.0, 7.0), 0.0)
        assertEquals(0.0, SnrMath.ratio(Double.POSITIVE_INFINITY, 1.0), 0.0)
        assertEquals(0.0, SnrMath.unit(Double.NaN), 0.0)
        assertEquals(0.0, SnrMath.slope(doubleArrayOf(5.0)), 0.0)
        assertEquals(2.0, SnrMath.slope(doubleArrayOf(1.0, 3.0, 5.0, 7.0)), 1e-12)
        assertTrue(SnrMath.reactionDecay(listOf(2.0)).isNaN())
        assertEquals(0.75, SnrMath.reactionDecay(listOf(4.0, 2.0, 1.0)), 1e-12)
        assertEquals(-1.0, SnrMath.reactionDecay(listOf(0.0, 9.0)), 1e-12)
        assertEquals(0.0 to 1.0, SnrMath.wilson(0.5, 0.0))
    }
}
