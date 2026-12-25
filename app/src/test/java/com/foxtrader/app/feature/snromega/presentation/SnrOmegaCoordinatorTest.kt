package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.data.alerts.SnrOmegaAlertNotifier
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SignalSource
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.repository.SnrLiveRecord
import com.foxtrader.app.domain.repository.SnrOmegaRepository
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.usecase.ai.MarketExplanation
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import com.foxtrader.app.domain.usecase.snromega.SnrReadiness
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrOmegaCoordinatorTest {
    private val step = SnrFixtures.M5
    private val key = SnrSeriesKey(DataProvider.DUKASCOPY.name, "XAUUSD", Timeframe.M5)
    private val config = SnrFixtures.chartOnly.copy(enabled = true, alertsEnabled = true)

    /** Ends on the bar that confirms a buy at the 96 to 97 support. */
    private val market = SnrFixtures.withSupport().walk(104.0).walk(97.5)
        .bar(97.5, 97.6, 96.8, 97.4).bar(97.4, 98.9, 97.3, 98.8).candles.toList()
    private val now = market.last().timestamp + step + 1_000

    private class Records : SnrOmegaRepository {
        val saved = ArrayList<Pair<SnrOmegaAnalysis, SnrSignal?>>()
        val claimed = HashSet<String>()
        var live: List<SnrLiveRecord> = emptyList()
        override suspend fun save(analysis: SnrOmegaAnalysis, config: SnrOmegaConfig, liveSignal: SnrSignal?, nowMillis: Long) {
            saved += analysis to liveSignal
        }
        override suspend fun claimAlert(signal: SnrSignal, repeatAfterMillis: Long, nowMillis: Long) = claimed.add(signal.id)
        override suspend fun liveSignals(provider: String, symbol: String, timeframe: Timeframe, since: Long) = live
        override suspend fun addReport(report: SnrReport) = Unit
        override suspend fun reports(limit: Int): List<SnrReport> = emptyList()
    }

    private val records = Records()
    private val notifier = mockk<SnrOmegaAlertNotifier>(relaxed = true)
    private val repository = mockk<MarketRepository>()

    private fun coordinator(dispatcher: CoroutineDispatcher): SnrOmegaCoordinator {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } coAnswers {
            Result.success(SourcedCandles(market.filter { it.timestamp < thirdArg<Long>() }.takeLast(arg(3)), CandleSource.LIVE))
        }
        val preferences = mockk<AppPreferences> { every { dataProvider } returns MutableStateFlow(DataProvider.DUKASCOPY) }
        val history = SnrOmegaHistoryProvider(repository, preferences)
        return SnrOmegaCoordinator(SnrOmegaEngine(), history, records, notifier, dispatcher)
    }

    private val TestScope.subject get() = coordinator(StandardTestDispatcher(testScheduler))

    private suspend fun SnrOmegaCoordinator.frame(
        bars: List<Candle> = market,
        vetoed: Boolean = false,
        at: Long = now,
        source: CandleSource = CandleSource.LIVE,
    ) = live(key, bars, source, config, vetoed, at)

    /** The chart holds fewer bars than the history, as on a phone. */
    private val chart = market.takeLast(30)

    @Test
    fun `a frame never waits for history and says that it is loading`() = runTest {
        val subject = subject
        val first = subject.frame(chart)
        assertEquals(SnrFrameStatus.LOADING, first.status)
        assertTrue(first.loadDue)
        assertNull(first.analysis)
        subject.load(key)
        val second = subject.frame(chart)
        assertEquals(SnrFrameStatus.READY, second.status)
        assertTrue(second.historyBars > chart.size)
        assertSame("a tick reuses the analysis", second.analysis, subject.frame(chart).analysis)
    }

    @Test
    fun `sample data is not analysed`() = runTest {
        val frame = subject.frame(source = CandleSource.SYNTHETIC)
        assertEquals(SnrFrameStatus.SAMPLE_DATA, frame.status)
        assertNull(frame.analysis)
    }

    @Test
    fun `an alert waits for the risk veto and is sent once`() = runTest {
        val subject = subject
        subject.load(key)
        val frame = subject.frame(chart)
        assertEquals(SnrReadiness.CONFIRMED_SETUP, frame.verdict?.readiness)
        subject.commit(frame, config, vetoChecked = false, now = now)
        assertEquals("stored at once", frame.verdict?.signal, records.saved.single().second)
        verify(exactly = 0) { notifier.setup(any(), any()) }

        repeat(3) { subject.commit(frame, config, vetoChecked = true, now = now) }
        verify(exactly = 1) { notifier.setup(frame.verdict!!.signal!!, any()) }
        assertEquals(2, records.saved.size)
    }

    @Test
    fun `a vetoed setup is stored but not announced`() = runTest {
        val subject = subject
        subject.load(key)
        val vetoed = subject.rejudge(subject.frame(chart), config, vetoed = true, now = now)
        assertTrue(SnrRejection.RISK_VETO in vetoed.verdict!!.reasons)
        subject.commit(vetoed, config, vetoChecked = true, now = now)
        assertEquals(1, records.saved.size)
        verify(exactly = 0) { notifier.setup(any(), any()) }
    }

    @Test
    fun `no alert when alerts are off or the bar is old`() = runTest {
        val subject = subject
        subject.load(key)
        subject.commit(subject.frame(chart), config.copy(alertsEnabled = false), vetoChecked = true, now = now)
        val late = now + 3 * step
        subject.commit(subject.frame(chart, at = late), config, vetoChecked = true, now = late)
        assertNull("too late to be a live signal", records.saved.last().second)
        verify(exactly = 0) { notifier.setup(any(), any()) }
    }

    @Test
    fun `short history and replay are never stored or announced`() = runTest {
        val subject = subject
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } returns Result.failure(Exception("offline"))
        subject.load(key)
        val short = subject.live(key, market, CandleSource.LIVE, config, vetoed = false)
        assertEquals(SnrFrameStatus.SHORT_HISTORY, short.status)
        assertEquals("offline", short.message)
        val replay = subject.replay(key, market, CandleSource.LIVE, config)
        assertTrue(SnrRejection.HISTORICAL in replay.verdict!!.reasons)
        listOf(short, replay).forEach { subject.commit(it, config, vetoChecked = true, now = now) }
        assertTrue(records.saved.isEmpty())
        verify(exactly = 0) { notifier.setup(any(), any()) }
        assertNull(replay.fusionEvidence())
        assertNull(short.fusionEvidence())
    }

    @Test
    fun `replay shows bar for bar what live showed`() = runTest {
        val subject = subject
        subject.load(key)
        for (end in market.size - 6..market.size) {
            val visible = market.subList(market.size - 30, end)
            val replayed = subject.replay(key, visible, CandleSource.LIVE, config).analysis!!
            val live = SnrFixtures.run(SnrFixtures.Tape().also { it.candles += market.take(end) })
            assertEquals(live.signals.map { it.timestamp to it.entry }, replayed.signals.map { it.timestamp to it.entry })
            assertEquals(live.zones.map { it.lower to it.lifecycle }, replayed.zones.map { it.lower to it.lifecycle })
        }
    }

    @Test
    fun `signals sit on their own candle, not on the engine's bar number`() = runTest {
        val subject = subject
        subject.load(key)
        val drawn = subject.frame(chart).chartSignals(chart, chart.lastIndex).single()
        assertEquals(SignalSource.SNR_OMEGA, drawn.source)
        assertEquals(chart.lastIndex, drawn.barIndex)
        assertEquals(chart.last().timestamp, drawn.timestamp)
        assertTrue(drawn.isLive)
        val older = chart.dropLast(1)
        assertTrue("no candle, no arrow", subject.frame(chart).chartSignals(older, older.lastIndex).isEmpty())
    }

    @Test
    fun `an announced signal stays as it was told after the settings change`() = runTest {
        val subject = subject
        val told = SnrLiveRecord(
            com.foxtrader.app.domain.model.Direction.BULLISH, chart.last().timestamp, 98.8, 90.0, 110.0, 77,
            "SUPPORT_REVERSAL", "m", "cfg-old", null,
        )
        records.live = listOf(told)
        subject.load(key)
        val drawn = subject.frame(chart).chartSignals(chart, chart.lastIndex).single()
        assertEquals(90.0, drawn.sl, 0.0)
        assertEquals("cfg-old", drawn.variant)
    }

    @Test
    fun `the unproven model does not vote and the explanation says so`() = runTest {
        val subject = subject
        subject.load(key)
        val frame = subject.frame(chart)
        assertFalse(frame.fusionEvidence()!!.mayVote)
        val base = MarketExplanation.insufficient("XAUUSD", Timeframe.M5, 0)
        val note = base.withSnrOmega(frame).mentorNotes.last()
        assertTrue(note, "not a probability" in note && "does not affect the decision" in note)
        assertSame(base, base.withSnrOmega(null))
    }
}
