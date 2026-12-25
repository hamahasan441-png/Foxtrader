package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrHistoryWindow
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SnrOmegaHistoryProviderTest {
    private val step = SnrFixtures.M5
    private val key = SnrSeriesKey(DataProvider.DUKASCOPY.name, "XAUUSD", Timeframe.M5)

    /** Every bar the market ever printed; the last one is still forming at [now]. */
    private val market = SnrFixtures.randomWalk(22_000, seed = 1)
    private val now = market.last().timestamp + step / 2
    private val closed = market.dropLast(1)

    private val selected = MutableStateFlow(DataProvider.DUKASCOPY)
    private val preferences = mockk<AppPreferences> { every { dataProvider } returns selected }
    private val repository = mockk<MarketRepository>()
    private val provider = SnrOmegaHistoryProvider(repository, preferences)
    private var pages = 0

    private fun serve(source: CandleSource = CandleSource.LIVE, before: suspend (Int) -> Unit = {}) {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } coAnswers {
            before(++pages)
            val end = thirdArg<Long>()
            Result.success(SourcedCandles(market.filter { it.timestamp < end }.takeLast(arg(3)), source))
        }
    }

    private fun ready(bars: List<Candle>, at: Long = now): List<Candle> =
        (provider.current(key, bars, at) as SnrHistory.Ready).candles

    @Test
    fun `reading never loads, loading pages back to the fixed start`() = runTest {
        serve()
        assertEquals(SnrHistory.Needed, provider.current(key, closed.takeLast(300), now))
        assertEquals(0, pages)
        provider.load(key, now)
        val history = ready(closed.takeLast(300))
        assertEquals(SnrHistoryWindow.startFor(now, Timeframe.M5), history.first().timestamp)
        assertEquals("the forming bar is left out", closed.last(), history.last())
        assertEquals(history.size, history.distinctBy { it.timestamp }.size)
        assertSame("a tick returns the same list", history, ready(closed.takeLast(300)))
    }

    @Test
    fun `chart bars continue the history without another download`() = runTest {
        serve()
        provider.load(key, now)
        val loaded = pages
        val next = closed + Candle(closed.last().timestamp + step, 1.0, 2.0, 0.5, 1.5, 0.0)
        assertEquals(next.last(), ready(next.takeLast(300)).last())
        assertEquals(loaded, pages)
    }

    @Test
    fun `a gap after a reconnect is filled, not joined over`() = runTest {
        serve()
        val earlier = closed[closed.size - 500].timestamp + step
        provider.load(key, earlier)
        assertEquals("bars are missing", SnrHistory.Needed, provider.current(key, closed.takeLast(100), earlier + 120_000))
        val before = pages
        provider.load(key, now)
        assertEquals("only the missing part", 1, pages - before)
        val history = ready(closed.takeLast(100))
        assertEquals(closed.takeLast(history.size), history)
    }

    @Test
    fun `failure falls back to the chart bars and is not retried on every tick`() = runTest {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } returns Result.failure(Exception("offline"))
        provider.load(key, now)
        val bars = closed.takeLast(300)
        assertEquals(SnrHistory.Short(bars, "offline", retryDue = false), provider.current(key, bars, now + 1_000))
        assertEquals(SnrHistory.Short(bars, "offline", retryDue = true), provider.current(key, bars, now + 61_000))
        serve()
        provider.load(key, now)
        assertTrue(ready(bars).size > bars.size)
    }

    @Test
    fun `sample candles are refused`() = runTest {
        serve(CandleSource.SYNTHETIC)
        provider.load(key, now)
        assertTrue(provider.current(key, closed.takeLast(300), now) is SnrHistory.Short)
    }

    @Test
    fun `a provider switch during a download discards it`() = runTest {
        serve { page -> if (page == 2) selected.value = DataProvider.DERIV }
        provider.load(key, now)
        val result = provider.current(key, closed.takeLast(300), now)
        assertEquals("The data provider changed", (result as SnrHistory.Short).reason)
    }

    @Test
    fun `callers share one download and a cancelled one can be repeated`() = runTest {
        val gate = CompletableDeferred<Unit>()
        serve { gate.await() }
        val first = launch { provider.load(key, now) }
        runCurrent()
        first.cancelAndJoin()
        assertEquals("cancelled is not failed", SnrHistory.Needed, provider.current(key, closed.takeLast(300), now))

        pages = 0
        val both = List(2) { async { provider.load(key, now) } }
        runCurrent()
        gate.complete(Unit)
        both.forEach { it.await() }
        val shared = pages
        provider.clear()
        pages = 0
        provider.load(key, now)
        assertEquals(pages, shared)
    }

    @Test
    fun `series do not see each other`() = runTest {
        serve()
        provider.load(key, now)
        listOf(key.copy(symbol = "EURUSD"), key.copy(timeframe = Timeframe.M15), key.copy(provider = "DERIV")).forEach {
            assertEquals(SnrHistory.Needed, provider.current(it, closed.takeLast(300), now))
        }
    }

    @Test
    fun `a backtest range starts where it was asked to and leaves the chart alone`() = runTest {
        serve()
        val from = market[3_000].timestamp
        val bars = provider.range(key, from, now)
        assertEquals(from, bars.first().timestamp)
        assertEquals("the forming bar is left out", closed.last(), bars.last())
        assertEquals(closed.subList(3_000, closed.size), bars)
        assertEquals("nothing was cached", SnrHistory.Needed, provider.current(key, closed.takeLast(300), now))
    }

    @Test
    fun `a backtest refuses sample prices and gives what a short provider has`() = runTest {
        serve(CandleSource.SYNTHETIC)
        assertTrue(runCatching { provider.range(key, market[0].timestamp, now) }.isFailure)
        pages = 0
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } coAnswers {
            if (++pages > 3) Result.failure(IllegalStateException("no older data"))
            else Result.success(SourcedCandles(market.filter { it.timestamp < thirdArg<Long>() }.takeLast(arg(3)), CandleSource.LIVE))
        }
        val bars = provider.range(key, market[0].timestamp - 1, now)
        assertTrue(bars.size in 10_000 until closed.size)
        assertEquals(closed.last(), bars.last())
    }
}
