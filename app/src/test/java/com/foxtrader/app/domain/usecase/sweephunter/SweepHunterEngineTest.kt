package com.foxtrader.app.domain.usecase.sweephunter

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random

class SweepHunterEngineTest {
    private val bar = SweepHunterEngine.BAR_MS
    private val day = 24 * 60 * 60_000L
    private val monday = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    private fun candle(time: Long, open: Double, high: Double, low: Double, close: Double) = Candle(time, open, high, low, close, 1.0)

    private fun walk(count: Int, seed: Int): List<Candle> {
        val rng = Random(seed)
        val out = ArrayList<Candle>(count)
        var price = 4000.0
        var time = monday
        while (out.size < count) {
            if (Instant.ofEpochMilli(time).atZone(ZoneOffset.UTC).dayOfWeek.value <= 5) {
                val close = price + rng.nextDouble(-1.0, 1.0) * 6
                out += candle(time, price, maxOf(price, close) + rng.nextDouble() * 3, minOf(price, close) - rng.nextDouble() * 3, close)
                price = close
            }
            time += bar
        }
        return out
    }

    private val bars = walk(9_000, seed = 11)

    /** Daily candles before [bars]: a long rise that ends with a fall, so every day of the first week is a dip day. */
    private val dipDays = List(260) { i ->
        val close = if (i < 255) 1000.0 + 5 * i else 2275.0 - 3 * (i - 254)
        candle(monday - (260 - i) * day, close, close + 4, close - 4, close)
    }

    private fun List<SweepTrade>.openings() = map { it.copy(exitTimeUtcMs = null, exitPrice = null, exit = null, r = null) }

    private fun swing(candles: List<Candle>, previous: Map<SweepMode, SweepHistory> = emptyMap()) =
        SweepHunterEngine.analyse(candles, emptyList(), previous).histories[SweepMode.SWING]

    // ---- One hand-made sweep ----

    /** Flat candles with one swing low at 95, then [tail]. */
    private fun scene(vararg tail: Candle): List<Candle> {
        val flat = List(560) { i -> candle(monday + i * bar, 100.0, 101.0, if (i == 540) 95.0 else 99.0, 100.0) }
        return flat + tail.mapIndexed { i, c -> c.copy(timestamp = monday + (560 + i) * bar) }
    }

    private fun c(open: Double, high: Double, low: Double, close: Double) = candle(0, open, high, low, close)

    private val sweepLow = c(99.0, 99.5, 94.0, 96.0)
    private val confirm = c(96.0, 100.5, 95.5, 100.0)

    @Test
    fun aConfirmedSweepGivesAOneToOneTrade() {
        val candles = scene(sweepLow, confirm, c(100.0, 107.0, 99.0, 106.5))
        val t = swing(candles)!!.trades.last()
        assertEquals(SignalSide.BUY, t.side)
        assertEquals(95.0, t.level, 0.0)
        assertEquals(94.0, t.extreme, 0.0)
        assertEquals(1, t.sweepCandles)
        assertEquals(100.0, t.entry, 0.0)
        assertEquals(monday + 562 * bar, t.timeUtcMs)
        assertTrue(t.stop < 94.0 && t.stop > 93.7)
        assertEquals(t.risk, t.target - t.entry, 1e-9)
        assertEquals(SweepExit.TARGET, t.exit)
        assertEquals(1.0, t.r!!, 1e-9)
    }

    @Test
    fun theLiveStagesFollowTheSweep() {
        fun watch(vararg tail: Candle) =
            SweepHunterEngine.analyse(scene(*tail), emptyList()).watches.first { it.side == SignalSide.BUY && it.mode == SweepMode.SWING }
        assertEquals(SweepStage.WAITING, watch(c(100.0, 101.0, 99.0, 100.0)).stage)
        val sweeping = watch(c(99.0, 99.0, 93.0, 94.0))
        assertEquals(SweepStage.SWEEPING to 7, sweeping.stage to sweeping.candlesLeft)
        val confirming = watch(sweepLow)
        assertEquals(SweepStage.CONFIRMING, confirming.stage)
        assertEquals(99.5, confirming.confirmPrice!!, 0.0)
        assertEquals(5, confirming.candlesLeft)
    }

