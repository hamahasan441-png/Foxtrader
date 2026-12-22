package com.foxtrader.app.feature.sweephunter.presentation

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.data.highwin.HighWinSettingsStore
import com.foxtrader.app.data.sweephunter.SweepHunterStorage
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.sweephunter.SweepMode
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class SweepHunterViewModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val provider = MutableStateFlow(DataProvider.DUKASCOPY)
    private val repository = mockk<MarketRepository>()
    private val saved = HashMap<String, Any?>()

    private fun walk(count: Int, stepMs: Long, move: Double, seed: Int): List<Candle> {
        val end = System.currentTimeMillis() / stepMs * stepMs
        val rng = Random(seed)
        var price = 24_000.0
        return List(count) { i ->
            val close = price + rng.nextDouble(-1.0, 1.02) * move
            Candle(end - (count - i) * stepMs, price, maxOf(price, close) + move / 4, minOf(price, close) - move / 4, close, 1.0)
                .also { price = close }
        }
    }

    private val m15 = walk(17_000, 15 * 60_000L, 20.0, 1)
    private val d1 = walk(600, 86_400_000L, 150.0, 2)

    private fun serve(source: CandleSource = CandleSource.LIVE, fails: Boolean = false) {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } answers {
            val candles = if (secondArg<Timeframe>() == Timeframe.D1) d1 else m15
            if (fails) {
                Result.failure(IllegalStateException("No connection"))
            } else {
                Result.success(SourcedCandles(candles.filter { it.timestamp < thirdArg<Long>() }.takeLast(arg(3)), source))
            }
        }
    }

    private fun storage(): SweepHunterStorage {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putStringSet(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        every { editor.apply() } returns Unit
        val prefs = mockk<SharedPreferences>()
        every { prefs.edit() } returns editor
        @Suppress("UNCHECKED_CAST")
        every { prefs.getStringSet(any(), any()) } answers { saved[firstArg()] as Set<String>? }
        val context = mockk<Context>()
        every { context.filesDir } returns folder.root
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return SweepHunterStorage(context)
    }

    private fun TestScope.run(): SweepHunterState {
        val account = mockk<HighWinSettingsStore>()
        every { account.settings } returns MutableStateFlow(HighWinSettings())
        val preferences = mockk<AppPreferences>()
        every { preferences.dataProvider } returns provider
        val vm = SweepHunterViewModel(repository, storage(), account, preferences, dispatcher)
        vm.start("DEUIDXEUR")
        testScheduler.advanceTimeBy(60_000L)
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
    fun loadsItsOwnCandlesAndKeepsTradesOffline() = runTest(dispatcher) {
        serve()
        val online = run()
        assertEquals(15_000, online.m15.candles)
        assertEquals(600, online.d1.candles)
        assertEquals(SweepMode.entries.toSet(), online.analysis.histories.keys)
        assertTrue(online.analysis.trades(setOf(SweepMode.SWING)).count { it.r != null } > 100)
        assertTrue(online.analysis.watches.isNotEmpty())

        serve(fails = true)
        val offline = run()
        assertEquals(online.analysis.histories, offline.analysis.histories)
        assertEquals("No connection", offline.m15.error)
        assertTrue("no live levels without candles", offline.analysis.watches.isEmpty())
    }

    @Test
    fun sampleDataIsNeverAnalysedAndProvidersNeverMix() = runTest(dispatcher) {
        serve(source = CandleSource.SYNTHETIC)
        assertTrue(run().analysis.histories.isEmpty())
        serve()
        run()
        serve(fails = true)
        provider.value = DataProvider.BINANCE
        assertTrue(run().analysis.histories.isEmpty())
    }

    @Test
    fun theChosenModesSurviveARestart() {
        assertEquals(SweepMode.entries.toSet(), storage().modes.value)
        storage().setModes(setOf(SweepMode.PRIME))
        assertEquals(setOf(SweepMode.PRIME), storage().modes.value)
    }
}
