package com.foxtrader.app.domain.usecase.stronglevel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.random.Random

class StrongLevelChartScanTest {
    private val start = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    /** Weekday random walk in [barMinutes] candles. */
    private fun candles(barMinutes: Int, count: Int, seed: Int = 7): List<RawM1Candle> {
        val rng = Random(seed)
        val out = ArrayList<RawM1Candle>(count)
        val vol = 0.5 * kotlin.math.sqrt(barMinutes.toDouble())
        var t = start
        var price = 4000.0
        while (out.size < count) {
            if (Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).dayOfWeek.value < 6) {
                val c = price + rng.nextDouble(-1.0, 1.0) * vol
                val h = maxOf(price, c) + rng.nextDouble() * vol * 0.4
                val l = minOf(price, c) - rng.nextDouble() * vol * 0.4
                out += RawM1Candle(t, price, h, l, c)
                price = c
            }
            t += barMinutes * 60_000L
        }
        return out
    }

    private fun scan(tf: Int, list: List<RawM1Candle>, previous: StrongLevelScanHistory? = null) =
        StrongLevelChartScanner.scan("XAUUSD", tf, list, previous)!!

    private fun view(insufficient: Boolean, signals: List<StrongLevelSignal> = emptyList(), from: Long? = null) =
        StrongLevelController().view("XAUUSD").copy(
            coverage = if (insufficient) HistoryCoverage.Insufficient(3.0) else HistoryCoverage.Full(75.0),
            insufficientData = insufficient,
            signals = signals,
            historyFromUtcMs = from,
        )

    @Test
    fun fiveThousandCandlesGiveTradesOnEveryScanTimeframe() {
        for (tf in listOf(5, 15, 30, 60)) {
            val s = scan(tf, candles(tf, 6_000))
            assertEquals("only the last 5,000 candles are used", 5_000, s.candleCount)
            assertTrue("M$tf levels", s.levels.isNotEmpty())
            assertTrue("M$tf trades", s.history.signals.any { it.taken })
            assertTrue(s.history.signals.all { it.barMinutes == tf })
            assertTrue("no zones below the candle length", s.pois.all { it.timeframe.minutes >= tf })
        }
    }

    @Test
    fun oneMinuteConfigIsTheUnchangedStrategy() {
        assertEquals(StrongLevelConfig.STRATEGY_DEFAULTS, StrongLevelConfig.forBars(1))
        assertEquals(1.0, StrongLevelConfig.forBars(15).unitAtrScale, 0.0)
        assertEquals(0.5, StrongLevelConfig.forBars(60).unitAtrScale, 1e-12)
        // Old snapshots restore the new field as 0.
        val old = StrongLevelConfig(barMinutes = 0)
        assertTrue(old.isBlackout(1230))
        assertFalse(old.isBlackout(1229))
        assertFalse(old.isBlackout(1410))
        assertTrue(old.canBuild(PoiTimeframe.M15))
        // An hour candle from 20:00 contains 20:30, so it is blocked.
        assertTrue(StrongLevelConfig.forBars(60).isBlackout(1200))
        assertFalse(StrongLevelConfig.forBars(60).isBlackout(1140))
    }

    @Test
    fun oldTradesStayAndNeverChangeWhileTheWindowMoves() {
        val all = candles(15, 9_000)
        var history: StrongLevelScanHistory? = null
        for (end in 5_000..9_000 step 250) {
            val before = history
            history = scan(15, all.subList(0, end), before).history
            val now = history.signals.associateBy { it.dedupeKey }
            for (old in before?.signals.orEmpty()) {
                val kept = now[old.dedupeKey]
                assertNotNull("trade disappeared", kept)
                if (old.isOpen) {
                    assertEquals(
                        old,
                        kept!!.copy(exitTimeUtcMs = null, exitPrice = null, exitReason = null, rGross = null),
                    )
                } else {
                    assertEquals(old, kept)
                }
            }
            // A new scan adds nothing inside the span that was already judged.
            if (before != null) {
                val known = before.signals.mapTo(HashSet()) { it.dedupeKey }
                assertTrue(history.signals.filter { it.dedupeKey !in known }.all { it.timeUtcMs > before.coveredUntilUtcMs })
            }
        }
        val signals = history!!.signals
        assertTrue("trades older than the window are kept", signals.any { it.timeUtcMs < all[4_000].timeMs })
        assertTrue("old trades do not stay open", signals.filter { it.isOpen }.all { it.timeUtcMs >= all[8_800].timeMs })
    }

    @Test
    fun scanDrawsEverythingUntilTheM1StudyIsReady() {
        val s = scan(15, candles(15, 5_000))
        val v = StrongLevelChartScanner.merge(view(insufficient = true), s)
        assertTrue(v.usingChartScan)
        assertTrue(v.analysisReady)
        assertEquals(s.levels, v.levels)
        assertEquals(s.history.signals, v.signals)
        assertFalse(StrongLevelChartScanner.merge(view(insufficient = true), null).analysisReady)
    }

    @Test
    fun m1StudyWinsWhereItCanJudge() {
        val s = scan(15, candles(15, 5_000))
        val found = s.history.signals
        val mid = found[found.size / 2].timeUtcMs
        val m1 = found.first().copy(timeUtcMs = found.first().timeUtcMs + 4 * 60_000L, barMinutes = 1)
        val v = StrongLevelChartScanner.merge(
            view(insufficient = false, signals = listOf(m1), from = mid - 15 * 86_400_000L),
            s,
        )
        assertTrue("scan trades only before the M1 period", v.signals.all { it.timeUtcMs < mid })
        assertTrue("older trades are added", v.signals.any { it.barMinutes == 15 })
        assertTrue(m1 in v.signals)
        assertFalse("the same trade is not drawn twice", found.first() in v.signals)
        assertTrue("M1 levels are not replaced", v.levels.isEmpty())
    }

    @Test
    fun statsCountClosedTradesOnly() {
        val signals = scan(15, candles(15, 5_000)).history.signals
        val stats = StrongLevelTradeStats.of(signals)
        val closed = signals.filter { it.taken && it.exitReason != null }
        assertEquals(closed.size, stats.closed)
        assertTrue(abs(closed.sumOf { it.rGross!! } - stats.netR) < 1e-9)
        assertEquals(0.0, StrongLevelTradeStats.of(emptyList()).winPercent, 0.0)
    }
}
