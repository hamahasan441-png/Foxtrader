package com.foxtrader.app.domain.usecase.highwin

import com.foxtrader.app.domain.usecase.marketdata.MarketSymbolClassifier
import java.util.Locale

/** Result of one mode on one symbol in one period, after estimated spread and overnight costs. */
data class HighWinTest(val years: String, val trades: Int, val winPercent: Double, val averageR: Double) {
    override fun toString(): String =
        String.format(Locale.US, "%s: %d trades, %.0f%% won, %+.2fR each", years, trades, winPercent, averageR)
}

/**
 * What the tests of the three modes showed, so the panel can tell for each
 * symbol where a mode earned and where it lost. Half and Wide were run with
 * [HighWinEngine] on M5 candles and followed on M1 candles; Dip on D1 candles.
 */
object HighWinEvidence {
    const val INFO: String =
        "High Win is experimental and sends no alerts. " +
            "Half: a breakout of a D1 or H4 level with the H4 trend and no M15 divergence against it; half is closed at 0.5R, " +
            "the stop moves to the entry and the rest runs to 3R. " +
            "Wide: the same entry, a stop 1.5 times as wide and one target at 0.5R. " +
            "Dip: only buys, when the day closes above its 200-day average with RSI(2) under 20; out at the first close above the " +
            "5-day average, after 10 days, or at a stop of 2 ATR. " +
            "Most trades win, but a win is small and a loss is a full 1R, so many wins do not mean much profit. " +
            "Dip was steadiest on stock indices and lost on most currency pairs. Half and Wide earned little or lost, " +
            "depending on the symbol. Several modes were compared on the same data, so live results will probably be lower."

    private const val DIP_EARLY = "2010–19"
    private const val DIP_LATE = "2020–26"
    private const val EARLY = "2015–19"
    private const val LATE = "2020–25"

    private class Entry(val names: List<String>, val half: List<HighWinTest>, val wide: List<HighWinTest>, val dip: List<HighWinTest>)

    /** Test results of each mode on [symbol]; a mode is missing when it was not tested there. */
    fun of(symbol: String): Map<HighWinMode, List<HighWinTest>> {
        val entry = entry(symbol) ?: return emptyMap()
        return mapOf(HighWinMode.HALF to entry.half, HighWinMode.WIDE to entry.wide, HighWinMode.DIP to entry.dip)
            .filterValues { it.isNotEmpty() }
    }

    /** One name for a market that providers call differently: "GER40" and "DEUIDXEUR" are both "DEUIDX". */
    fun marketName(symbol: String): String? = entry(symbol)?.names?.first()

    private fun entry(symbol: String): Entry? {
        val name = MarketSymbolClassifier.canonicalSymbol(symbol)
        return ENTRIES.firstOrNull { e -> e.names.any { name.startsWith(it) } }
    }

