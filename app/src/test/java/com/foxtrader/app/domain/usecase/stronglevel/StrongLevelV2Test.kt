package com.foxtrader.app.domain.usecase.stronglevel

import android.content.Context
import com.foxtrader.app.data.stronglevel.StrongLevelStorage
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random

class StrongLevelV2Test {
    @get:Rule
    val folder = TemporaryFolder()

    private val candles = walk(days = 200)
    private val base = StrongLevelEngine("XAUUSD", StrongLevelConfig()).apply { feedClosedCandles(candles) }.signals()
    private val full = StrongLevelV2.analyse(1, candles, base)

    /** Weekday random walk of M1 candles. */
    private fun walk(days: Int): List<M1Candle> {
        val rng = Random(11)
        val start = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()
        val out = ArrayList<M1Candle>(days * 1440)
        var price = 4000.0
        for (minute in 0 until days * 1440) {
            val t = start + minute * 60_000L
            if (Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).dayOfWeek.value > 5) continue
            val c = price + rng.nextDouble(-1.0, 1.0) * 0.5
            out += M1Candle(t, price, maxOf(price, c) + rng.nextDouble() * 0.2, minOf(price, c) - rng.nextDouble() * 0.2, c)
            price = c
        }
        return out
    }

    private fun StrongLevelSignal.opening() =
        copy(exitTimeUtcMs = null, exitPrice = null, exitReason = null, rGross = null)

    @Test
    fun trendTradesAreASubsetOfV1TouchesWithTheSamePrices() {
        val trades = full.trend!!.signals
        assertTrue(trades.isNotEmpty())
        val touches = base.associateBy { it.timeUtcMs to it.side }
        for (t in trades) {
            val v1 = touches.getValue(t.timeUtcMs to t.side)
            assertEquals(listOf(v1.entry, v1.sl, v1.tp), listOf(t.entry, t.sl, t.tp))
            assertTrue(v1.status == SignalStatus.OK || v1.status == SignalStatus.CONCURRENT)
            assertEquals(StrongLevelStrategy.V2_TREND, t.strategy)
        }
        assertTrue("some touches are filtered out", trades.size < base.count { it.taken })
    }

    @Test
    fun litTradesFollowBreakIdmSweepEntryInOrder() {
        val trades = full.lit!!.signals
        assertTrue(trades.isNotEmpty())
        for (t in trades) {
            val lit = t.lit!!
            assertTrue(t.pivotTimeUtcMs < lit.breakTimeUtcMs)
            assertTrue(lit.idmTimeUtcMs < lit.sweepTimeUtcMs)
            assertTrue(lit.sweepTimeUtcMs < t.timeUtcMs)
            assertEquals(1.5, t.rewardRisk, 1e-9)
            // The stop is behind the sweep, which is behind the inducement.
            assertTrue(if (t.side == SignalSide.BUY) t.sl < lit.idmPrice else t.sl > lit.idmPrice)
        }
    }

    @Test
    fun scalpKeepsTheEntryWithATighterStopAndAShortHold() {
        val trades = full.scalp!!.signals
        assertTrue(trades.isNotEmpty())
        val touches = base.associateBy { it.timeUtcMs to it.side }
        for (t in trades) {
            val v1 = touches.getValue(t.timeUtcMs to t.side)
            assertEquals(v1.entry, t.entry, 0.0)
            assertEquals(3.0, t.rewardRisk, 1e-9)
            assertTrue(t.exitTimeUtcMs!! - t.timeUtcMs <= 360 * 60_000L)
        }
        val risk = { list: List<StrongLevelSignal> -> list.map { kotlin.math.abs(it.entry - it.sl) }.average() }
        assertTrue(risk(trades) < risk(trades.map { touches.getValue(it.timeUtcMs to it.side) }))
    }

    @Test
    fun m1KeepsTheEntryAndNeverUsesAStopSmallerThanTheMinimum() {
        val trades = full.m1!!.signals
        assertTrue(trades.isNotEmpty())
        val touches = base.associateBy { it.timeUtcMs to it.side }
        for (t in trades) {
            assertEquals(touches.getValue(t.timeUtcMs to t.side).entry, t.entry, 0.0)
            assertTrue(kotlin.math.abs(t.entry - t.sl) >= 5.0 - 1e-9)
            assertEquals(3.0, t.rewardRisk, 1e-9)
            // After 6 hours the trade closes on the next candle, which can be after a weekend.
            val held = t.exitTimeUtcMs!! - t.timeUtcMs
            assertTrue(held <= 360 * 60_000L || t.exitReason == ExitReason.TIME)
        }
    }

    @Test
    fun switchesDecideWhichTradesAreListed() {
        val view = StrongLevelV2.attach(StrongLevelController().view("XAUUSD").copy(signals = base), full, null)
        assertEquals(listOf(PoiTimeframe.M15, PoiTimeframe.H1, PoiTimeframe.H4), view.trends.map { it.timeframe })
        val all = StrongLevelSettings().visibleTrades(view)
        assertEquals(StrongLevelStrategy.entries.toSet(), all.map { it.strategy }.toSet())
        assertTrue(all.all { it.status == SignalStatus.OK })
        val onlyM1 = StrongLevelSettings(overlaySignals = false, overlayV2 = false, overlayScalp = false)
        assertEquals(full.m1!!.signals, onlyM1.visibleTrades(view))
    }

    @Test
    fun oneTradeAtATimePerStrategy() {
        for (list in listOf(full.trend!!.signals, full.lit!!.signals, full.scalp!!.signals, full.m1!!.signals)) {
            list.zipWithNext { a, b -> assertTrue(b.timeUtcMs > a.exitTimeUtcMs!!) }
        }
    }

    @Test
    fun noLookAhead() {
        for (cut in listOf(candles.size / 2, candles.size * 3 / 4 + 7)) {
            val seen = candles.subList(0, cut)
            val early = StrongLevelV2.analyse(1, seen, base.filter { it.timeUtcMs <= seen[cut - 2].timeUtcMs })
            val pairs = listOf(
                early.trend!! to full.trend!!,
                early.lit!! to full.lit!!,
                early.scalp!! to full.scalp!!,
                early.m1!! to full.m1!!,
            )
            for ((part, whole) in pairs) {
                assertEquals(
                    whole.signals.filter { it.timeUtcMs <= part.coveredUntilUtcMs }.map { it.opening() },
                    part.signals.map { it.opening() },
                )
            }
            val end = seen.last().timeUtcMs
            assertEquals(full.sweeps.filter { it.confirmedUtcMs <= end + 60_000L }, early.sweeps)
        }
    }

    @Test
    fun recordedTradesNeverChangeWhileTheWindowMoves() {
        var last = StrongLevelV2Result()
        val step = 5 * 1440
        for (end in 60 * 1440..candles.size step step) {
            val window = candles.subList(end - 60 * 1440, end)
            val before = last
            last = StrongLevelV2.analyse(1, window, base.filter { it.timeUtcMs <= window[window.size - 2].timeUtcMs }, before)
            val pairs = listOf(
                before.trend to last.trend,
                before.lit to last.lit,
                before.scalp to last.scalp,
                before.m1 to last.m1,
            )
            for ((old, now) in pairs) {
                val byKey = now?.signals.orEmpty().associateBy { it.timeUtcMs }
                for (s in old?.signals.orEmpty()) {
                    val kept = byKey.getValue(s.timeUtcMs)
                    assertEquals(s, if (s.isOpen) kept.opening() else kept)
                }
            }
        }
        assertTrue(last.trend!!.signals.first().timeUtcMs < candles[candles.size - 60 * 1440].timeUtcMs)
    }

    @Test
    fun rulesAreOffOnCandlesTooLongForThem() {
        fun scan(tf: Int): StrongLevelV2Result {
            val raw = candles.groupBy { it.timeUtcMs / (tf * 60_000L) }.values.map { g ->
                RawM1Candle(g.first().timeUtcMs, g.first().open, g.maxOf { it.high }, g.minOf { it.low }, g.last().close)
            }
            return StrongLevelChartScanner.scan("XAUUSD", tf, raw)!!.v2
        }
        assertTrue(scan(5).lit != null)
        assertTrue(scan(15).trend != null)
        assertNull(scan(15).lit)
        assertTrue(scan(5).scalp != null)
        assertNull(scan(15).scalp)
        assertNull(scan(5).m1)
        val h1 = scan(60)
        assertEquals(StrongLevelV2Result(trends = h1.trends), h1)
        // H1 candles still tell the H1 and H4 trend, but not the M15 one.
        assertEquals(listOf(PoiTimeframe.H1, PoiTimeframe.H4), h1.trends.map { it.timeframe })
    }

    @Test
    fun attachPrefersTheM1StudyAndLeavesV1Alone() {
        val trend = full.trend!!
        val mid = trend.signals[trend.signals.size / 2].timeUtcMs
        val study = StrongLevelV2Result(
            trend = trend.copy(signals = trend.signals.filter { it.timeUtcMs >= mid }, coveredFromUtcMs = mid),
        )
        val chart = StrongLevelV2Result(trend = trend.copy(signals = trend.signals.map { it.copy(barMinutes = 15) }))
        val view = StrongLevelController().view("XAUUSD").copy(signals = base)
        val v = StrongLevelV2.attach(view, study, chart)
        assertEquals(trend.signals.size, v.v2Signals.size)
        assertTrue(v.v2Signals.all { (it.timeUtcMs >= mid) == (it.barMinutes == 1) })
        assertEquals(base, v.signals)
        assertEquals(view.openSignal, v.openSignal)
    }

    @Test
    fun recordsSurviveARestart() {
        val context = mockk<Context> { every { filesDir } returns folder.root }
        val prefs = mockk<AppPreferences> { every { dataProvider } returns MutableStateFlow(DataProvider.DUKASCOPY) }
        val saved = StrongLevelV2Result(full.trend, full.lit, full.scalp, full.m1)
        StrongLevelStorage(context, prefs).saveV2("XAUUSD", null, StrongLevelV2Result(), saved)
        val restarted = StrongLevelStorage(context, prefs)
        assertEquals(saved, restarted.loadV2("XAUUSD", null))
        assertEquals(StrongLevelV2Result(), restarted.loadV2("XAUUSD", Timeframe.M5))
        restarted.upsert(base)
        assertEquals(base.toSet(), StrongLevelStorage(context, prefs).all("XAUUSD").toSet())
    }
}
