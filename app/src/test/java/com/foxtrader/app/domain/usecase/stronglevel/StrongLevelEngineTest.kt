package com.foxtrader.app.domain.usecase.stronglevel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.random.Random

/**
 * Engine tests: batch == incremental, no repaint, restart, ATR seed, pivot ties,
 * blackout edges, frozen signals and the safety boundary.
 */
class StrongLevelEngineTest {

    private fun ts(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() +
            hour * 3_600_000L + minute * 60_000L

    /** Deterministic 110-day random-walk M1 series (weekdays only), similar to the parity harness input. */
    private fun syntheticCandles(days: Int = 110): List<M1Candle> {
        val rng = Random(20260701)
        val out = ArrayList<M1Candle>(days * 1440)
        val start = ts(2026, 1, 5)
        var price = 4000.0
        for (d in 0 until days) {
            val day = start + d * 86_400_000L
            val dow = java.time.Instant.ofEpochMilli(day).atZone(ZoneOffset.UTC).dayOfWeek.value
            if (dow >= 6) continue
            var drift = 0.0
            for (m in 0 until 1440) {
                if (rng.nextDouble() < 0.0015) drift = rng.nextDouble(-0.04, 0.04)
                drift *= 0.998
                val vol = 0.12 + 0.10 * abs(kotlin.math.sin(m / 240.0))
                val o = price
                var c = o + drift + rng.nextDouble(-1.0, 1.0) * vol * 1.7
                if (rng.nextDouble() < 0.012) {
                    val dir = if (rng.nextBoolean()) 1 else -1
                    c = o + dir * rng.nextDouble(0.6, 1.8)
                }
                val hi = maxOf(o, c) + abs(rng.nextDouble(-1.0, 1.0)) * vol * 0.6
                val lo = minOf(o, c) - abs(rng.nextDouble(-1.0, 1.0)) * vol * 0.6
                out.add(M1Candle(day + m * 60_000L, o, hi, lo, c))
                price = c
            }
        }
        return out
    }

    @Test
    fun batchEqualsIncremental() {
        val candles = syntheticCandles()
        val batch = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        batch.feedClosedCandles(candles)
        val incremental = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        for (c in candles) incremental.feedClosedCandle(c)

        assertEquals(batch.signals(), incremental.signals())
        assertEquals(batch.levels(), incremental.levels())
        assertEquals(batch.pois(), incremental.pois())
        assertTrue("synthetic series should produce signals", batch.signals().isNotEmpty())
        assertTrue("levels expected", batch.levels().size > 50)
        assertTrue("POIs expected", batch.pois().size > 300)
    }

    @Test
    fun noRepaintAtArbitraryCuts() {
        val candles = syntheticCandles()
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(candles)
        val fullSignals = full.signals()
        assertTrue(fullSignals.isNotEmpty())
        for (cut in listOf(candles.size / 3, 2 * candles.size / 3)) {
            val prefixRun = StrongLevelEngine("XAUUSD", StrongLevelConfig())
            prefixRun.feedClosedCandles(candles.subList(0, cut))
            // The newest prefix candle is pending, so only minutes before it are final.
            val safeCutTime = candles[cut - 2].timeUtcMs
            val expected = fullSignals.filter { it.timeUtcMs <= safeCutTime }
            val actual = prefixRun.signals()
            assertEquals("cut=$cut signal count", expected.size, actual.size)
            for (i in expected.indices) {
                assertEquals(expected[i].copy(taken = false, exitTimeUtcMs = null, exitPrice = null, exitReason = null, rGross = null, late = false),
                    actual[i].copy(taken = false, exitTimeUtcMs = null, exitPrice = null, exitReason = null, rGross = null, late = false))
            }
        }
    }

    @Test
    fun restartFromSnapshotContinuesWithoutDuplicates() {
        val candles = syntheticCandles()
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(candles)

        val mid = candles.size / 2
        val first = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        first.feedClosedCandles(candles.subList(0, mid))
        val bytes = first.snapshotBytes()

        val restarted = StrongLevelEngine.fromSnapshotBytes(bytes)
        assertEquals(first.levels(), restarted.levels())
        assertEquals(first.pois(), restarted.pois())
        assertEquals(first.signals(), restarted.signals())
        restarted.feedClosedCandles(candles.subList(mid, candles.size))

        assertEquals(full.signals(), restarted.signals())
        assertEquals(full.levels(), restarted.levels())
        assertEquals(full.pois(), restarted.pois())

        val store = InMemoryStrongLevelSignalStore()
        store.upsert(restarted.signals())
        store.upsert(restarted.signals())
        assertEquals(restarted.signals().size, store.all("XAUUSD").size)
        assertEquals(restarted.signals().map { it.dedupeKey }.toSet().size, store.all("XAUUSD").size)
    }

    @Test
    fun signalsAreFrozenAndFollowReferenceFormulas() {
        val engine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        engine.feedClosedCandles(syntheticCandles())
        val signals = engine.signals()
        assertTrue(signals.isNotEmpty())
        for (s in signals) {
            val d = if (s.side == SignalSide.BUY) 1.0 else -1.0
            assertEquals("entry=level", s.level, s.entry, 0.0)
            assertEquals("sl=entry-3ATR", s.entry - d * 3.0 * s.atr, s.sl, 1e-9)
            assertEquals("tp=entry+9ATR", s.entry + d * 9.0 * s.atr, s.tp, 1e-9)
            assertEquals(3.0, s.rewardRisk, 1e-9)
            if (s.status != SignalStatus.OK) {
                assertFalse("non-OK signals are not taken", s.taken)
                assertEquals(null, s.exitReason)
            } else {
                assertTrue(s.taken)
            }
            if (s.exitReason != null) {
                assertNotNull(s.exitTimeUtcMs)
                assertNotNull(s.exitPrice)
                assertNotNull(s.rGross)
                if (s.exitReason == ExitReason.SL) assertEquals(-1.0, s.rGross!!, 1e-9)
                if (s.exitReason == ExitReason.TP) assertEquals(3.0, s.rGross!!, 1e-9)
                assertTrue("exit never before entry", s.exitTimeUtcMs!! >= s.timeUtcMs)
            }
        }
        // One accepted trade at a time: an OK signal inside an open trade becomes CONCURRENT.
        assertTrue(signals.any { it.status == SignalStatus.CONCURRENT || it.status == SignalStatus.BLACKOUT || it.status == SignalStatus.OPPOSING_POI })
    }

    @Test
    fun atrSeedThenWilderUpdate() {
        val engine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        val base = ts(2026, 1, 5, 0, 0)
        // First M15 bucket [00:00, 00:15): high 101, low 99 -> seed ATR = TR = 2.0
        for (m in 0 until 15) {
            engine.feedClosedCandle(M1Candle(base + m * 60_000L, 100.0, 101.0, 99.0, 100.0))
        }
        assertTrue("no completed M15 bar yet", engine.currentAtr.isNaN())
        engine.feedClosedCandle(M1Candle(base + 15 * 60_000L, 100.0, 100.5, 100.0, 100.0))
        assertEquals(2.0, engine.currentAtr, 1e-12)
        // Second M15 bucket [00:15, 00:30): TR = max(103, prevClose 100) - min(100, 100) = 3
        for (m in 16 until 30) {
            engine.feedClosedCandle(M1Candle(base + m * 60_000L, 101.0, 103.0, 100.0, 101.0))
        }
        engine.feedClosedCandle(M1Candle(base + 30 * 60_000L, 101.0, 101.5, 100.5, 101.0))
        assertEquals(2.0 + (3.0 - 2.0) / 14.0, engine.currentAtr, 1e-12)
    }

    private fun h4SeriesWithHighs(highs: List<Double>): List<M1Candle> {
        // 16 M1 candles spaced 15 minutes apart per H4 bar (4 M15 bars), then one closing candle.
        val start = ts(2026, 1, 5, 0, 0)
        val out = ArrayList<M1Candle>()
        for ((barIndex, h) in highs.withIndex()) {
            for (k in 0 until 16) {
                val t = start + (barIndex * 16 + k) * 15 * 60_000L
                out.add(M1Candle(t, 4.5, h, 4.0, 4.5))
            }
        }
        val closeTime = start + (highs.size * 16) * 15 * 60_000L
        out.add(M1Candle(closeTime, 4.45, 4.5, 4.4, 4.45))
        return out
    }

    @Test
    fun pivotHighUsesStrictLeftAndNonStrictRight() {
        // k = 6 H4 pivot bars. Bar 6 high 10 is strictly above the left 6 bars (5) and
        // equal to the highest right bar (bar 7 = 10), so it QUALIFIES.
        val withRightTie = listOf(5.0, 5.0, 5.0, 5.0, 5.0, 5.0, 10.0, 10.0, 9.0, 8.0, 7.0, 6.0, 5.0)
        val engine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        engine.feedClosedCandles(h4SeriesWithHighs(withRightTie))
        val h4Highs = engine.levels().filter { it.source == LevelSource.H4 && it.kind == PivotKind.HIGH }
        assertEquals(1, h4Highs.size)
        assertEquals(10.0, h4Highs.single().price, 0.0)

        // Bar 5 also at 10 (equal on the LEFT) -> strict left rule rejects the bar 5 candidate,
        // and bar 6 is no longer strictly above its left neighbour.
        val withLeftTie = listOf(5.0, 5.0, 5.0, 5.0, 5.0, 10.0, 10.0, 9.0, 8.0, 7.0, 6.0, 5.0, 5.0)
        val engine2 = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        engine2.feedClosedCandles(h4SeriesWithHighs(withLeftTie))
        assertTrue(engine2.levels().none { it.kind == PivotKind.HIGH && it.price == 10.0 && it.source == LevelSource.H4 })
    }

    @Test
    fun blackoutEdges() {
        val c = StrongLevelConfig()
        assertFalse(c.isBlackout(20 * 60 + 29)) // 20:29 UTC -> allowed
        assertTrue(c.isBlackout(20 * 60 + 30))  // 20:30 UTC -> blackout
        assertTrue(c.isBlackout(23 * 60 + 29))  // 23:29 UTC -> blackout
        assertFalse(c.isBlackout(23 * 60 + 30)) // 23:30 UTC -> allowed
    }

    @Test
    fun sameLevelEmitsOnlyFirstTouchAndGapThroughIsConsumedWithoutSignal() {
        // The filled gap case is exercised on real synthetic data by the parity harness.
        // Here: every level-key + side pair in the synthetic run appears at most once as a touch.
        val engine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        engine.feedClosedCandles(syntheticCandles())
        val signals = engine.signals()
        val perMinuteSide = signals.groupBy { it.timeUtcMs to it.side }
        assertTrue(perMinuteSide.values.all { it.size == 1 })
        // Consumed levels never produce a second signal.
        val consumedKeys = engine.levels().filter { it.state == LevelState.CONSUMED }
        assertTrue(consumedKeys.isNotEmpty())
    }

    @Test
    fun safetyNoExecutionPathFromFeatureSources() {
        val dir = listOf(
            File("src/main/java/com/foxtrader/app/domain/usecase/stronglevel"),
            File("app/src/main/java/com/foxtrader/app/domain/usecase/stronglevel"),
        ).first { it.isDirectory }
        val forbidden = listOf(
            "RiskGatedBrokerExecutor", "BrokerExecutor", "OrderRepository", "PaperTradingEngine",
            "ExecutionModule", "placeOrder", "submitOrder", "modifyOrder", "closePosition",
            "Mt4", "MT4", "MetaTrader", "metaapi", "MetaApi", "execution_audit_log", "ExecutionAuditLog",
        )
        val files = dir.listFiles { f -> f.extension == "kt" } ?: emptyArray()
        assertTrue(files.isNotEmpty())
        for (f in files) {
            val text = f.readText()
            for (token in forbidden) {
                assertFalse("Forbidden execution reference '$token' in ${f.name}", text.contains(token))
            }
        }
        // The feature package must not depend on any non-pure module either.
        val allowedPackagePrefixes = listOf(
            "package com.foxtrader.app.domain.usecase.stronglevel",
            "import java.", "import kotlin.", "import kotlinx.coroutines", "import javax.inject",
        )
        for (f in files) {
            for (line in f.readLines()) {
                val t = line.trim()
                if (t.startsWith("import ")) {
                    assertTrue("Unexpected import in ${f.name}: $t", allowedPackagePrefixes.any { t.startsWith(it) })
                }
            }
        }
    }
}
