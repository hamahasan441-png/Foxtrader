package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import com.foxtrader.app.domain.usecase.snromega.SnrValidation
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SnrOmegaScannerTest {
    /** Ends on the bar that confirms a buy at the 96 to 97 support. */
    private val market = SnrFixtures.withSupport().walk(104.0).walk(97.5)
        .bar(97.5, 97.6, 96.8, 97.4).bar(97.4, 98.9, 97.3, 98.8).candles.toList()
    private val now = market.last().timestamp + SnrFixtures.M5 + 1_000
    private val settings = MutableStateFlow(SnrFixtures.chartOnly.copy(enabled = true))
    private val repository = mockk<MarketRepository>()
    private val preferences = mockk<AppPreferences> {
        every { dataProvider } returns MutableStateFlow(DataProvider.DUKASCOPY)
        every { snrOmegaConfig } returns settings
    }

    private fun serve(source: CandleSource = CandleSource.LIVE) {
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } coAnswers {
            Result.success(SourcedCandles(market.filter { it.timestamp < thirdArg<Long>() }.takeLast(arg(3)), source))
        }
    }

    private fun TestScope.scanner() = SnrOmegaScanner(
        SnrOmegaEngine(), SnrOmegaHistoryProvider(repository, preferences), preferences, StandardTestDispatcher(testScheduler),
    )

    @Test
    fun `a setup on the bar that just closed is reported with its proof`() = runTest {
        serve()
        val hit = scanner().scan("EURUSD", Timeframe.M5, now)!!
        assertEquals(Direction.BULLISH, hit.signal.direction)
        assertEquals(market.last().timestamp, hit.signal.timestamp)
        assertEquals(SnrValidation.UNTESTED, hit.card.validation)
    }

    @Test
    fun `an old setup is not offered as a new one`() = runTest {
        serve()
        assertNull(scanner().scan("EURUSD", Timeframe.M5, now + 50 * SnrFixtures.M5))
    }

    @Test
    fun `switched off means no download`() = runTest {
        serve()
        settings.value = settings.value.copy(enabled = false)
        assertNull(scanner().scan("EURUSD", Timeframe.M5, now))
        coVerify(exactly = 0) { repository.loadOlderCandles(any(), any(), any(), any()) }
    }

    @Test
    fun `sample prices and a failing provider give nothing`() = runTest {
        serve(CandleSource.SYNTHETIC)
        assertNull(scanner().scan("EURUSD", Timeframe.M5, now))
        coEvery { repository.loadOlderCandles(any(), any(), any(), any()) } returns Result.failure(IllegalStateException("offline"))
        assertNull(scanner().scan("EURUSD", Timeframe.M5, now))
    }
}
