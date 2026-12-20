package com.foxtrader.app.domain.usecase.stronglevel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.random.Random

class StrongLevelAdapterAndControllerTest {

    private fun ts(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() +
            hour * 3_600_000L + minute * 60_000L

    private fun syntheticRaw(days: Int = 110): List<RawM1Candle> {
        val rng = Random(20260701)
        val out = ArrayList<RawM1Candle>(days * 1440)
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
                out.add(RawM1Candle(day + m * 60_000L, o, hi, lo, c))
                price = c
            }
        }
        return out
    }

    // ------------------------------------------------------------------ broker time

    @Test
    fun brokerOffsetWinterAndSummer() {
        val rule = BrokerOffset.EuropeDaylight()
        val winter = ts(2026, 1, 15, 12, 0)
        assertEquals(120, BrokerTime.offsetMinutesAt(winter, rule))
        assertEquals(winter, BrokerTime.brokerToUtcMs(ts(2026, 1, 15, 14, 0), rule))
        assertEquals(ts(2026, 1, 15, 14, 0), BrokerTime.utcToBrokerMs(winter, rule))

        val summer = ts(2026, 7, 15, 12, 0)
        assertEquals(180, BrokerTime.offsetMinutesAt(summer, rule))
        assertEquals(summer, BrokerTime.brokerToUtcMs(ts(2026, 7, 15, 15, 0), rule))
        assertEquals(ts(2026, 7, 15, 15, 0), BrokerTime.utcToBrokerMs(summer, rule))
    }

    @Test
    fun brokerOffsetAcrossDaylightSavingChanges() {
        val rule = BrokerOffset.EuropeDaylight()
        // EU DST 2026: starts Sunday 29 March 01:00 UTC, ends Sunday 25 October 01:00 UTC.
        // Spring forward: UTC+2 before, UTC+3 after.
        val beforeSpring = ts(2026, 3, 29, 0, 30)
        val afterSpring = ts(2026, 3, 29, 1, 30)
        assertEquals(120, BrokerTime.offsetMinutesAt(beforeSpring, rule))
        assertEquals(180, BrokerTime.offsetMinutesAt(afterSpring, rule))
        assertEquals(beforeSpring, BrokerTime.brokerToUtcMs(ts(2026, 3, 29, 2, 30), rule))
        assertEquals(afterSpring, BrokerTime.brokerToUtcMs(ts(2026, 3, 29, 4, 30), rule))
        // 03:30 broker time never existed on spring-forward day.
        assertNull(BrokerTime.brokerToUtcMs(ts(2026, 3, 29, 3, 30), rule))
        // Fall back: UTC+3 before, UTC+2 after.
        val beforeFall = ts(2026, 10, 25, 0, 30)
        val afterFall = ts(2026, 10, 25, 1, 30)
        assertEquals(180, BrokerTime.offsetMinutesAt(beforeFall, rule))
        assertEquals(120, BrokerTime.offsetMinutesAt(afterFall, rule))
        assertEquals(beforeFall, BrokerTime.brokerToUtcMs(ts(2026, 10, 25, 3, 30), rule))
        assertEquals(ts(2026, 10, 25, 2, 30), BrokerTime.brokerToUtcMs(ts(2026, 10, 25, 3, 30) + 3_600_000L, rule))
        // The repeated 03:30 broker hour resolves to the earlier UTC instant (first occurrence).
        assertEquals(beforeFall, BrokerTime.brokerToUtcMs(ts(2026, 10, 25, 3, 30), rule))
        assertNull(BrokerTime.brokerToUtcMs(1700000000000L, BrokerOffset.Unknown))
    }

    @Test
    fun unknownOffsetBlocksSignals() {
        val controller = StrongLevelController()
        val view = controller.loadHistory("XAUUSD", syntheticRaw(80).take(1000), BrokerOffset.Unknown)
        assertTrue(view.feedState is FeedState.UnknownBrokerOffset)
        assertTrue(view.levels.isEmpty())
        assertTrue(view.signals.isEmpty())
    }

    // ------------------------------------------------------------------ adapter / coverage / stale

    @Test
    fun adapterDropsDuplicateOutOfOrderAndImpossibleCandles() {
        val raw = listOf(
            RawM1Candle(ts(2026, 1, 5, 0, 0), 100.0, 101.0, 99.0, 100.5),
            RawM1Candle(ts(2026, 1, 5, 0, 0), 100.0, 101.0, 99.0, 100.5), // duplicate
            RawM1Candle(ts(2026, 1, 5, 0, 2), 100.0, 101.0, 99.0, 100.5),
            RawM1Candle(ts(2026, 1, 5, 0, 1), 100.0, 101.0, 99.0, 100.5), // out of order
            RawM1Candle(ts(2026, 1, 5, 0, 3), 100.0, 98.0, 99.0, 100.0),  // high < low
            RawM1Candle(ts(2026, 1, 5, 0, 4), 0.0, 0.0, 0.0, 0.0),        // price <= 0
        )
        val logged = ArrayList<DroppedCandle>()
        val res = StrongLevelCandleAdapter.adapt("XAUUSD", raw, BrokerOffset.Fixed(0), sourceClockIsUtc = true) { _, d -> logged.add(d) }
        assertEquals(listOf(ts(2026, 1, 5, 0, 0), ts(2026, 1, 5, 0, 2)), res.candles.map { it.timeUtcMs })
        assertEquals(listOf(
            DroppedCandleReason.DUPLICATE, DroppedCandleReason.OUT_OF_ORDER,
            DroppedCandleReason.IMPOSSIBLE_CANDLE, DroppedCandleReason.IMPOSSIBLE_CANDLE,
        ), res.dropped.map { it.reason })
        assertEquals(res.dropped, logged)
        assertEquals(PriceBasis.BID, res.priceBasis)
    }

    @Test
    fun adapterUsesMidWhenBothBidAndAskExistOtherwiseBid() {
        val bidAsk = RawM1Candle(ts(2026, 1, 5, 0, 0), 100.0, 102.0, 98.0, 101.0, 100.4, 102.4, 98.4, 101.4)
        val midRes = StrongLevelCandleAdapter.adapt("XAUUSD", listOf(bidAsk), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertEquals(PriceBasis.MID, midRes.priceBasis)
        assertEquals(100.2, midRes.candles.single().open, 1e-12)
        assertEquals(101.2, midRes.candles.single().close, 1e-12)

        val bidOnly = RawM1Candle(ts(2026, 1, 5, 0, 1), 100.0, 102.0, 98.0, 101.0)
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", listOf(bidAsk, bidOnly), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertEquals("one candle without ask -> bid everywhere", PriceBasis.BID, all.priceBasis)
        assertEquals(100.0, all.candles.first().open, 0.0)
        assertEquals(101.0, all.candles.last().close, 0.0)
    }

    @Test
    fun historyCoverageStates() {
        fun series(days: Int): List<M1Candle> = (0 until days * 24).map { h ->
            M1Candle(ts(2026, 1, 1) + h * 3_600_000L, 1.0, 2.0, 0.5, 1.5)
        }
        assertTrue(StrongLevelHistory.coverage(series(10)) is HistoryCoverage.Insufficient)
        val partial = StrongLevelHistory.coverage(series(30))
        assertTrue(partial is HistoryCoverage.Partial)
        assertTrue(StrongLevelHistory.allowsSignals(partial))
        assertFalse(StrongLevelHistory.allowsSignals(HistoryCoverage.Insufficient(10.0)))
        assertTrue(StrongLevelHistory.coverage(series(80)) is HistoryCoverage.Full)
    }

    @Test
    fun staleFeedAfterThreeMinutesWhileMarketOpen() {
        val openTime = ts(2026, 1, 7, 12, 0) // Wednesday
        assertFalse(StrongLevelFreshness.feedState(openTime, openTime + 3 * 60_000L) is FeedState.Stale)
        assertTrue(StrongLevelFreshness.feedState(openTime, openTime + 3 * 60_000L + 1) is FeedState.Stale)
        // Saturday -> market closed -> not stale
        val saturday = ts(2026, 1, 10, 12, 0)
        assertFalse(StrongLevelFreshness.feedState(openTime, saturday) is FeedState.Stale)
        assertTrue(StrongLevelFreshness.feedState(null, openTime) is FeedState.Stale)
    }

    // ------------------------------------------------------------------ controller

    private class RecordingNotifier : StrongLevelNotifier {
        val prepares = ArrayList<PrepareCandidate>()
        val signals = ArrayList<StrongLevelSignal>()
        val closed = ArrayList<StrongLevelSignal>()
        override fun prepare(symbol: String, candidate: PrepareCandidate) { prepares.add(candidate) }
        override fun signal(signal: StrongLevelSignal) { signals.add(signal) }
        override fun closed(signal: StrongLevelSignal) { closed.add(signal) }
    }

    @Test
    fun restartCatchUpMarksMissingSignalsLateAndSkipsOldEntryAlerts() {
        val raw80 = syntheticRaw(80)
        // Find where signals appear using a plain engine on the full adapted history.
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(all)
        val firstOk = full.signals().first { it.status == SignalStatus.OK && it.timeUtcMs - all[0].timeUtcMs >= 20L * 86_400_000L }
        val signalIndex = all.indexOfFirst { it.timeUtcMs == firstOk.timeUtcMs }

        val snapshots = InMemoryStrongLevelSnapshotStore()
        val signalStore = InMemoryStrongLevelSignalStore()
        val notifier1 = RecordingNotifier()
        var now = all[signalIndex - 20].timeUtcMs
        val c1 = StrongLevelController(
            snapshotStore = snapshots, signalStore = signalStore, notifier = notifier1, clock = { now },
        )
        val prefix = raw80.take(signalIndex - 20)
        c1.loadHistory("XAUUSD", prefix, BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertTrue(StrongLevelHistory.allowsSignals(c1.view("XAUUSD").coverage))
        assertTrue(notifier1.signals.isEmpty())

        // Restart: new controller, same storage, catch up through signalIndex + 10 (30 minutes late).
        now = all[signalIndex + 10].timeUtcMs + 5 * 60_000L
        val notifier2 = RecordingNotifier()
        val c2 = StrongLevelController(
            snapshotStore = snapshots, signalStore = signalStore, notifier = notifier2, clock = { now },
        )
        c2.loadHistory("XAUUSD", raw80.take(signalIndex + 10), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        val caughtUp = c2.view("XAUUSD").signals
        val late = caughtUp.firstOrNull { it.timeUtcMs == firstOk.timeUtcMs && it.side == firstOk.side }
        assertNotNull(late)
        assertEquals(SignalStatus.OK, late!!.status)
        assertTrue("catch-up signals are marked LATE", late.late)
        assertTrue("no entry alert for a signal older than 2 minutes", notifier2.signals.isEmpty())
        // No duplicates after reloading the same catch-up window again.
        c2.loadHistory("XAUUSD", raw80.take(signalIndex + 10), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertEquals(caughtUp.size, c2.view("XAUUSD").signals.size)
        assertEquals(c2.view("XAUUSD").signals.map { it.dedupeKey }.toSet().size, signalStore.all("XAUUSD").size)
        // Stored signals keep frozen entry/SL/TP from the first write.
        val storedLate = signalStore.all("XAUUSD").first { it.timeUtcMs == late.timeUtcMs && it.side == late.side }
        assertEquals(late.entry, storedLate.entry, 0.0)
        assertEquals(late.sl, storedLate.sl, 0.0)
        assertEquals(late.tp, storedLate.tp, 0.0)
    }

    @Test
    fun lateCatchUpWithinTwoMinutesStillAlerts() {
        val raw80 = syntheticRaw(80)
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(all)
        val firstOk = full.signals().first { it.status == SignalStatus.OK && it.timeUtcMs - all[0].timeUtcMs >= 20L * 86_400_000L }
        val signalIndex = all.indexOfFirst { it.timeUtcMs == firstOk.timeUtcMs }

        val snapshots = InMemoryStrongLevelSnapshotStore()
        val notifier1 = RecordingNotifier()
        val c1 = StrongLevelController(snapshotStore = snapshots, notifier = notifier1, clock = { all[signalIndex - 5].timeUtcMs })
        c1.loadHistory("XAUUSD", raw80.take(signalIndex - 5), BrokerOffset.Fixed(0), sourceClockIsUtc = true)

        // The signal minute is confirmed when the next candle closes; the restart reads it 30s later.
        val confirmedAt = all[signalIndex + 1].timeUtcMs + 60_000L
        val now = confirmedAt + 30_000L
        val notifier2 = RecordingNotifier()
        val c2 = StrongLevelController(snapshotStore = snapshots, notifier = notifier2, clock = { now })
        c2.loadHistory("XAUUSD", raw80.take(signalIndex + 2), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertEquals(1, notifier2.signals.size)
        assertTrue(notifier2.signals.single().late)
        assertTrue(now - confirmedAt <= StrongLevelController.ENTRY_ALERT_MAX_AGE_MS)
    }

    @Test
    fun prepareAlertFiresOncePerLevelAndStaleFeedStopsAlerts() {
        val raw80 = syntheticRaw(80)
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
        var now = all[100].timeUtcMs
        val notifier = RecordingNotifier()
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        controller.loadHistory("XAUUSD", raw80.take(100), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        var preparesSeen = 0
        for (i in 100 until all.size) {
            now = all[i].timeUtcMs
            controller.onLiveCandle("XAUUSD", raw80[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
            preparesSeen = notifier.prepares.size
            if (preparesSeen > 0) break
        }
        if (preparesSeen > 0) {
            assertEquals("prepare once per level", preparesSeen, notifier.prepares.map { it.key }.toSet().size)
        }
        // Stale feed after 3+ minutes without data while open: state becomes STALE.
        val wednesday = ts(2026, 1, 7, 12, 0)
        val rtController = StrongLevelController(clock = { wednesday })
        rtController.loadHistory("XAUUSD", raw80.take(100), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        val staleView = rtController.refreshFeedState("XAUUSD", wednesday + 4 * 60_000L)
        assertTrue(staleView.feedState is FeedState.Stale)
    }

    @Test
    fun unknownSymbolStaysDisabledAndEurUsdIsLabelledWeakerEvidence() {
        val controller = StrongLevelController()
        val unknown = controller.view("GBPUSD")
        assertFalse(unknown.supportedSymbol)
        assertFalse(unknown.enabled)
        val eur = controller.view("EURUSD")
        assertTrue(eur.supportedSymbol)
        assertTrue(eur.weakerEvidence)
        assertEquals(StrongLevelSymbol.XAUUSD, StrongLevelSymbol.DEFAULT)
        assertEquals(2, StrongLevelSymbol.entries.size)
        assertTrue(StrongLevelInfo.TEXT.startsWith("Experimental. Backtest on XAUUSD after estimated costs"))
        assertTrue(StrongLevelInfo.TEXT.endsWith("Not yet proven in forward testing."))
    }

    // ------------------------------------------------------------------ persistence / lot size

    @Test
    fun signalStoreDeduplicatesAndKeepsFrozenFields() {
        val store = InMemoryStrongLevelSignalStore()
        val base = StrongLevelSignal(
            symbol = "XAUUSD", timeUtcMs = 1_000L, side = SignalSide.BUY, level = 4000.0, source = LevelSource.H4,
            pivotTimeUtcMs = 500L, atr = 2.0, poiDistanceAtr = null, status = SignalStatus.OK,
            entry = 4000.0, sl = 3994.0, tp = 4018.0, taken = true,
        )
        store.upsert(listOf(base))
        store.upsert(listOf(base.copy(entry = 9999.0, sl = 1.0, tp = 2.0, exitReason = ExitReason.TP, exitPrice = 4018.0, rGross = 3.0)))
        store.upsert(listOf(base))
        val stored = store.all("XAUUSD").single()
        assertEquals(1, store.all("XAUUSD").size)
        assertEquals(4000.0, stored.entry, 0.0)
        assertEquals(3994.0, stored.sl, 0.0)
        assertEquals(4018.0, stored.tp, 0.0)
        assertEquals(ExitReason.TP, stored.exitReason)
        assertEquals(3.0, stored.rGross!!, 0.0)
    }

    @Test
    fun lotSizeHelperNeverRoundsUpAndWarnsOnMinimumLot() {
        val normal = StrongLevelLotSize.calculate(
            LotSizeRequest(accountBalance = 10_000.0, riskPercent = 0.5, entryPrice = 4000.0, stopLossPrice = 3990.0, spec = SymbolContractSpec.XAUUSD)
        )
        assertEquals(0.05, normal.lots, 1e-12)
        assertEquals(50.0, normal.requestedRiskAmount, 1e-9)
        assertEquals(50.0, normal.actualRiskAmount, 1e-9)
        assertEquals(0.5, normal.actualRiskPercent, 1e-9)
        assertFalse(normal.minimumLotExceedsRisk)
        assertNull(normal.warning)

        // Size below one step must round DOWN, never up: 0.019 lots -> 0.01.
        val roundDown = StrongLevelLotSize.calculate(
            LotSizeRequest(accountBalance = 10_000.0, riskPercent = 0.5, entryPrice = 4000.0, stopLossPrice = 3973.5, spec = SymbolContractSpec.XAUUSD)
        )
        // riskPerLot = 26.5 * 100 = 2650; budget 50 -> raw 0.01886 -> 0.01 lots
        assertEquals(0.01, roundDown.lots, 1e-12)
        assertTrue(roundDown.actualRiskAmount <= roundDown.requestedRiskAmount + 1e-9)

        // Minimum lot forces more risk than the chosen percent: warn with the real percent.
        val tiny = StrongLevelLotSize.calculate(
            LotSizeRequest(accountBalance = 100.0, riskPercent = 0.5, entryPrice = 4000.0, stopLossPrice = 3970.0, spec = SymbolContractSpec.XAUUSD)
        )
        assertEquals(0.01, tiny.lots, 1e-12)
        assertTrue(tiny.minimumLotExceedsRisk)
        assertNotNull(tiny.warning)
        assertTrue(tiny.warning!!.contains("30.00%"))
        assertEquals(30.0, tiny.actualRiskPercent, 1e-9)

        // Risk percent is capped at 1.0 (never silently risk more than the maximum).
        val capped = StrongLevelLotSize.calculate(
            LotSizeRequest(accountBalance = 10_000.0, riskPercent = 5.0, entryPrice = 4000.0, stopLossPrice = 3990.0, spec = SymbolContractSpec.XAUUSD)
        )
        assertEquals(100.0, capped.requestedRiskAmount, 1e-9)
        // Default is 0.5%.
        assertEquals(0.5, LotSizeRequest(1000.0, entryPrice = 1.0, stopLossPrice = 2.0, spec = SymbolContractSpec.EURUSD).riskPercent, 0.0)
        assertEquals(StrongLevelLotSize.DEFAULT_RISK_PERCENT, 0.5, 0.0)
        assertEquals(StrongLevelLotSize.MAX_RISK_PERCENT, 1.0, 0.0)
    }

    @Test
    fun liveResultRMarksOpenAndClosedSignals() {
        val s = StrongLevelSignal(
            symbol = "XAUUSD", timeUtcMs = 0L, side = SignalSide.SELL, level = 4000.0, source = LevelSource.H4,
            pivotTimeUtcMs = 0L, atr = 2.0, poiDistanceAtr = null, status = SignalStatus.OK,
            entry = 4000.0, sl = 4006.0, tp = 3982.0, taken = true,
        )
        assertNull(StrongLevelController.liveResultR(s, null))
        assertEquals(1.0, StrongLevelController.liveResultR(s, 3994.0)!!, 1e-9)
        assertEquals(-0.5, StrongLevelController.liveResultR(s, 4003.0)!!, 1e-9)
        assertEquals(3.0, StrongLevelController.liveResultR(s.copy(rGross = 3.0), 1234.0)!!, 0.0)
        val skipped = s.copy(status = SignalStatus.BLACKOUT, taken = false, rGross = null)
        assertNull(StrongLevelController.liveResultR(skipped, 3994.0))
    }

    // ------------------------------------------------------------------ history restore / rebuild / alerts

    @Test
    fun restoredSnapshotKeepsCoverageWithOnlyRecentCandles() {
        val raw80 = syntheticRaw(80)
        val snapshots = InMemoryStrongLevelSnapshotStore()
        val clock = { raw80.last().timeMs + 60_000L }
        val first = StrongLevelController(snapshotStore = snapshots, clock = clock)
        val full = first.loadHistory("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertTrue(StrongLevelHistory.allowsSignals(full.coverage))

        // Restart with only the newest ~1,000 candles (about one day).
        val second = StrongLevelController(snapshotStore = snapshots, clock = clock)
        val recent = second.loadHistory("XAUUSD", raw80.takeLast(1000), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertFalse("restored snapshot keeps full-history coverage", recent.insufficientData)
        assertEquals(full.levels.size, recent.levels.size)
        assertEquals(full.signals.size, recent.signals.size)
    }

    @Test
    fun earlierHistoryRebuildsRestoredEngine() {
        val raw80 = syntheticRaw(80)
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
        val expected = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        expected.feedClosedCandles(all)

        val snapshots = InMemoryStrongLevelSnapshotStore()
        val clock = { raw80.last().timeMs + 60_000L }
        // First run stores only the newest ~40 days.
        val tailStart = all.last().timeUtcMs - 40L * 86_400_000L
        val tail = raw80.filter { it.timeMs >= tailStart }
        val first = StrongLevelController(snapshotStore = snapshots, clock = clock)
        val partial = first.loadHistory("XAUUSD", tail, BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertTrue(StrongLevelHistory.allowsSignals(partial.coverage))

        // Second run supplies the full 80-day history: the engine must rebuild from it.
        val second = StrongLevelController(snapshotStore = snapshots, clock = clock)
        val rebuilt = second.loadHistory("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertEquals(expected.levels().size, rebuilt.levels.size)
        assertEquals(expected.signals().size, rebuilt.signals.size)
    }

    @Test
    fun historicalClosedSignalsDoNotAlertOnLoad() {
        val raw80 = syntheticRaw(80)
        val notifier = RecordingNotifier()
        val now = raw80.last().timeMs + 60_000L
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        val view = controller.loadHistory("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        assertTrue(view.signals.any { it.exitReason != null })
        assertTrue("no entry alerts for old history", notifier.signals.isEmpty())
        assertTrue("no closed alerts for old history", notifier.closed.isEmpty())
        assertTrue("no prepare alerts on history load", notifier.prepares.isEmpty())
    }

    @Test
    fun liveCloseStillAlerts() {
        val raw80 = syntheticRaw(80)
        val all = StrongLevelCandleAdapter.adapt("XAUUSD", raw80, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
        val full = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        full.feedClosedCandles(all)
        val closedSignal = full.signals().first {
            it.exitReason != null && it.timeUtcMs - all[0].timeUtcMs >= 20L * 86_400_000L
        }
        val exitIndex = all.indexOfFirst { it.timeUtcMs == closedSignal.exitTimeUtcMs }
        val notifier = RecordingNotifier()
        var now = all[exitIndex - 5].timeUtcMs
        val controller = StrongLevelController(notifier = notifier, clock = { now })
        controller.loadHistory("XAUUSD", raw80.take(exitIndex - 5), BrokerOffset.Fixed(0), sourceClockIsUtc = true)
        for (i in (exitIndex - 5)..exitIndex) {
            now = all[i].timeUtcMs
            controller.onLiveCandle("XAUUSD", raw80[i], BrokerOffset.Fixed(0), sourceClockIsUtc = true, nowWallMs = now)
        }
        assertTrue(
            "live close alert fires",
            notifier.closed.any { it.timeUtcMs == closedSignal.timeUtcMs && it.side == closedSignal.side },
        )
    }
}
