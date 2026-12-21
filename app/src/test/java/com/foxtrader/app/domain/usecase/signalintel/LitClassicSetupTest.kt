package com.foxtrader.app.domain.usecase.signalintel

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.LitConfig
import com.foxtrader.app.domain.model.LitHtfContext
import com.foxtrader.app.domain.model.LitStage
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.litx.DisplacementDetector
import com.foxtrader.app.domain.usecase.litx.PremiumDiscountCalculator
import com.foxtrader.app.domain.usecase.smc.SmcDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A hand-built classic LiT buy, and its mirror sell:
 * downtrend -> leg origin sweeps the last low -> impulse breaks structure ->
 * first pullback (IDM) -> leg high -> IDM swept -> extreme POI tapped ->
 * internal CHOCH inside the POI.
 */
class LitClassicSetupTest {

    private val engine = LitEngine(
        SmcDetector(),
        AnalyzeMarketStructureUseCase(),
        DisplacementDetector(),
        PremiumDiscountCalculator(),
    )
    private val tf = Timeframe.M15
    private val barMs = tf.minutes * 60_000L
    private val t0 = 1_700_000_000_000L

    private class Builder(start: Double) {
        val bars = mutableListOf<DoubleArray>() // open, high, low, close
        var price = start

        fun path(target: Double, steps: Int) {
            val step = (target - price) / steps
            repeat(steps) {
                val open = price
                val close = price + step
                bars += doubleArrayOf(open, maxOf(open, close) + WICK, minOf(open, close) - WICK, close)
                price = close
            }
        }

        fun bar(open: Double, high: Double, low: Double, close: Double) {
            bars += doubleArrayOf(open, high, low, close)
            price = close
        }
    }

    /** Everything up to, but not including, the confirmation candle. */
    private fun buyBeforeConfirm(): Builder = Builder(1.1100).apply {
        path(1.1060, 7)
        path(1.1085, 7)
        path(1.1040, 7)
        path(1.1065, 7)
        path(1.1010, 7)
        path(1.1035, 7) // H3: the swing high the impulse will break
        path(1.0992, 6)
        bar(1.0998, 1.1000, 1.0988, 1.0990) // extreme order block at the leg origin
        bar(1.0991, 1.1032, 1.0990, 1.1030) // displacement
        bar(1.1030, 1.1050, 1.1028, 1.1048) // break of H3, leaves an FVG
        path(1.1070, 4)
        path(1.1058, 3) // first pullback: IDM
        path(1.1125, 6) // leg high
        path(1.1050, 5) // sweeps the IDM
        path(1.1060, 2)
        path(1.1012, 4)
        path(1.1030, 2) // minor high of the move into the POI
        path(1.0999, 2) // taps the POI
    }

    private fun Builder.confirmBuy() = bar(1.0999, 1.1036, 1.0996, 1.1034)

    private fun candles(b: Builder, mirror: Boolean = false): List<Candle> = b.bars.mapIndexed { i, (o, h, l, c) ->
        if (mirror) {
            Candle(t0 + i * barMs, M - o, M - l, M - h, M - c, 1_000.0)
        } else {
            Candle(t0 + i * barMs, o, h, l, c, 1_000.0)
        }
    }

    private val noHtf = LitConfig(requireHtfBias = true)

    @Test
    fun `classic buy confirms on the internal CHOCH inside the POI`() {
        val series = candles(buyBeforeConfirm().apply { confirmBuy() })
        val analysis = engine.analyze("EURUSD", tf, series, noHtf)
        val signal = assertNotNullWith(analysis.narrative, analysis.signal)
        assertEquals(Direction.BULLISH, signal.direction)
        assertEquals(series.lastIndex, signal.confirmationIndex)
        assertEquals(1.1034, signal.entry, 1e-9)
        assertTrue("stop below the reaction low", signal.stopLoss < 1.0996)
        assertTrue("target pays at least 2R", (signal.takeProfit - signal.entry) / (signal.entry - signal.stopLoss) >= 2.0)
        assertTrue(signal.shiftIndex < signal.sweepIndex)
        assertTrue(signal.sweepIndex <= signal.confirmationIndex)
        assertTrue(signal.confirmations.containsAll(listOf("POI_EXTREME", "IDM_SWEPT", "INTERNAL_CHOCH", "ORIGIN_SWEEP", "FVG")))
        assertTrue(signal.confirmations.contains("HTF_NA"))
    }

