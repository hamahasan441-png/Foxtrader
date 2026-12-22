package com.foxtrader.app.domain.usecase.highwin

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.data.highwin.HighWinSettingsStore
import com.foxtrader.app.data.highwin.HighWinStorage
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HighWinRiskTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun trade(entry: Double, stop: Double, r: Double? = null, time: Long = 1L) = HighWinTrade(
        HighWinMode.WIDE, if (stop < entry) SignalSide.BUY else SignalSide.SELL, time, entry, stop, entry + (entry - stop) / 2,
        exitTimeUtcMs = r?.let { time }, exitPrice = r?.let { entry }, exit = r?.let { HighWinExit.TARGET }, r = r,
    )

    private val usd = HighWinSettings(balance = 10_000.0, riskPercent = 0.5)

    @Test
    fun lotSizeRisksTheChosenPercent() {
        // $50 risk, $10 stop, 100 oz per lot.
        assertEquals(0.05, HighWinRisk.lotSize("XAUUSD", trade(4000.0, 3990.0), usd)!!.lots, 1e-9)
        // 50 pips on EURUSD cost $500 per lot.
        assertEquals(0.10, HighWinRisk.lotSize("EURUSD", trade(1.1, 1.095), usd)!!.lots, 1e-9)
        // DAX on a euro account: 1 unit per lot, 100 points.
        assertEquals(0.50, HighWinRisk.lotSize("DEUIDXEUR", trade(24_000.0, 23_900.0), usd.copy(accountCurrency = "EUR"))!!.lots, 1e-9)
    }

    @Test
    fun otherQuoteCurrenciesAreConvertedOrAskedFor() {
        // 1.5 yen on 100,000 dollars is 150,000 yen, or $1,000 at 150.
        assertEquals(0.05, HighWinRisk.lotSize("USDJPY", trade(150.0, 148.5), usd)!!.lots, 1e-9)
        assertNull(HighWinRisk.lotSize("DEUIDXEUR", trade(24_000.0, 23_900.0), usd))
        val withRate = usd.withSymbol("deuidxeur") { it.copy(quoteRate = 1.25, contractSize = 10.0) }
        assertEquals(0.04, HighWinRisk.lotSize("DEUIDXEUR", trade(24_000.0, 23_900.0), withRate)!!.lots, 1e-9)
    }

    @Test
    fun quoteCurrencyIsReadFromTheSymbol() {
        val expected = mapOf(
            "DEUIDXEUR" to "EUR", "GER40" to "EUR", "USATECHIDXUSD" to "USD", "NAS100" to "USD", "BTCUSDT" to "USD",
            "GBPJPY" to "JPY", "XAU/USD" to "USD", "AAPL" to "USD", "JP225" to "JPY",
        )
        assertEquals(expected, expected.mapValues { HighWinRisk.quoteCurrency(it.key) })
        assertNull(HighWinRisk.quoteCurrency("R_100"))
    }

    @Test
    fun statsCountCostsDrawdownAndLosingRuns() {
        val trades = listOf(0.5, 0.5, -1.0, -1.0, 0.5).mapIndexed { i, r -> trade(100.0, 90.0, r, time = i + 1L) } + trade(100.0, 90.0)
        val gross = HighWinStats.of(trades)
        assertEquals(listOf(5, 3, 2, 2), listOf(gross.closed, gross.wins, gross.losses, gross.longestLosingRun))
        assertEquals(-0.5, gross.netR, 1e-9)
        assertEquals(2.0, gross.maxDrawdownR, 1e-9)
        // A cost of 1 price unit on a 10-unit stop is 0.1R per trade.
        assertEquals(-1.0, HighWinStats.of(trades, cost = 1.0).netR, 1e-9)
    }

    @Test
    fun evidenceFollowsTheSymbolUnderAnyOfItsNames() {
        assertEquals(HighWinEvidence.of("GER40"), HighWinEvidence.of("DEUIDXEUR"))
        assertEquals(3, HighWinEvidence.of("DEUIDXEUR").size)
        assertTrue(HighWinEvidence.of("EURUSD").getValue(HighWinMode.DIP).last().averageR < 0.0)
        assertTrue(HighWinEvidence.of("NZDCHF").isEmpty())
    }

    @Test
    fun tradesSurviveARestartPerSymbolAndProvider() {
        val context = mockk<Context>()
        every { context.filesDir } returns folder.root
        val history = HighWinHistory(
            listOf(
                trade(1.08123, 1.07, r = 0.5),
                HighWinTrade(HighWinMode.WIDE, SignalSide.SELL, 9L, 2.0, 3.0, null, halfTarget = 1.5, halfTimeUtcMs = 12L),
            ),
            5L,
            10L,
        )
        // Provider symbols may hold characters that are not allowed in file names.
        HighWinStorage(context).save(HighWinMode.WIDE, "XAU/USD", DataProvider.DUKASCOPY, history)
        val again = HighWinStorage(context)
        assertEquals(history, again.load(HighWinMode.WIDE, "XAU/USD", DataProvider.DUKASCOPY))
        assertNull(again.load(HighWinMode.HALF, "XAU/USD", DataProvider.DUKASCOPY))
        assertNull(again.load(HighWinMode.WIDE, "XAU/USD", DataProvider.BINANCE))
    }

    @Test
    fun settingsSurviveARestart() {
        val saved = HashMap<String, Any?>()
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        every { editor.putStringSet(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        every { editor.apply() } returns Unit
        val prefs = mockk<SharedPreferences>()
        every { prefs.edit() } returns editor
        every { prefs.getString(any(), any()) } answers { saved[firstArg()] as String? }
        @Suppress("UNCHECKED_CAST")
        every { prefs.getStringSet(any(), any()) } answers { saved[firstArg()] as Set<String>? }
        val context = mockk<Context>()
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val store = HighWinSettingsStore(context)
        assertEquals(HighWinSettings(), store.settings.value)
        val changed = HighWinSettings(setOf(HighWinMode.DIP), 2_500.0, 0.25, "EUR")
            .withSymbol("GER40") { HighWinSymbolSettings(cost = 1.5, quoteRate = 1.1) }
        store.update { changed }
        assertEquals(changed, HighWinSettingsStore(context).settings.value)
    }

    @Test
    fun pricesShowEnoughDecimalsForEverySymbol() {
        assertEquals("1.07953", HighWinFormat.price(1.07953))
        assertEquals("151.234", HighWinFormat.price(151.234))
        assertEquals("4012.35", HighWinFormat.price(4012.351))
        assertEquals("24310.5", HighWinFormat.price(24310.51))
        assertEquals("0.00001234", HighWinFormat.price(0.00001234))
        assertEquals("1.5", HighWinFormat.input(1.5))
        assertEquals("100000", HighWinFormat.input(100_000.0))
    }
}
