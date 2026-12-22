package com.foxtrader.app.domain.usecase.highwin

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random

class HighWinEngineTest {
    private val minute = 60_000L
    private val day = 24 * 60 * minute
    private val monday = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    private fun candle(time: Long, open: Double, high: Double, low: Double, close: Double, volume: Double = 1.0) =
        Candle(time, open, high, low, close, volume)

    /** Random walk without weekends. [scale] sets the size of the price. */
    private fun walk(count: Int, stepMinutes: Int, seed: Int, scale: Double = 1.0, drift: Double = 0.0): List<Candle> {
        val rng = Random(seed)
        val out = ArrayList<Candle>(count)
        var price = 4000.0
        var time = monday
        while (out.size < count) {
            if (Instant.ofEpochMilli(time).atZone(ZoneOffset.UTC).dayOfWeek.value <= 5) {
                val close = price + rng.nextDouble(-1.0, 1.0) * 4 + drift
                val high = maxOf(price, close) + rng.nextDouble() * 1.5
                val low = minOf(price, close) - rng.nextDouble() * 1.5
                out += candle(time, price * scale, high * scale, low * scale, close * scale)
                price = close
            }
            time += stepMinutes * minute
        }
        return out
    }

    private val bars = walk(count = 14_000, stepMinutes = 5, seed = 5)

    private fun HighWinTrade.opening() =
        copy(halfTimeUtcMs = null, exitTimeUtcMs = null, exitPrice = null, exit = null, r = null)

    /** Follows each trade on the M5 candles themselves. */
    private fun resolved(b: HighWinBreakouts, candles: List<Candle>): HighWinBreakouts = b.copy(
        half = HighWinEngine.resolve(b.half, candles) { emptyList() },
        wide = HighWinEngine.resolve(b.wide, candles) { emptyList() },
    )

    // ---- Exit rules ----

    private fun half(side: SignalSide = SignalSide.BUY): HighWinTrade {
        val d = if (side == SignalSide.BUY) 1 else -1
        return HighWinTrade(HighWinMode.HALF, side, monday, 100.0, 100.0 - 10 * d, 100.0 + 30 * d, halfTarget = 100.0 + 5 * d)
    }

    private fun m1(i: Int, open: Double, high: Double, low: Double, close: Double) = candle(monday + i * minute, open, high, low, close)

    private fun follow(trade: HighWinTrade, vararg candles: Candle) = HighWinEngine.followBreakout(trade, candles.toList(), emptyList())

    @Test
    fun halfMovesTheStopToTheEntryAndKeepsAQuarterR() {
        val entry = m1(0, 99.0, 101.0, 98.0, 100.0)
        val open = follow(half(), entry, m1(1, 100.0, 106.0, 100.0, 104.0))
        assertTrue(open.isOpen)
        assertEquals(monday + minute, open.halfTimeUtcMs)
        assertEquals(0.0, open.openRisk, 0.0)
        assertEquals(0.25 + 0.2, open.liveR(104.0), 1e-9)

        val done = follow(half(), entry, m1(1, 100.0, 106.0, 100.0, 104.0), m1(2, 104.0, 104.0, 99.0, 99.0))
        assertEquals(HighWinExit.BREAKEVEN, done.exit)
        assertEquals(0.25, done.r!!, 1e-9)
    }

    @Test
    fun halfReachesTheFullTarget() {
        val done = follow(half(), m1(0, 100.0, 100.0, 99.0, 100.0), m1(1, 100.0, 107.0, 101.0, 106.0), m1(2, 106.0, 131.0, 105.0, 130.0))
        assertEquals(HighWinExit.TARGET, done.exit)
        assertEquals(1.75, done.r!!, 1e-9)
        // Both targets inside one candle: half is still taken on the way.
        val jump = follow(half(), m1(0, 100.0, 100.0, 99.0, 100.0), m1(1, 100.0, 131.0, 100.0, 130.0))
        assertEquals(1.75, jump.r!!, 1e-9)
    }

    @Test
    fun theStopComesFirstAndAGapFillsAtTheOpen() {
        val both = follow(half(), m1(0, 100.0, 100.0, 99.0, 100.0), m1(1, 100.0, 106.0, 89.0, 95.0))
        assertEquals(HighWinExit.STOP, both.exit)
        assertEquals(-1.0, both.r!!, 1e-9)
        val gap = follow(half(), m1(0, 100.0, 100.0, 99.0, 100.0), m1(1, 85.0, 86.0, 84.0, 85.0))
        assertEquals(-1.5, gap.r!!, 1e-9)
    }