    @Test
    fun aSweepOverSeveralCandlesCountsButANewExtremeCancelsIt() {
        val several = swing(scene(c(99.0, 99.0, 93.0, 94.0), c(94.0, 95.5, 92.0, 94.5), c(94.5, 97.0, 94.0, 96.0), c(96.0, 99.0, 95.0, 98.0)))
        val t = several!!.trades.last()
        assertEquals(3, t.sweepCandles)
        assertEquals(92.0, t.extreme, 0.0)
        assertTrue(swing(scene(sweepLow, c(96.0, 100.5, 93.9, 100.0)))!!.trades.isEmpty())
    }

    @Test
    fun aBreakThatNeverComesBackIsNoTrade() {
        val falling = Array(12) { i -> c(94.0 - i, 94.5 - i, 92.0 - i, 93.0 - i) }
        assertTrue(swing(scene(*falling, c(82.0, 101.0, 82.0, 100.0), c(100.0, 103.0, 99.0, 102.5)))!!.trades.none { it.side == SignalSide.BUY })
    }

    @Test
    fun stopFirstThenGapAndTimeLimit() {
        val t = swing(scene(sweepLow, confirm))!!.trades.last()
        assertTrue(t.isOpen)
        fun after(vararg cs: Pair<Long, Candle>) = SweepHunterEngine.follow(
            t,
            listOf(candle(t.timeUtcMs - bar, 96.0, 100.5, 95.5, 100.0)) + cs.map { (offset, c) -> c.copy(timestamp = t.timeUtcMs + offset) },
        )
        assertEquals(-1.0, after(0L to c(100.0, 120.0, 80.0, 100.0)).r!!, 1e-9)
        assertTrue(after(0L to c(80.0, 81.0, 79.0, 80.0)).r!! < -3.0)
        val late = after(0L to c(100.0, 101.0, 99.0, 100.0), 3 * day to c(103.0, 104.0, 102.0, 103.0))
        assertEquals(SweepExit.TIME, late.exit)
        assertEquals(3.0 / t.risk, late.r!!, 1e-9)
        val lost = SweepHunterEngine.follow(t, listOf(c(1.0, 2.0, 1.0, 1.0).copy(timestamp = t.timeUtcMs + day)))
        assertEquals(SweepExit.NO_DATA, lost.exit)
        assertNull(lost.r)
    }

    // ---- Whole history ----

    @Test
    fun entriesNeverUseLaterCandles() {
        val full = swing(bars)!!.trades
        assertTrue(full.size > 50)
        assertTrue(full.map { it.side }.toSet().size == 2)
        for (t in full.takeLast(60)) {
            val known = bars.filter { it.timestamp < t.timeUtcMs }
            val then = swing(known)!!.trades.filter { it.timeUtcMs == t.timeUtcMs && it.side == t.side }
            assertEquals("shown as soon as its candle closed", listOf(t).openings(), then.openings())
        }
    }

    @Test
    fun recordedTradesStayWhenTheWindowMoves() {
        var record = emptyMap<SweepMode, SweepHistory>()
        val shown = LinkedHashMap<Pair<Long, SignalSide>, SweepTrade>()
        for (end in 4_000..bars.size step 250) {
            record = SweepHunterEngine.analyse(bars.subList(end - 3_500, end), emptyList(), record).histories
            val now = record.getValue(SweepMode.SWING).trades.associateBy { it.timeUtcMs to it.side }
            shown.forEach { (key, t) ->
                assertEquals(listOf(t).openings(), listOf(now.getValue(key)).openings())
                if (!t.isOpen) assertEquals(t, now[key])
            }
            shown.putAll(now)
        }
        assertTrue(shown.size > 50)
        // A window that starts later finds the same trades once it is warmed up.
        fun later(trades: Collection<SweepTrade>) =
            trades.filter { it.timeUtcMs > bars[1_100].timestamp }.map { it.timeUtcMs to it.side }.toSet()
        assertEquals(later(swing(bars)!!.trades), later(shown.values))
    }

