package com.foxtrader.app.feature.backtest.presentation

import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.repository.SnrOmegaRepository
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.usecase.backtest.BacktestAnalyticsEngine
import com.foxtrader.app.domain.usecase.backtest.BacktestEngine
import com.foxtrader.app.domain.usecase.calculator.InstrumentTypeResolver
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import com.foxtrader.app.feature.snromega.presentation.SnrOmegaHistoryProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BacktestLabSnrOmegaTest {
    private val dispatcher = StandardTestDispatcher()
    private val config = SnrFixtures.chartOnly
    private val repository = mockk<MarketRepository>(relaxed = true)
    private val reports = ArrayList<SnrReport>()
    private val records = mockk<SnrOmegaRepository> { coEvery { addReport(any()) } answers { reports += firstArg<SnrReport>() } }
    private val preferences = mockk<AppPreferences>(relaxed = true) {
        every { dataProvider } returns MutableStateFlow(DataProvider.DUKASCOPY)
        every { snrOmegaConfig } returns MutableStateFlow(config)
        every { strategyBlueprints } returns MutableStateFlow(emptyList())
        every { consumeRequestedBacktestBlueprintId() } returns null
    }

    /** Ends about now: the Lab reads the clock. The start is moved, the shape is fixed. */
    private val market = SnrFixtures.randomWalk(4_000, seed = 7).let { bars ->
        val shift = System.currentTimeMillis() / SnrFixtures.M5 * SnrFixtures.M5 - bars.last().timestamp
        bars.map { it.copy(timestamp = it.timestamp + shift) }
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun serve(source: CandleSource) {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } coAnswers {
            Result.success(SourcedCandles(market.filter { it.timestamp < thirdArg<Long>() }.takeLast(arg(3)), source))
        }
    }

    private fun lab() = BacktestLabViewModel(
        repository = repository,
        backtestEngine = BacktestEngine(),
        binaryBacktestEngine = mockk(),
        aiScoredBacktestEngine = mockk(),
        analyticsEngine = BacktestAnalyticsEngine(),
        litXModeComparisonRunner = mockk(),
        instrumentTypeResolver = InstrumentTypeResolver(),
        tradeProEngine = mockk(),
        strategyLibrary = mockk(),
        rsiOrderFlowSignalEngine = mockk(),
        amdEngine = mockk(),
        nascentEngine = mockk(),
        liquiditySweepEngine = mockk(),
        virginWickEngine = mockk(),
        apexEngine = mockk(),
        compassEngine = mockk(),
        crucibleEngine = mockk(),
        keystoneEngine = mockk(),
        keystonePeerProvider = mockk(),
        rsiReversalEngine = mockk(),
        smtSignalEngine = mockk(),
        snrOmegaEngine = SnrOmegaEngine(),
        snrHistory = SnrOmegaHistoryProvider(repository, preferences),
        snrRecords = records,
        mtfContextProvider = mockk(),
        scriptEngine = mockk(),
        appPreferences = preferences,
        defaultDispatcher = dispatcher,
    )

    private fun BacktestLabViewModel.select() {
        setStrategy(BacktestStrategyTemplate.SNR_OMEGA)
        setTimeframe(Timeframe.M5)
        setSnrMonths(1)
        setAiScoringEnabled(false)
    }

    @Test
    fun `a run trades the engine's own signals and is stored as an experiment`() = runTest(dispatcher) {
        serve(CandleSource.LIVE)
        val lab = lab()
        advanceUntilIdle()
        lab.select()
        lab.runBacktest()
        advanceUntilIdle()

        val state = lab.uiState.value
        assertNull(state.error)
        val result = state.result!!
        assertTrue(result.trades.isNotEmpty())
        val session = SnrFixtures.session()
        state.replayCandles.forEach(session::append)
        val signals = session.analysis().signals.associateBy { it.timestamp }
        result.trades.forEach { trade ->
            val signal = signals[trade.signalTime]
            assertNotNull("every trade comes from a chart signal", signal)
            assertEquals(signal!!.direction, trade.direction)
            assertTrue("filled after the bar that decided", trade.entryTime > trade.signalTime)
        }
        val report = reports.single()
        assertEquals(result.trades.size.toDouble(), report.metrics.getValue("trades"), 0.0)
        assertEquals(config.version(), report.configVersion)
        assertEquals(report, state.snrReport)
        coVerify(exactly = 0) { records.save(any(), any(), any(), any()) }
    }

    @Test
    fun `generated prices end in an error, not in a result`() = runTest(dispatcher) {
        serve(CandleSource.SYNTHETIC)
        val lab = lab()
        advanceUntilIdle()
        lab.select()
        lab.runBacktest()
        advanceUntilIdle()
        assertNull(lab.uiState.value.result)
        assertEquals("Sample data is not analysed", lab.uiState.value.error)
        assertTrue(reports.isEmpty())
    }
}
