package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.BacktestConfig
import com.foxtrader.app.domain.model.BacktestExecutionMode
import com.foxtrader.app.domain.model.BacktestTrade
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.ExitReason
import com.foxtrader.app.domain.model.StrategySignal
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.repository.SnrReportKind
import com.foxtrader.app.domain.usecase.backtest.BacktestEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrLabReportTest {
    private val candles = SnrFixtures.randomWalk(600, seed = 3)
    private val engine = BacktestEngine()

    private fun trade(r: Double) = BacktestTrade(
        id = 1, direction = Direction.BULLISH, entryIndex = 0, entryTime = 0, entryPrice = 1.0, exitIndex = 1, exitTime = 1,
        exitPrice = 1.0, volume = 1.0, grossPnL = r, commission = 0.0, netPnL = r, rMultiple = r, exitReason = ExitReason.TP,
        balanceAfter = 0.0, holdingBars = 1,
    )

    private fun report(vararg r: Double): SnrReport {
        val empty = engine(candles, { _, _ -> null }, "XAUUSD", Timeframe.M5)
        return SnrLabReport.build("id", "TEST", candles, empty.copy(trades = r.map(::trade)), SnrOmegaConfig(), 1.5, 9L)
    }

    @Test
    fun `few trades are never called an edge`() {
        assertEquals("Too few trades to judge", report(2.0, 2.0, 2.0).verdict)
        assertEquals("Too few trades to judge", report().verdict)
        assertNull("no average of nothing", report().metrics["netR"])
    }

    @Test
    fun `the verdict follows the interval, not the average`() {
        val mixed = DoubleArray(40) { if (it % 5 < 2) 1.6 else -1.0 }
        assertTrue(report(*mixed).metrics.getValue("netR") > 0.0)
        assertEquals("No edge shown", report(*mixed).verdict)
        assertEquals("Loses after costs", report(*DoubleArray(40) { if (it % 10 == 0) 1.0 else -1.0 }).verdict)
        assertEquals(
            "Positive on seen data; confirm on new data",
            report(*DoubleArray(40) { if (it % 10 == 0) -1.0 else 1.0 }).verdict,
        )
    }

    @Test
    fun `drawdown and streak count from the first trade`() {
        val m = report(-1.0, -1.0, 2.0, -1.0, -1.0, -1.0, 1.0).metrics
        assertEquals(3.0, m.getValue("maxDrawdownR"), 1e-9)
        assertEquals(3.0, m.getValue("losingStreak"), 1e-9)
    }

    @Test
    fun `a report names its versions and repeats exactly`() {
        val a = report(1.0, -1.0, 0.5)
        assertEquals(SnrReportKind.EXPERIMENT, a.kind)
        assertEquals(SnrOmegaConfig().version(), a.configVersion)
        assertTrue(a.dataset, a.dataset.startsWith("TEST XAUUSD 5m 2024-01-08.."))
        assertEquals(a, report(1.0, -1.0, 0.5))
        assertFalse(a.metrics.values.any { it.isNaN() || it.isInfinite() })
    }

    @Test
    fun `the assumed cost reaches the result of a trade in full`() {
        val flat = List(20) { Candle(it * SnrFixtures.M5, 100.0, 100.2, 99.8, 100.0, 0.0) } +
            Candle(20 * SnrFixtures.M5, 100.0, 103.0, 99.9, 102.5, 0.0)
        val perSide = SnrLabReport.costPerSide(flat, costBp = 20.0)
        assertEquals("20 bp of 100 is 0.2, half at each end", 0.1, perSide, 1e-9)
        val config = BacktestConfig(
            executionMode = BacktestExecutionMode.NEXT_BAR_OPEN, slippage = perSide, spread = 0.0,
            variableSpread = false, commissionPerLot = 0.0, contractSize = 1,
        )
        engine.updateConfig(config)
        val result = engine(flat, { bars, i ->
            if (i == 10) StrategySignal(i, bars[i].timestamp, Direction.BULLISH, 100.0, 99.0, 102.0) else null
        })
        val trade = result.trades.single()
        assertEquals("the price move minus one round trip", 2.0 - 0.2, trade.exitPrice - trade.entryPrice, 1e-9)
    }

    @Test
    fun `a missing weekday counts, weekend and daily break do not`() {
        val step = SnrFixtures.M5
        val monday = SnrFixtures.START
        fun bar(t: Long) = Candle(t, 1.0, 1.0, 1.0, 1.0, 0.0)
        val hour = 3_600_000L
        assertEquals(0, SnrLabReport.missingBars(listOf(bar(monday), bar(monday + step), bar(monday + step + hour)), step))
        assertEquals(47, SnrLabReport.missingBars(listOf(bar(monday), bar(monday + 48 * step)), step))
        val friday = monday + 4 * 24 * hour + 21 * hour
        assertEquals(0, SnrLabReport.missingBars(listOf(bar(friday), bar(friday + 49 * hour)), step))
    }

    @Test
    fun `crypto is assumed to cost more than gold`() {
        assertTrue(SnrLabReport.defaultCostBp("BTCUSDT") > SnrLabReport.defaultCostBp("XAUUSD"))
        assertEquals(0.0, SnrLabReport.costPerSide(emptyList(), 5.0), 0.0)
        assertEquals(0.0, SnrLabReport.costPerSide(candles, Double.NaN), 0.0)
    }
}
