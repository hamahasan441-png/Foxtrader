package com.foxtrader.app.domain.usecase.highwin

import com.foxtrader.app.domain.usecase.marketdata.MarketAssetClass
import com.foxtrader.app.domain.usecase.marketdata.MarketSymbolClassifier
import com.foxtrader.app.domain.usecase.stronglevel.LotSizeRequest
import com.foxtrader.app.domain.usecase.stronglevel.LotSizeResult
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLotSize
import com.foxtrader.app.domain.usecase.stronglevel.SymbolContractSpec

/** What the user entered for one symbol. Null means the default is used. */
data class HighWinSymbolSettings(
    /** Round-trip cost in price: spread plus commission. */
    val cost: Double = 0.0,
    /** Units in 1.00 lot. */
    val contractSize: Double? = null,
    /** Value of one unit of the quote currency in the account currency. */
    val quoteRate: Double? = null,
)

data class HighWinSettings(
    val modes: Set<HighWinMode> = HighWinMode.entries.toSet(),
    val balance: Double = 10_000.0,
    val riskPercent: Double = StrongLevelLotSize.DEFAULT_RISK_PERCENT,
    val accountCurrency: String = "USD",
    val symbols: Map<String, HighWinSymbolSettings> = emptyMap(),
) {
    /** Money lost when one trade hits its first stop. */
    val riskMoney: Double get() = balance * riskPercent / 100.0

    fun forSymbol(symbol: String): HighWinSymbolSettings = symbols[symbol.uppercase()] ?: HighWinSymbolSettings()

    fun withSymbol(symbol: String, change: (HighWinSymbolSettings) -> HighWinSymbolSettings): HighWinSettings =
        copy(symbols = symbols + (symbol.uppercase() to change(forSymbol(symbol))))

    companion object {
        const val MAX_RISK_PERCENT = 1.0
        val ACCOUNT_CURRENCIES = listOf("USD", "EUR", "GBP")
    }
}

/** Position size for any symbol. Broker contract sizes differ, so the user can change every assumption. */
object HighWinRisk {
    private const val MIN_LOT = 0.01
    private const val FOREX_LOT = 100_000.0
    private const val GOLD_LOT = 100.0
    private const val SILVER_LOT = 5_000.0

    /** Usual size of 1.00 lot. Brokers differ most on indices. */
    fun defaultContractSize(symbol: String): Double {
        val s = MarketSymbolClassifier.canonicalSymbol(symbol)
        return when {
            MarketSymbolClassifier.classify(s) == MarketAssetClass.FOREX -> FOREX_LOT
            s.startsWith("XAU") || s.startsWith("GOLD") -> GOLD_LOT
            s.startsWith("XAG") || s.startsWith("SILVER") -> SILVER_LOT
            else -> 1.0
        }
    }

    /** Currency the price is in, or null when the name does not tell. */
    fun quoteCurrency(symbol: String): String? {
        val s = MarketSymbolClassifier.canonicalSymbol(symbol)
        INDEX_CURRENCY.entries.firstOrNull { s.startsWith(it.key) }?.let { return it.value }
        if (s.endsWith("USDT") || s.endsWith("USDC")) return "USD"
        if (s.length > CURRENCY_LENGTH) s.takeLast(CURRENCY_LENGTH).takeIf { it in CURRENCIES }?.let { return it }
        return if (MarketSymbolClassifier.classify(s) == MarketAssetClass.STOCK) "USD" else null
    }

    /**
     * Value of one quote-currency unit in the account currency: entered by the
     * user, or known from the symbol itself. Null when it must be entered.
     */
    fun quoteRate(symbol: String, price: Double, settings: HighWinSettings): Double? {
        settings.forSymbol(symbol).quoteRate?.let { return it }
        val account = settings.accountCurrency
        val s = MarketSymbolClassifier.canonicalSymbol(symbol)
        return when {
            quoteCurrency(s) == account -> 1.0
            // USDJPY on a USD account: one yen is 1 / price dollars.
            MarketSymbolClassifier.classify(s) == MarketAssetClass.FOREX && s.startsWith(account) && price > 0.0 -> 1.0 / price
            else -> null
        }
    }

    /** Lot size for [trade], never above the chosen risk unless the smallest lot already is. Null without a rate. */
    fun lotSize(symbol: String, trade: HighWinTrade, settings: HighWinSettings): LotSizeResult? =
        lotSize(symbol, trade.entry, trade.stop, settings)

    fun lotSize(symbol: String, entry: Double, stop: Double, settings: HighWinSettings): LotSizeResult? {
        val rate = quoteRate(symbol, entry, settings) ?: return null
        val contract = settings.forSymbol(symbol).contractSize ?: defaultContractSize(symbol)
        return StrongLevelLotSize.calculate(
            LotSizeRequest(
                accountBalance = settings.balance,
                riskPercent = settings.riskPercent,
                entryPrice = entry * rate,
                stopLossPrice = stop * rate,
                spec = SymbolContractSpec(symbol, contract, MIN_LOT, MIN_LOT),
            ),
        )
    }

    private const val CURRENCY_LENGTH = 3
    private val CURRENCIES = setOf(
        "USD", "EUR", "GBP", "JPY", "CHF", "CAD", "AUD", "NZD", "SEK", "NOK",
        "DKK", "PLN", "CZK", "HUF", "TRY", "ZAR", "MXN", "SGD", "HKD", "CNH",
    )
    private val INDEX_CURRENCY = mapOf(
        "GER" to "EUR", "DE40" to "EUR", "DAX" to "EUR", "UK100" to "GBP", "FTSE" to "GBP", "JP225" to "JPY",
        "NIKKEI" to "JPY", "AUS200" to "AUD", "HK50" to "HKD", "US30" to "USD", "US100" to "USD", "US500" to "USD",
        "NAS100" to "USD", "NDX" to "USD", "USTEC" to "USD", "SP500" to "USD", "SPX" to "USD", "DJ" to "USD",
    )
}
