package com.foxtrader.app.domain.usecase.stronglevel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.random.Random

/**
 * Live signals and signal history under real feed timing:
 * - a candle is delivered only after it closed (about 1 second later),
 * - a touch at minute j is confirmed when minute j + 1 closes,
 * - signals already shown never change or disappear, even after a rebuild.
 */
class StrongLevelLiveAndHistoryTest {

    private fun ts(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun syntheticRaw(days: Int = 80, seed: Int = 20260701): List<RawM1Candle> {
        val rng = Random(seed)
        val out = ArrayList<RawM1Candle>(days * 1440)
        val start = ts(2026, 1, 5)
        var price = 4000.0
        for (d in 0 until days) {
            val day = start + d * 86_400_000L
            if (Instant.ofEpochMilli(day).atZone(ZoneOffset.UTC).dayOfWeek.value >= 6) continue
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
                out.add(RawM1Candle(day + m * 60_000L, o, hi, lo, c))
                price = c
            }
        }
        return out
    }

    private fun adapt(raw: List<RawM1Candle>): List<M1Candle> =
        StrongLevelCandleAdapter.adapt("XAUUSD", raw, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles

    private class RecordingNotifier : StrongLevelNotifier {
        val prepares = ArrayList<PrepareCandidate>()
        val signals = ArrayList<StrongLevelSignal>()
        val closed = ArrayList<StrongLevelSignal>()
        override fun prepare(symbol: String, candidate: PrepareCandidate) { prepares.add(candidate) }
        override fun signal(signal: StrongLevelSignal) { signals.add(signal) }
        override fun closed(signal: StrongLevelSignal) { closed.add(signal) }
    }

    /** Close time of an M1 candle plus the usual one-second delivery delay. */
    private fun deliveredAt(c: M1Candle): Long = c.timeUtcMs + 60_000L + 1_000L

    private fun isWeekdaySession(timeMs: Long): Boolean {
        val z = Instant.ofEpochMilli(timeMs).atZone(ZoneOffset.UTC)
        return z.dayOfWeek.value in 1..4 && z.hour in 1..19
    }

    /** First OK signal at least 20 days into the data, on a Monday-Thursday session hour. */
    private fun firstLiveCandidate(all: List<M1Candle>): Pair<StrongLevelSignal, Int> {
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(all)
        val s = full.signals().first {
            it.status == SignalStatus.OK &&
                it.timeUtcMs - all[0].timeUtcMs >= 20L * 86_400_000L &&
                isWeekdaySession(it.timeUtcMs)
        }
        val index = all.indexOfFirst { it.timeUtcMs == s.timeUtcMs }
        // The confirming candle must directly follow the touch minute.
        assertEquals(s.timeUtcMs + 60_000L, all[index + 1].timeUtcMs)
        return s to index
    }

    // ------------------------------------------------------------------ live alerts

    @Test
    fun liveEntryAlertFiresWhenCandlesArriveAfterTheyClose() {
        val raw = syntheticRaw()
        val all = adapt(raw)
        val (target, idx) = firstLiveCandidate(all)

        var now = deliveredAt(all[idx - 31])
        val notifier = RecordingNotifier()
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        controller.loadHistory("XAUUSD", raw.take(idx - 30), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        for (i in (idx - 30)..(idx + 5)) {
            now = deliveredAt(all[i])
            controller.onLiveCandle("XAUUSD", raw[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        }

        val alerted = notifier.signals.filter { it.dedupeKey == target.dedupeKey }
        assertEquals("exactly one live entry alert", 1, alerted.size)
        assertFalse("a live signal is not LATE", alerted.single().late)
        assertEquals(target.entry, alerted.single().entry, 0.0)
        val shown = controller.view("XAUUSD").signals.single { it.dedupeKey == target.dedupeKey }
        assertEquals(target.copy(taken = shown.taken, exitTimeUtcMs = shown.exitTimeUtcMs, exitPrice = shown.exitPrice,
            exitReason = shown.exitReason, rGross = shown.rGross), shown)
    }

    @Test
    fun deliveredCandleClearsStaleSoTheConfirmingAlertIsNotLost() {
        val raw = syntheticRaw()
        val all = adapt(raw)
        val (target, idx) = firstLiveCandidate(all)

        var now = deliveredAt(all[idx - 31])
        val notifier = RecordingNotifier()
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        controller.loadHistory("XAUUSD", raw.take(idx - 30), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        for (i in (idx - 30) until idx) {
            now = deliveredAt(all[i])
            controller.onLiveCandle("XAUUSD", raw[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        }
        // The feed stalls for just over 3 minutes: STALE.
        now += 3 * 60_000L + 1_000L
        assertTrue(controller.refreshFeedState("XAUUSD", now).feedState is FeedState.Stale)

        // Catch-up then delivers the touch minute and its confirming minute together,
        // 63 seconds after the confirming minute closed.
        now += 1_000L
        controller.onLiveCandle("XAUUSD", raw[idx], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        val view = controller.onLiveCandle("XAUUSD", raw[idx + 1], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        assertTrue(view.feedState is FeedState.Live)
        assertEquals(1, notifier.signals.count { it.dedupeKey == target.dedupeKey })
    }

    @Test
    fun catchUpOlderThanTwoMinutesShowsTheSignalButDoesNotAlert() {
        val raw = syntheticRaw()
        val all = adapt(raw)
        val (target, idx) = firstLiveCandidate(all)

        var now = deliveredAt(all[idx - 31])
        val notifier = RecordingNotifier()
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        controller.loadHistory("XAUUSD", raw.take(idx - 30), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        // Nothing arrives until 3 minutes after the confirming minute closed.
        now = all[idx + 1].timeUtcMs + 60_000L + 3 * 60_000L
        for (i in (idx - 30)..(idx + 1)) {
            controller.onLiveCandle("XAUUSD", raw[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        }
        assertTrue(controller.view("XAUUSD").signals.any { it.dedupeKey == target.dedupeKey })
        assertTrue(notifier.signals.none { it.dedupeKey == target.dedupeKey })
    }

    // ------------------------------------------------------------------ history stays

    @Test
    fun rebuildFromLongerHistoryKeepsEverySignalAlreadyShownAndNeverAlertsTwice() {
        val raw = syntheticRaw()
        val all = adapt(raw)
        val tailStart = all.last().timeUtcMs - 40L * 86_400_000L
        val tail = raw.filter { it.timeMs >= tailStart }
        val tailCandles = adapt(tail)
        // A live signal inside the tail, at least 16 days in so the tail run can signal.
        val tailEngine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        tailEngine.feedClosedCandles(tailCandles)
        val liveTarget = tailEngine.signals().first {
            it.status == SignalStatus.OK && it.timeUtcMs - tailStart >= 16L * 86_400_000L && isWeekdaySession(it.timeUtcMs)
        }
        val liveIdx = tailCandles.indexOfFirst { it.timeUtcMs == liveTarget.timeUtcMs }

        val snapshots = InMemoryStrongLevelSnapshotStore()
        val store = InMemoryStrongLevelSignalStore()
        val notifier1 = RecordingNotifier()
        var now = deliveredAt(tailCandles[liveIdx - 11])
        val first = StrongLevelController(snapshotStore = snapshots, signalStore = store, notifier = notifier1, clock = { now })
        first.loadHistory("XAUUSD", tail.take(liveIdx - 10), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        for (i in (liveIdx - 10)..(liveIdx + 1)) {
            now = deliveredAt(tailCandles[i])
            first.onLiveCandle("XAUUSD", tail[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        }
        assertEquals(1, notifier1.signals.count { it.dedupeKey == liveTarget.dedupeKey })
        val shownBefore = first.view("XAUUSD").signals
        assertTrue(shownBefore.size >= 3)

        // Restart moments later with the full 80-day history: the engine is rebuilt.
        val notifier2 = RecordingNotifier()
        val second = StrongLevelController(snapshotStore = snapshots, signalStore = store, notifier = notifier2, clock = { now })
        val shownAfter = second.loadHistory(
            "XAUUSD",
            raw.filter { it.timeMs <= tailCandles[liveIdx + 1].timeUtcMs },
            BrokerOffset.Fixed(0),
            sourceClockIsUtc = true,
        ).signals
        val afterByKey = shownAfter.associateBy { it.dedupeKey }
        for (s in shownBefore) {
            val a = afterByKey[s.dedupeKey]
            assertNotNull("signal ${s.dedupeKey} disappeared after the rebuild", a)
            assertEquals("status of ${s.dedupeKey}", s.status, a!!.status)
            assertEquals(s.side, a.side)
            assertEquals(s.level, a.level, 0.0)
            assertEquals(s.entry, a.entry, 0.0)
            assertEquals(s.sl, a.sl, 0.0)
            assertEquals(s.tp, a.tp, 0.0)
            assertEquals(s.taken, a.taken)
            if (s.exitReason != null) {
                assertEquals(s.exitReason, a.exitReason)
                assertEquals(s.exitTimeUtcMs, a.exitTimeUtcMs)
            }
        }
        assertTrue("no second alert for a signal already alerted", notifier2.signals.none { it.dedupeKey == liveTarget.dedupeKey })
        // Signals the longer history adds inside the span already covered were never available live.
        val backfilled = shownAfter.filter { a -> a.timeUtcMs >= tailCandles.first().timeUtcMs && shownBefore.none { it.dedupeKey == a.dedupeKey } }
        assertTrue(backfilled.all { it.late })
        // The history survives another restart with the same storage.
        val third = StrongLevelController(snapshotStore = snapshots, signalStore = store, clock = { now })
        assertTrue(third.view("XAUUSD").signals.map { it.dedupeKey }.containsAll(shownBefore.map { it.dedupeKey }))
    }

    @Test
    fun orphanedOpenTradeIsClosedWithTheEngineExitRule() {
        val raw = syntheticRaw()
        val all = adapt(raw)
        val t = all[all.size / 2]
        val atr = 0.5 / 3.0 // SL distance = slAtr * atr = 0.5
        val orphan = StrongLevelSignal(
            symbol = "XAUUSD", timeUtcMs = t.timeUtcMs, side = SignalSide.BUY, level = t.close, source = LevelSource.H4,
            pivotTimeUtcMs = t.timeUtcMs - 86_400_000L, atr = atr, poiDistanceAtr = null, status = SignalStatus.OK,
            entry = t.close, sl = t.close - 0.5, tp = t.close + 1_000.0, taken = true,
        )
        val store = InMemoryStrongLevelSignalStore()
        store.upsert(listOf(orphan))
        val notifier = RecordingNotifier()
        val controller = StrongLevelController(signalStore = store, notifier = notifier, clock = { deliveredAt(all.last()) })
        controller.loadHistory("XAUUSD", raw, BrokerOffset.Fixed(0), sourceClockIsUtc = true)

        val hit = all.first { it.timeUtcMs > t.timeUtcMs && it.low <= orphan.sl }
        val expectedPx = if (hit.open < orphan.sl) hit.open else orphan.sl
        val closed = controller.view("XAUUSD").signals.single { it.dedupeKey == orphan.dedupeKey }
        assertEquals(ExitReason.SL, closed.exitReason)
        assertEquals(hit.timeUtcMs, closed.exitTimeUtcMs)
        assertEquals(expectedPx, closed.exitPrice!!, 1e-12)
        assertEquals((expectedPx - orphan.entry) / 0.5, closed.rGross!!, 1e-9)
        assertEquals("the outcome is persisted", ExitReason.SL, store.all("XAUUSD").single { it.dedupeKey == orphan.dedupeKey }.exitReason)
        assertTrue("an old orphan close does not alert", notifier.closed.none { it.dedupeKey == orphan.dedupeKey })
    }

    // ------------------------------------------------------------------ merge rule

    @Test
    fun firstRecordWinsAndOnlyAMissingOutcomeIsAdded() {
        val first = StrongLevelSignal(
            symbol = "XAUUSD", timeUtcMs = 1_000L, side = SignalSide.SELL, level = 4000.0, source = LevelSource.D1,
            pivotTimeUtcMs = 500L, atr = 2.0, poiDistanceAtr = null, status = SignalStatus.OK,
            entry = 4000.0, sl = 4006.0, tp = 3982.0, taken = true,
        )
        // A rebuild says the same minute was CONCURRENT at another level: what was shown stays.
        val rebuilt = first.copy(status = SignalStatus.CONCURRENT, taken = false, level = 4001.0, entry = 4001.0)
        assertEquals(first, StrongLevelSignalHistory.mergeRecord(first, rebuilt))

        val tp = first.copy(exitTimeUtcMs = 9_000L, exitPrice = 3982.0, exitReason = ExitReason.TP, rGross = 3.0)
        val withTp = StrongLevelSignalHistory.mergeRecord(first, tp)
        assertEquals(ExitReason.TP, withTp.exitReason)
        assertEquals(9_000L, withTp.exitTimeUtcMs)

        // A recorded exit is kept: a later, different outcome never replaces it.
        val sl = first.copy(exitTimeUtcMs = 5_000L, exitPrice = 4006.0, exitReason = ExitReason.SL, rGross = -1.0)
        assertEquals(withTp, StrongLevelSignalHistory.mergeRecord(withTp, sl))
        assertTrue(StrongLevelSignalHistory.mergeRecord(withTp, sl.copy(late = true)).late)

        // A signal first shown as skipped never gains a trade outcome.
        val skipped = first.copy(status = SignalStatus.BLACKOUT, taken = false)
        assertNull(StrongLevelSignalHistory.mergeRecord(skipped, tp).exitReason)

        val merged = StrongLevelSignalHistory.merge(
            stored = listOf(withTp, skipped.copy(timeUtcMs = 500L, side = SignalSide.BUY)),
            engine = listOf(rebuilt, first.copy(timeUtcMs = 2_000L)),
        )
        assertEquals(listOf(500L, 1_000L, 2_000L), merged.map { it.timeUtcMs })
        assertEquals(withTp, merged[1])
    }

    // ------------------------------------------------------------------ closed candles

    @Test
    fun newestCandleIsClosedOnlyWhenTheFeedMovedOnOrAfterTheGrace() {
        val t0 = ts(2026, 1, 7) + 12 * 3_600_000L
        val times = listOf(t0, t0 + 60_000L, t0 + 120_000L)
        fun closed(now: Long, list: List<Long> = times) = StrongLevelClosedCandles.select(list, now) { it }

        // The forming minute t0+120s is never fed while it is still open.
        assertEquals(listOf(t0, t0 + 60_000L), closed(t0 + 150_000L))
        // A device clock a few seconds fast must not close it at "t0+180s" either.
        assertEquals(listOf(t0, t0 + 60_000L), closed(t0 + 180_000L + 5_000L))
        // With no newer candle, it is closed once its minute ended at least 10 seconds ago.
        assertEquals(times, closed(t0 + 180_000L + StrongLevelClosedCandles.DEFAULT_GRACE_MS))
        // A newer candle proves the previous minute is complete even on a slow clock.
        assertEquals(listOf(t0, t0 + 60_000L), closed(t0 + 90_000L))
        assertTrue(closed(t0, emptyList()).isEmpty())

        assertEquals(t0, StrongLevelClosedCandles.lastSurelyClosedOpenTime(t0 + 70_000L))
        assertEquals(t0 - 60_000L, StrongLevelClosedCandles.lastSurelyClosedOpenTime(t0 + 69_999L))
    }
}