    @Test
    fun sellsAreTheMirrorImage() {
        val done = follow(half(SignalSide.SELL), m1(0, 100.0, 101.0, 100.0, 100.0), m1(1, 100.0, 100.0, 94.0, 95.0), m1(2, 95.0, 100.5, 95.0, 100.0))
        assertEquals(HighWinExit.BREAKEVEN, done.exit)
        assertEquals(0.25, done.r!!, 1e-9)
    }

    @Test
    fun targetsDoNotCountOnTheEntryCandle() {
        // The entry price is reached in the third minute; the high there may have come before it.
        val open = follow(half(), m1(0, 97.0, 98.0, 96.0, 98.0), m1(1, 98.0, 99.0, 97.0, 99.0), m1(2, 99.0, 106.0, 99.0, 104.0))
        assertTrue(open.isOpen)
        assertNull(open.halfTimeUtcMs)
    }

    @Test
    fun theTimeLimitUsesTheNextOpenAfterAClosedMarket() {
        val minutes = listOf(m1(0, 100.0, 100.0, 99.0, 100.0), m1(1, 100.0, 103.0, 99.0, 102.0))
        val reopened = candle(monday + 2 * day, 104.0, 105.0, 103.0, 104.0)
        val done = HighWinEngine.followBreakout(half(), minutes, listOf(candle(monday, 99.0, 103.0, 98.0, 102.0), reopened))
        assertEquals(HighWinExit.TIME, done.exit)
        assertEquals(reopened.timestamp, done.exitTimeUtcMs)
        assertEquals(0.4, done.r!!, 1e-9)
    }

    @Test
    fun aTradeWhoseCandlesAreGoneHasNoResult() {
        val later = listOf(candle(monday + 60 * day, 100.0, 101.0, 99.0, 100.0))
        val lost = HighWinEngine.followBreakout(half(), emptyList(), later)
        assertEquals(HighWinExit.NO_DATA, lost.exit)
        assertNull(lost.r)
        assertEquals(0, HighWinStats.of(listOf(lost)).closed)
    }

    // ---- Breakouts ----

    @Test
    fun halfAndWideShareEntriesOnAnySymbolAndPriceSize() {
        val gold = HighWinEngine.breakouts("XAUUSD", bars)
        val halves = gold.half!!.trades
        val wides = gold.wide!!.trades
        assertTrue(halves.isNotEmpty())
        assertEquals(halves.map { it.timeUtcMs to it.entry }, wides.map { it.timeUtcMs to it.entry })
        halves.zip(wides).forEach { (h, w) ->
            assertEquals(1.5, w.risk / h.risk, 1e-9)
            assertEquals(3.0, (h.target!! - h.entry) * h.direction / h.risk, 1e-9)
            assertEquals(0.5, (h.halfTarget!! - h.entry) * h.direction / h.risk, 1e-9)
            assertEquals(0.5, (w.target!! - w.entry) * w.direction / w.risk, 1e-9)
        }
        assertEquals(listOf("M15", "H1", "H4"), gold.trends.map { it.timeframe })

        // A symbol priced at 0.4 gives the same trades as one priced at 4,000.
        val small = HighWinEngine.breakouts("DOGEUSDT", bars.map { c ->
            c.copy(open = c.open * 1e-4, high = c.high * 1e-4, low = c.low * 1e-4, close = c.close * 1e-4)
        })
        assertEquals(halves.map { it.timeUtcMs to it.side }, small.half!!.trades.map { it.timeUtcMs to it.side })
    }

    @Test
    fun breakoutEntriesNeverUseLaterCandles() {
        val full = HighWinEngine.breakouts("DEUIDXEUR", bars).half!!.trades
        for (t in full) {
            val known = bars.takeWhile { it.timestamp <= t.timeUtcMs }
            val then = HighWinEngine.breakouts("DEUIDXEUR", known).half!!.trades
            assertEquals("shown as soon as its candle closed", t.opening(), then.last().opening())
        }
    }

