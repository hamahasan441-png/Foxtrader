package com.foxtrader.app.data.local

import com.foxtrader.app.data.local.entity.CandleEntity
import com.foxtrader.app.domain.model.CandleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LiveCandleMergeTest {

    private fun row(
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        volume: Double = 10.0,
        timestamp: Long = 60_000L,
        source: CandleSource = CandleSource.LIVE,
    ) = CandleEntity("EURUSD", "1m", timestamp, open, high, low, close, volume, source.name)

    @Test
    fun `first tick of a session keeps the REST bar open and extremes`() {
        val rest = row(open = 1.1000, high = 1.1030, low = 1.0990, close = 1.1020, volume = 120.0)
        // Tick-built bucket that started mid-bar at the first observed tick.
        val tick = row(open = 1.1021, high = 1.1022, low = 1.1018, close = 1.1019, volume = 3.0)

        val merged = mergeLiveCandle(rest, tick)

        assertEquals(1.1000, merged.open, 0.0)
        assertEquals(1.1030, merged.high, 0.0)
        assertEquals(1.0990, merged.low, 0.0)
        assertEquals(1.1019, merged.close, 0.0)
        assertEquals(120.0, merged.volume, 0.0)
    }

    @Test
    fun `a new extreme from the tick widens the bar`() {
        val stored = row(open = 1.1000, high = 1.1010, low = 1.0995, close = 1.1005)
        val tick = row(open = 1.1000, high = 1.1040, low = 1.0980, close = 1.1035, volume = 12.0)

        val merged = mergeLiveCandle(stored, tick)

        assertEquals(1.1040, merged.high, 0.0)
        assertEquals(1.0980, merged.low, 0.0)
        assertEquals(1.1035, merged.close, 0.0)
        assertEquals(12.0, merged.volume, 0.0)
    }

    @Test
    fun `different bar or no stored row passes the tick through`() {
        val tick = row(open = 1.2, high = 1.3, low = 1.1, close = 1.25)
        assertSame(tick, mergeLiveCandle(null, tick))
        assertSame(tick, mergeLiveCandle(row(1.0, 1.0, 1.0, 1.0, timestamp = 0L), tick))
    }

    @Test
    fun `synthetic or corrupt stored rows never leak into live data`() {
        val tick = row(open = 1.2, high = 1.3, low = 1.1, close = 1.25)
        assertSame(tick, mergeLiveCandle(row(0.9, 1.5, 0.8, 1.0, source = CandleSource.SYNTHETIC), tick))
        assertSame(tick, mergeLiveCandle(row(Double.NaN, 1.5, 0.8, 1.0), tick))
    }

    @Test
    fun `merged bar always contains its open and close`() {
        val stored = row(open = 1.1000, high = 1.1000, low = 1.1000, close = 1.1000)
        val tick = row(open = 1.1050, high = 1.1060, low = 1.1050, close = 1.1055)

        val merged = mergeLiveCandle(stored, tick)

        assert(merged.high >= maxOf(merged.open, merged.close))
        assert(merged.low <= minOf(merged.open, merged.close))
    }
}