    @Test
    fun `the sell is the mirror of the buy`() {
        val series = candles(buyBeforeConfirm().apply { confirmBuy() }, mirror = true)
        val signal = assertNotNullWith(engine.analyze("EURUSD", tf, series, noHtf).narrative, engine.analyze("EURUSD", tf, series, noHtf).signal)
        assertEquals(Direction.BEARISH, signal.direction)
        assertEquals(M - 1.1034, signal.entry, 1e-9)
        assertTrue(signal.stopLoss > signal.entry)
        assertTrue(signal.takeProfit < signal.entry)
    }

    @Test
    fun `before the confirmation the engine waits inside the POI`() {
        val series = candles(buyBeforeConfirm())
        val analysis = engine.analyze("EURUSD", tf, series, noHtf)
        assertNull(analysis.signal)
        assertEquals(LitStage.RETEST_READY, analysis.stage)
        assertTrue(analysis.context.inducement?.swept == true)
    }

    @Test
    fun `the setup fires once and never again on later candles`() {
        val b = buyBeforeConfirm().apply { confirmBuy() }
        b.path(1.1040, 3)
        val series = candles(b)
        assertNull(engine.analyze("EURUSD", tf, series, noHtf).signal)
    }

    @Test
    fun `a closed higher-timeframe bias against the trade blocks it`() {
        val series = candles(buyBeforeConfirm().apply { confirmBuy() })
        val confirmClose = series.last().timestamp + barMs
        val bearish = htf(confirmClose, falling = true)
        val blocked = engine.analyze("EURUSD", tf, series, noHtf, LitHtfContext(Timeframe.H4, bearish))
        assertNull(blocked.signal)
        assertTrue(blocked.narrative, blocked.narrative.contains("bias"))

        val bullish = htf(confirmClose, falling = false)
        val allowed = engine.analyze("EURUSD", tf, series, noHtf, LitHtfContext(Timeframe.H4, bullish))
        assertTrue(allowed.signal?.confirmations.orEmpty().contains("HTF_4h_ALIGNED".replace("4h", Timeframe.H4.label)))

        val off = engine.analyze("EURUSD", tf, series, LitConfig(requireHtfBias = false), LitHtfContext(Timeframe.H4, bearish))
        assertNotNull(off.signal)
    }

    @Test
    fun `higher-timeframe bars that had not closed are ignored`() {
        val series = candles(buyBeforeConfirm().apply { confirmBuy() })
        val confirmClose = series.last().timestamp + barMs
        val h4 = Timeframe.H4.minutes * 60_000L
        // Bullish closed history, then a bearish bar still open at the signal.
        val closed = htf(confirmClose, falling = false)
        val forming = closed.last().let { last ->
            // Opens a minute later than a regular bar, so it closes after the signal.
            Candle(last.timestamp + h4 + 60_000L, last.close, last.close, last.close - 0.05, last.close - 0.05, 1.0)
        }
        val analysis = engine.analyze("EURUSD", tf, series, noHtf, LitHtfContext(Timeframe.H4, closed + forming))
        assertNotNull(analysis.narrative, analysis.signal)
    }

    @Test
    fun `a first pullback that already reaches the POI is not an inducement`() {
        val b = Builder(1.1100).apply {
            path(1.1060, 7)
            path(1.1085, 7)
            path(1.1040, 7)
            path(1.1065, 7)
            path(1.1010, 7)
            path(1.1035, 7)
            path(1.0992, 6)
            bar(1.0998, 1.1000, 1.0988, 1.0990)
            bar(1.0991, 1.1032, 1.0990, 1.1030)
            bar(1.1030, 1.1050, 1.1028, 1.1048)
            path(1.1060, 3)
            path(1.0997, 4) // first pullback goes straight into the POI
            bar(1.0997, 1.1030, 1.0995, 1.1028)
        }
        val analysis = engine.analyze("EURUSD", tf, candles(b), LitConfig(requireHtfBias = false))
        assertNull(analysis.signal)
    }

    /** 40 closed H4 bars ending before [closeMs], stepping down or up with pullbacks. */
    private fun htf(closeMs: Long, falling: Boolean): List<Candle> {
        val h4 = Timeframe.H4.minutes * 60_000L
        val count = 40
        val firstOpen = closeMs - (count + 1) * h4
        var price = 1.1000
        return (0 until count).map { i ->
            val leg = if (i % 6 < 4) 1.0 else -0.6
            val step = (if (falling) -1.0 else 1.0) * leg * 0.0020
            val open = price
            val close = price + step
            price = close
            Candle(firstOpen + i * h4, open, maxOf(open, close) + 0.0003, minOf(open, close) - 0.0003, close, 1.0)
        }
    }

    private fun <T> assertNotNullWith(message: String, value: T?): T {
        assertNotNull(message, value)
        return value!!
    }

    private companion object {
        const val WICK = 0.0002
        const val M = 2.2
    }
}
