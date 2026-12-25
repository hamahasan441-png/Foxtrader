package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrHistoryWindowTest {
    private val week = 7 * 86_400_000L
    private fun m5(from: Long, count: Int) = List(count) { Candle(from + it * SnrFixtures.M5, 1.0, 2.0, 0.5, 1.5, 0.0) }

    @Test
    fun `the start is the same Monday for every bar of a week`() {
        val monday = SnrHistoryWindow.startFor(SnrFixtures.START, Timeframe.M5)
        assertEquals(SnrFixtures.START - 8 * week, monday)
        assertEquals(monday, SnrHistoryWindow.startFor(SnrFixtures.START + week - 1, Timeframe.M5))
        assertEquals(monday + week, SnrHistoryWindow.startFor(SnrFixtures.START + week, Timeframe.M5))
    }

    @Test
    fun `a short download starts at a whole week, then at a whole day`() {
        val sunday = SnrFixtures.START - 3 * 3_600_000L
        assertEquals(SnrFixtures.START, SnrHistoryWindow.align(m5(sunday, 1_500), Timeframe.M5).first().timestamp)
        val tuesday = SnrFixtures.START + 30 * 3_600_000L
        assertEquals(
            SnrFixtures.START + 2 * 86_400_000L,
            SnrHistoryWindow.align(m5(tuesday, 700), Timeframe.M5).first().timestamp,
        )
        assertEquals("nothing left to align", 100, SnrHistoryWindow.align(m5(tuesday, 100), Timeframe.M5).size)
    }

    @Test
    fun `new bars never move the start inside a week`() {
        // Opens two hours after midnight, as a market that is closed on Sunday night does.
        var bars = m5(SnrFixtures.START + 2 * 3_600_000L, 1_200)
        val start = bars.first().timestamp
        repeat(5) {
            bars = SnrHistoryWindow.roll(
                SnrHistoryWindow.extend(bars, m5(bars.last().timestamp, 10)).candles, Timeframe.M5,
            )
        }
        assertEquals(start, bars.first().timestamp)
        assertEquals(1_245, bars.size)
    }

    @Test
    fun `an analysed bar is kept even when the feed restates it`() {
        val history = m5(SnrFixtures.START, 10)
        val restated = history.takeLast(3).map { it.copy(high = 99.0) } + m5(history.last().timestamp + SnrFixtures.M5, 1)
        val merged = SnrHistoryWindow.extend(history, restated)
        assertEquals(11, merged.candles.size)
        assertEquals(history, merged.candles.take(10))
    }

    @Test
    fun `missing bars are reported instead of joined`() {
        val history = m5(SnrFixtures.START, 10)
        val later = m5(history.last().timestamp + 2 * SnrFixtures.M5, 5)
        val result = SnrHistoryWindow.extend(history, later)
        assertTrue(result.gap)
        assertSame(history, result.candles)
    }

    @Test
    fun `an unchanged series is returned as the same object`() {
        val history = m5(SnrFixtures.START, 10)
        assertSame(history, SnrHistoryWindow.extend(history, history.takeLast(4)).candles)
    }

    @Test
    fun `replay sees history up to its clock and nothing after it`() {
        val history = m5(SnrFixtures.START, 1_000)
        val visible = history.subList(700, 800)
        assertEquals(history.take(800), SnrHistoryWindow.replay(history, visible))
        val older = m5(SnrFixtures.START - week, 50)
        assertEquals("outside the window: only what replay shows", older, SnrHistoryWindow.replay(history, older))
    }
}
