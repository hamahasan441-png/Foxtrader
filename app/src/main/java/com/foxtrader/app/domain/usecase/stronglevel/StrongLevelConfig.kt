package com.foxtrader.app.domain.usecase.stronglevel

import java.io.Serializable

/**
 * Strategy parameters for the "Strong Level Breakout + POI" signal indicator.
 *
 * These values are the fixed defaults from the specification (section 3).
 * They are deliberately not user-tunable: the only read-only copy exposed in
 * the UI is [STRATEGY_DEFAULTS].
 */
data class StrongLevelConfig(
    val atrPeriod: Int = 14,
    val dailyPivotBars: Int = 2,
    val h4PivotBars: Int = 6,
    val dailyExpiryMinutes: Int = 60 * 1440,
    val h4ExpiryMinutes: Int = 40 * 1440,
    val minDayBars: Int = 301,
    val armAtr: Double = 1.5,
    val slAtr: Double = 3.0,
    val rr: Double = 3.0,
    val maxHoldMinutes: Int = 1440,
    val clearAtr: Double = 3.0,
    val blackoutFromMinuteUtc: Int = 1230,
    val blackoutToMinuteUtc: Int = 1410,
    val poiBodyAtr: Double = 1.2,
    val poiBreakBars: Int = 10,
    val poiLookback: Int = 6,
    val poiFirstBar: Int = 30,
    val poiLifeM1BarsM15: Int = 5 * 1380,
    val poiLifeM1BarsH1: Int = 15 * 1380,
    val poiLifeM1BarsH4: Int = 40 * 1380,
    /** Full history needed for daily/H4 level lifetimes you can trust. */
    val fullHistoryDays: Int = 75,
    /** Below this many days of M1 history the indicator shows INSUFFICIENT_DATA. */
    val minHistoryDays: Int = 15,
    /** Feed is STALE after this many minutes without a new candle while the market is open. */
    val staleAfterMinutes: Int = 3,
    /** Length of the candles fed to the engine: 1 for the M1 study, more for a chart-candle scan. */
    val barMinutes: Int = 1,
) : Serializable {
    /** A snapshot written before [barMinutes] existed restores it as 0, which means M1. */
    private val safeBarMinutes: Int get() = maxOf(barMinutes, 1)

    /**
     * Converts the ATR of the smallest timeframe the engine can build into M15
     * ATR units. Candles longer than M15 have a larger ATR; range grows with
     * about the square root of time, so stops and targets keep their M15 size.
     */
    val unitAtrScale: Double
        get() = if (safeBarMinutes > 15) kotlin.math.sqrt(15.0 / safeBarMinutes) else 1.0

    /** A zone can only be detected on a timeframe at least as long as the candles fed. */
    fun canBuild(timeframe: PoiTimeframe): Boolean = timeframe.minutes >= safeBarMinutes

    /** No new entries 20:30 to 23:29 UTC. A longer candle is blocked when any part of it overlaps. */
    fun isBlackout(minuteOfDayUtc: Int): Boolean =
        minuteOfDayUtc + safeBarMinutes > blackoutFromMinuteUtc && minuteOfDayUtc < blackoutToMinuteUtc

    fun poiLifeM1Bars(timeframe: PoiTimeframe): Int = when (timeframe) {
        PoiTimeframe.M15 -> poiLifeM1BarsM15
        PoiTimeframe.H1 -> poiLifeM1BarsH1
        PoiTimeframe.H4 -> poiLifeM1BarsH4
    }

    companion object {
        private const val serialVersionUID: Long = 1L

        /** Read-only strategy parameters shown in the settings screen. */
        val STRATEGY_DEFAULTS: StrongLevelConfig = StrongLevelConfig()
        const val REWARD_RISK: Double = 3.0

        /** The same rules for candles of [barMinutes] minutes: only counts of M1 bars are converted. */
        fun forBars(barMinutes: Int): StrongLevelConfig {
            require(barMinutes in 1..60) { "Scan candles must be 1 to 60 minutes long" }
            val d = STRATEGY_DEFAULTS
            fun bars(m1Bars: Int) = (m1Bars + barMinutes - 1) / barMinutes
            return d.copy(
                barMinutes = barMinutes,
                minDayBars = bars(d.minDayBars),
                poiLifeM1BarsM15 = bars(d.poiLifeM1BarsM15),
                poiLifeM1BarsH1 = bars(d.poiLifeM1BarsH1),
                poiLifeM1BarsH4 = bars(d.poiLifeM1BarsH4),
            )
        }
    }
}

/** Symbols offered by the indicator. Every other symbol stays disabled. */
enum class StrongLevelSymbol(
    val symbol: String,
    val label: String,
    val evidenceNote: String?,
    val enabled: Boolean,
    /** Decimals shown for prices, so 1.07953 is not printed as 1.08. */
    val priceDigits: Int,
) {
    XAUUSD("XAUUSD", "XAUUSD", null, true, priceDigits = 2),
    EURUSD("EURUSD", "EURUSD", "weaker evidence", true, priceDigits = 5),
    ;

    companion object {
        val DEFAULT: StrongLevelSymbol = XAUUSD

        fun fromSymbol(symbol: String): StrongLevelSymbol? =
            entries.firstOrNull { it.symbol.equals(symbol, ignoreCase = true) }
    }
}

/**
 * The mandatory, unsoftened warning text for the indicator info panel.
 * Do not reword it.
 */
object StrongLevelInfo {
    const val TEXT: String =
        "Experimental. Backtest on XAUUSD after estimated costs: Dec 2024 to Dec 2026, 138 trades, " +
            "48% winners, average +0.50R. Mar 2023 to Dec 2024: 129 trades, 38% winners, average +0.26R. " +
            "Most of the recent profit came from BUY trades (+0.84R, against +0.08R for SELL). " +
            "The rules were selected on the same recent data, so live results will probably be lower. " +
            "Not yet proven in forward testing."
}