    @Test
    fun pricesOfAnySizeGiveTheSameTrades() {
        val small = bars.map { c -> c.copy(open = c.open * 1e-4, high = c.high * 1e-4, low = c.low * 1e-4, close = c.close * 1e-4) }
        assertEquals(swing(bars)!!.trades.map { it.timeUtcMs to it.side }, swing(small)!!.trades.map { it.timeUtcMs to it.side })
    }

    @Test
    fun tooFewCandlesGiveNothing() {
        assertTrue(SweepHunterEngine.analyse(emptyList(), emptyList()).histories.isEmpty())
        assertTrue(SweepHunterEngine.analyse(bars.take(300), dipDays).histories.isEmpty())
    }

    // ---- Prime ----

    /** Six days of M15 candles; on the last one the Asian low is swept at 08:00 and confirmed. */
    private fun primeWeek(sweepHour: Int): List<Candle> {
        val start = monday - 6 * day
        val last = monday
        return List(7 * 96) { i ->
            val t = start + i * bar
            when (t) {
                last + 3 * 60 * 60_000L -> candle(t, 100.0, 101.0, 95.0, 100.0)
                last + sweepHour * 60 * 60_000L -> candle(t, 99.0, 99.5, 94.0, 96.0)
                last + sweepHour * 60 * 60_000L + bar -> candle(t, 96.0, 100.5, 95.5, 100.0)
                else -> candle(t, 100.0, 101.0, 99.0, 100.0)
            }
        }
    }

    @Test
    fun primeBuysASweptAsianLowOnlyOnADipDay() {
        fun prime(candles: List<Candle>, days: List<Candle>) = SweepHunterEngine.analyse(candles, days).histories[SweepMode.PRIME]
        val t = prime(primeWeek(8), dipDays)!!.trades.single()
        assertEquals(95.0, t.level, 0.0)
        assertEquals("Asia L", t.levelName)
        assertEquals(SignalSide.BUY, t.side)
        // After 17:00 UTC, without a dip, or without daily candles there is no trade.
        assertTrue(prime(primeWeek(18), dipDays)!!.trades.isEmpty())
        val rising = dipDays.mapIndexed { i, c -> c.copy(open = 1000.0 + i, high = 1001.0 + i, low = 999.0 + i, close = 1000.0 + i) }
        assertTrue(prime(primeWeek(8), rising)!!.trades.isEmpty())
        assertNull(prime(primeWeek(8), emptyList()))
    }

    @Test
    fun dipDaysNeverLookAhead() {
        val days = HighWinEngine.dipDays(dipDays)!!
        val lastClose = dipDays.last().timestamp + day
        assertTrue(days.isDip(lastClose))
        assertTrue(days.isDip(lastClose + 60_000L))
        assertFalse("still on the rise", days.isDip(dipDays[254].timestamp + day))
        assertFalse("too old", days.isDip(lastClose + 9 * day))
        assertFalse("before the first day", days.isDip(monday - 900 * day))
        assertNull(HighWinEngine.dipDays(dipDays.take(200)))
    }

    @Test
    fun testResultsAreFoundUnderAnyName() {
        assertEquals(SweepHunterEvidence.of("GER40"), SweepHunterEvidence.of("DEUIDXEUR"))
        assertEquals(SweepMode.entries.toSet(), SweepHunterEvidence.of("DEUIDXEUR").keys)
        assertFalse(SweepHunterEvidence.of("EUSIDXEUR").isEmpty())
        assertTrue(SweepHunterEvidence.of("NZDCHF").isEmpty())
    }
}
