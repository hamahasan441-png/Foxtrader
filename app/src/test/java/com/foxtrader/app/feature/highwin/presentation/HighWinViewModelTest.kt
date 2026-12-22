package com.foxtrader.app.feature.highwin.presentation

import android.content.Context
import com.foxtrader.app.data.highwin.HighWinSettingsStore
import com.foxtrader.app.data.highwin.HighWinStorage
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.highwin.HighWinMode
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class HighWinViewModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val provider = MutableStateFlow(DataProvider.DUKASCOPY)
    private val repository = mockk<MarketRepository>()
    private val requests = ArrayList<Pair<Timeframe, Int>>()

    /** One market that trades around the clock: a random walk of M1 candles, 50 days long. */
    private val minutes: List<Candle> = run {
        val end = System.currentTimeMillis() / DAY * DAY
        val rng = Random(2)
        var price = 24_000.0
        List(50 * 1440) { i ->
            val close = price + rng.nextDouble(-1.0, 1.0) * 6
            val c = Candle(end - 50 * DAY + i * 60_000L, price, maxOf(price, close) + 1, minOf(price, close) - 1, close, 1.0)
            price = close
            c
        }
    }

    private fun series(timeframe: Timeframe): List<Candle> = when (timeframe) {
        Timeframe.D1 -> {
            val end = System.currentTimeMillis() / DAY * DAY
            val rng = Random(4)
            var price = 10_000.0
            List(600) { i ->
                val close = price + rng.nextDouble(-1.0, 1.1) * 90
                val c = Candle(end - (600 - i) * DAY, price, maxOf(price, close) + 20, minOf(price, close) - 20, close, 1.0)
                price = close
                c
            }
        }
        else -> minutes.groupBy { timeframe.barOpenMillis(it.timestamp) }.map { (time, m) ->
            Candle(time, m.first().open, m.maxOf { it.high }, m.minOf { it.low }, m.last().close, 1.0)
        }
    }

    private fun serve(source: CandleSource = CandleSource.LIVE, pageSize: Int = 5_000, fails: (Timeframe) -> Boolean = { false }) {
        val all = Timeframe.entries.filter { it in setOf(Timeframe.M1, Timeframe.M5, Timeframe.D1) }.associateWith { series(it) }
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } answers {
            val timeframe = secondArg<Timeframe>()
            val before = thirdArg<Long>()
            val limit = arg<Int>(3)
            requests += timeframe to limit
            if (fails(timeframe)) {
                Result.failure(IllegalStateException("No $timeframe here"))
            } else {
                Result.success(SourcedCandles(all.getValue(timeframe).filter { it.timestamp < before }.takeLast(minOf(limit, pageSize)), source))
            }
        }
    }

    private fun viewModel(): HighWinViewModel {
        val context = mockk<Context>()
        every { context.filesDir } returns folder.root
        val store = mockk<HighWinSettingsStore>()
        every { store.settings } returns MutableStateFlow(HighWinSettings())
        val preferences = mockk<AppPreferences>()
        every { preferences.dataProvider } returns provider
        return HighWinViewModel(repository, HighWinStorage(context), store, preferences, dispatcher)
    }

    /** Runs the indicator for a while, then stops it so the test can end. */
    private fun TestScope.run(symbol: String = "DEUIDXEUR", ms: Long = 60_000L): HighWinState {
        val vm = viewModel()
        vm.start(symbol)
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
        vm.stop()
        testScheduler.runCurrent()
        return vm.state.value
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun loadsItsOwnCandlesAndResolvesEveryMode() = runTest(dispatcher) {
        serve()
        val state = run()
        assertEquals("DEUIDXEUR", state.symbol)
        assertEquals(50 * 288, state.m5.candles)
        assertEquals(600, state.d1.candles)
        assertEquals(listOf("M15", "H1", "H4", "D1"), state.trends.map { it.timeframe })
        HighWinMode.entries.forEach { mode ->
            val trades = state.history(mode)!!.trades
            assertTrue("$mode finds trades", trades.isNotEmpty())
            assertTrue("$mode has results", trades.any { it.r != null })
        }
    }

    @Test
    fun aProviderWithSmallPagesGivesTheSameTrades() = runTest(dispatcher) {
        serve()
        val whole = run()
        folder.root.deleteRecursively()
        folder.root.mkdirs()
        serve(pageSize = 1_000)
        val paged = run()
        assertEquals(whole.m5.candles, paged.m5.candles)
        assertEquals(whole.breakouts, paged.breakouts)
        assertEquals(whole.dip, paged.dip)
    }

    @Test
    fun recordedTradesAreShownAgainWithoutANetwork() = runTest(dispatcher) {
        serve()
        val before = run()
        serve(fails = { true })
        val offline = run()
        HighWinMode.entries.forEach { assertEquals(before.history(it), offline.history(it)) }
        assertEquals("No M5 here", offline.m5.error)
    }

    @Test
    fun withoutM1TheM5CandlesDecideAfterSomeTries() = runTest(dispatcher) {
        serve(fails = { it == Timeframe.M1 })
        val state = run()
        val trades = state.breakouts.half!!.trades
        assertTrue(trades.isNotEmpty() && trades.all { it.isOpen })
        assertNotNull(state.dip.history)
    }

    @Test
    fun sampleDataIsNeverAnalysed() = runTest(dispatcher) {
        serve(source = CandleSource.SYNTHETIC)
        val state = run()
        assertEquals(0, state.m5.candles)
        assertTrue(state.m5.error!!.contains("real data provider"))
        assertTrue(state.trades(HighWinMode.entries.toSet()).isEmpty())
    }

    @Test
    fun aNewProviderStartsItsOwnRecord() = runTest(dispatcher) {
        serve()
        val vm = viewModel()
        vm.start("DEUIDXEUR")
        testScheduler.advanceTimeBy(60_000L)
        assertTrue(vm.state.value.breakouts.half!!.trades.isNotEmpty())
        serve(fails = { true })
        provider.value = DataProvider.BINANCE
        testScheduler.runCurrent()
        assertTrue(vm.state.value.trades(HighWinMode.entries.toSet()).isEmpty())
        vm.stop()
        testScheduler.runCurrent()
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