    private val ENTRIES = listOf(
        Entry(
            names = listOf("XAUUSD", "GOLD"),
            half = listOf(HighWinTest(EARLY, 251, 69.3, 0.042), HighWinTest(LATE, 205, 69.8, 0.162)),
            wide = listOf(HighWinTest(EARLY, 251, 69.7, 0.002), HighWinTest(LATE, 205, 70.2, 0.047)),
            dip = listOf(HighWinTest(DIP_EARLY, 115, 62.6, 0.025), HighWinTest(DIP_LATE, 95, 70.5, 0.091)),
        ),
        Entry(
            names = listOf("DEUIDX", "GER40", "GER30", "DE40", "DE30", "DAX"),
            half = listOf(HighWinTest("2011–17", 196, 75.5, 0.193), HighWinTest("2018–20, 2024–25", 151, 66.2, 0.021)),
            wide = listOf(HighWinTest("2011–17", 196, 71.9, 0.097), HighWinTest("2018–20, 2024–25", 151, 68.9, 0.029)),
            dip = listOf(HighWinTest(DIP_EARLY, 171, 70.8, 0.087), HighWinTest(DIP_LATE, 134, 72.4, 0.072)),
        ),
        Entry(
            names = listOf("EURUSD"),
            half = listOf(HighWinTest(EARLY, 219, 74.0, 0.099), HighWinTest(LATE, 221, 59.3, -0.172)),
            wide = listOf(HighWinTest(EARLY, 219, 69.9, 0.061), HighWinTest(LATE, 221, 57.5, -0.161)),
            dip = listOf(HighWinTest(DIP_EARLY, 84, 63.1, -0.067), HighWinTest(DIP_LATE, 66, 48.5, -0.143)),
        ),
        Entry(
            names = listOf("GBPUSD"),
            half = listOf(HighWinTest(EARLY, 225, 76.4, 0.178), HighWinTest(LATE, 210, 66.7, -0.027)),
            wide = listOf(HighWinTest(EARLY, 225, 75.6, 0.107), HighWinTest(LATE, 210, 67.6, 0.007)),
            dip = listOf(HighWinTest(DIP_EARLY, 90, 54.4, -0.108), HighWinTest(DIP_LATE, 76, 59.2, -0.013)),
        ),
        Entry(
            names = listOf("AUDUSD"),
            half = listOf(HighWinTest(EARLY, 236, 65.7, -0.05), HighWinTest(LATE, 234, 66.7, -0.037)),
            wide = listOf(HighWinTest(EARLY, 236, 64.4, -0.072), HighWinTest(LATE, 234, 65.4, -0.045)),
            dip = listOf(HighWinTest(DIP_EARLY, 88, 60.2, -0.101), HighWinTest(DIP_LATE, 65, 61.5, -0.029)),
        ),
        Entry(
            names = listOf("USDCAD"),
            half = listOf(HighWinTest(EARLY, 224, 67.9, -0.014), HighWinTest(LATE, 220, 66.8, -0.114)),
            wide = listOf(HighWinTest(EARLY, 224, 64.7, -0.053), HighWinTest(LATE, 220, 66.4, -0.016)),
            dip = emptyList(),
        ),
        Entry(
            names = listOf("USDJPY"),
            half = listOf(HighWinTest(EARLY, 236, 68.6, -0.006), HighWinTest(LATE, 231, 72.7, 0.135)),
            wide = listOf(HighWinTest(EARLY, 236, 67.4, -0.025), HighWinTest(LATE, 231, 71.9, 0.05)),
            dip = listOf(HighWinTest(DIP_EARLY, 101, 68.3, 0.042), HighWinTest(DIP_LATE, 90, 56.7, -0.082)),
        ),
        Entry(
            names = listOf("GBPJPY"),
            half = listOf(HighWinTest(EARLY, 223, 69.5, 0.07), HighWinTest(LATE, 220, 71.8, 0.022)),
            wide = listOf(HighWinTest(EARLY, 223, 69.1, 0.016), HighWinTest(LATE, 220, 69.5, 0.015)),
            dip = listOf(HighWinTest(DIP_EARLY, 94, 58.5, -0.016), HighWinTest(DIP_LATE, 110, 66.4, -0.025)),
        ),
        Entry(
            names = listOf("USA500IDX", "SP500", "US500", "SPX"),
            half = listOf(HighWinTest(EARLY, 229, 69.9, 0.01), HighWinTest(LATE, 198, 72.7, 0.052)),
            wide = listOf(HighWinTest(EARLY, 229, 67.7, -0.037), HighWinTest(LATE, 198, 69.7, 0.013)),
            dip = listOf(HighWinTest(DIP_EARLY, 188, 69.1, 0.102), HighWinTest(DIP_LATE, 126, 69.0, 0.078)),
        ),
        Entry(
            names = listOf("USATECHIDX", "NAS100", "US100", "USTEC", "NDX"),
            half = listOf(HighWinTest(EARLY, 236, 67.8, -0.018), HighWinTest(LATE, 218, 66.1, 0.023)),
            wide = listOf(HighWinTest(EARLY, 236, 69.1, -0.01), HighWinTest(LATE, 218, 70.2, 0.063)),
            dip = listOf(HighWinTest(DIP_EARLY, 184, 67.9, 0.123), HighWinTest(DIP_LATE, 137, 73.7, 0.131)),
        ),
        Entry(
            names = listOf("USA30IDX", "US30", "DJ30", "DOW30", "DJI"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_EARLY, 178, 65.7, 0.036), HighWinTest(DIP_LATE, 130, 67.7, 0.042)),
        ),
        Entry(
            names = listOf("GBRIDX", "UK100", "FTSE"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_EARLY, 159, 65.4, 0.031), HighWinTest(DIP_LATE, 108, 59.3, -0.064)),
        ),
        Entry(
            names = listOf("JPNIDX", "JP225", "JPN225", "NIKKEI"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_EARLY, 136, 62.5, -0.016), HighWinTest(DIP_LATE, 118, 67.8, 0.077)),
        ),
        Entry(
            names = listOf("XAGUSD", "SILVER"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_EARLY, 54, 66.7, 0.043), HighWinTest(DIP_LATE, 81, 64.2, 0.028)),
        ),
        Entry(
            names = listOf("BTCUSD"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_EARLY, 92, 67.4, 0.082), HighWinTest(DIP_LATE, 125, 72.8, 0.072)),
        ),
        Entry(
            names = listOf("ETHUSD"),
            half = emptyList(),
            wide = emptyList(),
            dip = listOf(HighWinTest(DIP_LATE, 122, 65.6, 0.045)),
        ),
    )
}
