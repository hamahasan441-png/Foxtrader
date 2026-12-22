package com.foxtrader.app.domain.usecase.sweephunter

import com.foxtrader.app.domain.usecase.highwin.HighWinEvidence
import com.foxtrader.app.domain.usecase.highwin.HighWinTest
import com.foxtrader.app.domain.usecase.marketdata.MarketSymbolClassifier

/**
 * Test results of [SweepHunterEngine] per symbol, after estimated spread. They
 * are weak, and the panel says so: sweeps with a 1:1 target won about half the time.
 */
object SweepHunterEvidence {
    const val INFO: String =
        "Sweep Hunter is experimental and sends no alerts. It waits until price takes the liquidity behind a level and closes back inside, " +
            "enters when a candle confirms the turn, puts the stop just behind the sweep and the target at the same distance (1:1). " +
            "Swing: the last swing high or low, both directions. " +
            "Prime: only buys after a sweep of the Asian low, 07:00 to 17:00 UTC, when the day before was a dip in a D1 up trend. " +
            "In tests on 11 markets Swing won 51% and lost money after the spread on every one of them. Prime won 50% before 2019 and 53% after, " +
            "about zero after the spread; it did best on Nasdaq and gold lately and lost on the DAX. " +
            "Use it to study sweeps, not as a proven way to earn."

    /** Results of each mode on [symbol]; empty when the symbol was not tested. */
    fun of(symbol: String): Map<SweepMode, List<HighWinTest>> {
        val name = MarketSymbolClassifier.canonicalSymbol(symbol)
        val market = if (EURO_STOXX.any { name.startsWith(it) }) EURO_STOXX.first() else HighWinEvidence.marketName(symbol)
        return TESTS[market].orEmpty()
    }

    private val EURO_STOXX = listOf("EUSIDX", "EU50", "EUSTX50", "STOXX50", "ESTX50")

    private val TESTS: Map<String, Map<SweepMode, List<HighWinTest>>> = mapOf(
        "XAUUSD" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2016–18", 23, 56.5, -0.014), HighWinTest("2019–25", 46, 63.0, 0.183)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1330, 52.9, -0.071), HighWinTest("2019–26", 1556, 48.4, -0.118)),
        ),
        "DEUIDX" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2012–18", 45, 42.2, -0.187), HighWinTest("2019–25", 12, 25.0, -0.466)),
            SweepMode.SWING to listOf(HighWinTest("2010–18", 1342, 49.9, -0.080), HighWinTest("2019–25", 701, 50.9, -0.029)),
        ),
        "EURUSD" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2016–18", 21, 38.1, -0.255), HighWinTest("2020–24", 36, 33.3, -0.377)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1239, 48.9, -0.107), HighWinTest("2019–25", 1833, 51.8, -0.058)),
        ),
        "GBPUSD" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 19, 57.9, 0.038), HighWinTest("2019–24", 45, 53.3, 0.005)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1214, 51.0, -0.071), HighWinTest("2019–25", 1810, 49.8, -0.112)),
        ),
        "AUDUSD" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2016–17", 14, 57.1, 0.035), HighWinTest("2020–24", 16, 37.5, -0.392)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1185, 50.2, -0.128), HighWinTest("2019–25", 1822, 49.6, -0.166)),
        ),
        "USDCAD" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 26, 46.2, -0.153), HighWinTest("2019–25", 44, 47.7, -0.185)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1194, 49.2, -0.118), HighWinTest("2019–25", 1826, 50.1, -0.130)),
        ),
        "USDJPY" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 18, 44.4, -0.282), HighWinTest("2019–25", 24, 54.2, -0.018)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1223, 52.8, -0.048), HighWinTest("2019–25", 1702, 51.7, -0.090)),
        ),
        "GBPJPY" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 21, 42.9, -0.245), HighWinTest("2019–24", 44, 56.8, 0.049)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1217, 51.8, -0.086), HighWinTest("2019–25", 1733, 51.5, -0.111)),
        ),
        "USA500IDX" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 24, 50.0, -0.118), HighWinTest("2019–25", 63, 57.1, 0.075)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1204, 51.2, -0.148), HighWinTest("2019–25", 1610, 51.1, -0.064)),
        ),
        "USATECHIDX" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2015–18", 23, 56.5, -0.015), HighWinTest("2019–25", 74, 58.1, 0.149)),
            SweepMode.SWING to listOf(HighWinTest("2014–18", 1193, 49.0, -0.239), HighWinTest("2019–25", 1623, 52.1, -0.026)),
        ),
        "EUSIDX" to mapOf(
            SweepMode.PRIME to listOf(HighWinTest("2012–18", 41, 61.0, 0.097), HighWinTest("2021–23", 14, 57.1, 0.068)),
            SweepMode.SWING to listOf(HighWinTest("2010–18", 1393, 48.6, -0.185), HighWinTest("2020–23", 512, 48.4, -0.189)),
        ),
    )
}
