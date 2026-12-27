package com.foxtrader.app.feature.chart.presentation

import com.foxtrader.app.data.remote.websocket.MarketWebSocket
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChartDataControllerStitchTest {

    private val step = 60_000L

    private fun bars(fromIndex: Int, toIndexExclusive: Int): List<Candle> =
        (fromIndex until toIndexExclusive).map { i ->
            val p = 1.0 + i * 0.0001
            Candle(i * step, p, p + 0.0002, p - 0.0002, p + 0.0001, 10.0)
        }

    private fun assertGapFree(candles: List<Candle>, first: Int, last: Int) {
        assertEquals("size", last - first + 1, candles.size)
        candles.forEachIndexed { k, c -> assertEquals("bar $k", (first + k) * step, c.timestamp) }
    }

    @Test
    fun `bars leaving the live window stay on the chart after history was loaded`() = runTest(UnconfinedTestDispatcher()) {
        val window = MutableStateFlow(SourcedCandles(bars(100, 200), CandleSource.LIVE))
        val repository = mockk<MarketRepository>(relaxed = true)
        every { repository.observeSourcedCandles(any(), any()) } returns window
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } returns
            Result.success(SourcedCandles(bars(50, 100), CandleSource.LIVE))
        val socket = mockk<MarketWebSocket>(relaxed = true)

        val controller = ChartDataController(
            repository = repository,
            webSocket = socket,
            scope = backgroundScope,
            onMergedCandlesChanged = { _, _ -> },
            onUpsertTick = { _, _, _, _ -> },
        )
        controller.symbolFlow.value = "EURUSD"
        controller.timeframeFlow.value = Timeframe.M1
        controller.observeMarket()
        advanceUntilIdle()
        controller.loadOlderHistory { _, _, _ -> }
        advanceUntilIdle()
        assertGapFree(controller.mergedVisibleCandles, 50, 199)

        // Room keeps the newest 100 bars: each live bar pushes one out.
        window.value = SourcedCandles(bars(101, 201), CandleSource.LIVE)
        advanceUntilIdle()
        window.value = SourcedCandles(bars(103, 203), CandleSource.LIVE)
        advanceUntilIdle()

        assertGapFree(controller.mergedVisibleCandles, 50, 202)
    }

    @Test
    fun `a refresh that moves the window back does not duplicate bars`() = runTest(UnconfinedTestDispatcher()) {
        val window = MutableStateFlow(SourcedCandles(bars(100, 200), CandleSource.LIVE))
        val repository = mockk<MarketRepository>(relaxed = true)
        every { repository.observeSourcedCandles(any(), any()) } returns window
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } returns
            Result.success(SourcedCandles(bars(50, 100), CandleSource.LIVE))
        val socket = mockk<MarketWebSocket>(relaxed = true)

        val controller = ChartDataController(repository, socket, backgroundScope, { _, _ -> }, { _, _, _, _ -> })
        controller.observeMarket()
        advanceUntilIdle()
        controller.loadOlderHistory { _, _, _ -> }
        advanceUntilIdle()

        // Gap repair replaced the series with a wider window.
        window.value = SourcedCandles(bars(80, 201), CandleSource.LIVE)
        advanceUntilIdle()

        assertGapFree(controller.mergedVisibleCandles, 50, 200)
    }
}