    @Test
    fun recordedTradesStayWhenTheWindowMoves() {
        var record = HighWinBreakouts()
        val shown = HashMap<Long, HighWinTrade>()
        val closed = HashMap<Long, HighWinTrade>()
        for (end in 8_000..bars.size step 1_000) {
            val window = bars.subList(maxOf(0, end - 7_500), end)
            record = resolved(HighWinEngine.breakouts("EURUSD", window, record), window)
            val trades = record.half!!.trades
            val now = trades.associateBy { it.timeUtcMs }
            shown.forEach { (time, t) -> assertEquals(t.opening(), now.getValue(time).opening()) }
            closed.forEach { (time, t) -> assertEquals(t, now[time]) }
            trades.forEach { shown.putIfAbsent(it.timeUtcMs, it) }
            trades.filter { it.r != null }.forEach { closed.putIfAbsent(it.timeUtcMs, it) }
        }
        assertTrue(closed.isNotEmpty())
        assertEquals(shown.keys.sorted(), record.half!!.trades.map { it.timeUtcMs })
    }

    @Test
    fun tooFewCandlesGiveNoTradesAndNoCrash() {
        assertNull(HighWinEngine.breakouts("AAPL", emptyList()).half)
        assertNull(HighWinEngine.breakouts("AAPL", bars.take(1)).half)
        assertNull(HighWinEngine.breakouts("AAPL", bars.take(500)).half)
        assertNull(HighWinEngine.dip(emptyList()).history)
        assertNull(HighWinEngine.dip(walk(200, 1440, 3)).history)
    }

    // ---- Dip ----

    private val days = walk(count = 1_500, stepMinutes = 1440, seed = 8, drift = 0.25)

    @Test
    fun dipOnlyBuysWeaknessInAnUpTrendAndNeverOverlaps() {
        val trades = HighWinEngine.dip(days).history!!.trades
        assertTrue(trades.size > 20)
        for (t in trades) {
            val i = days.indexOfFirst { it.timestamp + day - minute == t.timeUtcMs }
            assertEquals(SignalSide.BUY, t.side)
            assertEquals(days[i].close, t.entry, 0.0)
            assertTrue(t.entry > days.subList(i - 199, i + 1).map { it.close }.average())
            assertTrue("a dip closes lower", days[i].close < days[i - 1].close || days[i - 1].close < days[i - 2].close)
            assertTrue(t.stop < t.entry)
            assertNull(t.target)
        }
        trades.zipWithNext { a, b -> assertTrue(b.timeUtcMs >= a.exitTimeUtcMs!!) }
        assertTrue(trades.mapNotNull { it.exit }.toSet().containsAll(setOf(HighWinExit.RECOVERED, HighWinExit.STOP)))
    }

    @Test
    fun dipIsShownOnItsOwnCloseAndNeverChanges() {
        val full = HighWinEngine.dip(days).history!!.trades
        var record: HighWinHistory? = null
        for (end in 201..days.size) {
            val dip = HighWinEngine.dip(days.subList(0, end), record)
            record = dip.history
            assertNotNull(dip.trend)
        }
        assertEquals(full, record!!.trades)
    }

    @Test
    fun aSundayCandleBecomesPartOfMonday() {
        val friday = candle(monday - 3 * day, 10.0, 11.0, 9.0, 10.0)
        val saturday = candle(monday - 2 * day, 10.0, 10.0, 10.0, 10.0)
        val sunday = candle(monday - day, 12.0, 13.0, 8.0, 12.5)
        val first = candle(monday, 12.5, 12.8, 12.0, 12.2)
        val merged = HighWinEngine.mergeWeekends(List(20) { friday.copy(timestamp = monday - (7 * it + 10) * day) }.reversed() + listOf(friday, saturday, sunday, first))
        assertEquals(listOf(friday, first.copy(open = 12.0, high = 13.0, low = 8.0)), merged.takeLast(2))
        // Crypto trades every day, so its weekends stay.
        val crypto = List(28) { candle(monday + it * day, 10.0, 11.0, 9.0, 10.0) }
        assertEquals(crypto, HighWinEngine.mergeWeekends(crypto))
    }

    @Test
    fun emptyAndBrokenCandlesAreIgnored() {
        val good = candle(monday, 10.0, 11.0, 9.0, 10.0)
        val dirty = listOf(
            candle(monday + minute, 10.0, 10.0, 10.0, 10.0, volume = 0.0),
            candle(monday + 2 * minute, Double.NaN, 11.0, 9.0, 10.0),
            candle(monday + 3 * minute, 10.0, 8.0, 9.0, 10.0),
            good,
            good,
        )
        assertEquals(listOf(good), HighWinEngine.clean(dirty))
    }
}
