package com.foxtrader.app.domain.usecase.scalp

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.StrategyType
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.strategies.StrategyLibrary
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.indicators.IchimokuCloud
import com.foxtrader.app.domain.usecase.litx.DisplacementDetector
import com.foxtrader.app.domain.usecase.litx.LitXConfidenceScorer
import com.foxtrader.app.domain.usecase.litx.LitXEngine
import com.foxtrader.app.domain.usecase.litx.MitigationBlockDetector
import com.foxtrader.app.domain.usecase.litx.MssClassifier
import com.foxtrader.app.domain.usecase.litx.PremiumDiscountCalculator
import com.foxtrader.app.domain.usecase.sessions.SessionDetector
import com.foxtrader.app.domain.usecase.smc.SmcDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ScalpFvgEngineTest {

    private val engine = ScalpFvgEngine()
    private val m15 = 15 * 60_000L

    /** 2026-01-05 00:00 UTC. */
    private val monday = 1_767_571_200_000L

    /**
     * 1000 rising M15 bars (≈250 completed H1 bars, an up-trend), then the
     * pattern: origin, displacement, third bar (gap 100.07 → 100.40), then a
     * drift back down that first touches the gap edge three bars later.
     */
    private fun bullish(start: Long = monday, warmup: Int = 1000): Fixture {
        val out = ArrayList<Candle>()
        var p = 100.0 - warmup * 0.002
        fun bar(o: Double, h: Double, l: Double, c: Double) {
            out += Candle(start + out.size * m15, o, h, l, c, 1.0)
        }
        repeat(warmup) {
            bar(p, p + 0.052, p - 0.05, p + 0.002)
            p += 0.002
        }
        // Formation: k-2 origin, k-1 displacement, k third.
        bar(100.0, 100.07, 99.95, 100.02)
        bar(100.02, 100.65, 100.0, 100.62)
        bar(100.62, 100.75, 100.40, 100.70)
        val k = out.lastIndex
        bar(100.70, 100.72, 100.55, 100.60)
        bar(100.60, 100.62, 100.45, 100.50)
        bar(100.50, 100.52, 100.38, 100.45) // first touch of 100.40
        val touch = out.lastIndex
        bar(100.45, 100.50, 100.30, 100.40) // second touch
        repeat(5) { bar(100.4, 100.5, 100.35, 100.45) }
        return Fixture(out, k, touch)
    }

    private data class Fixture(val candles: List<Candle>, val k: Int, val touch: Int)

    private fun mirror(c: List<Candle>): List<Candle> = c.map {
        Candle(it.timestamp, 200 - it.open, 200 - it.low, 200 - it.high, 200 - it.close, it.volume)
    }

    private fun scanAll(candles: List<Candle>, tf: Timeframe = Timeframe.M15) =
        (0..candles.lastIndex).mapNotNull { i -> engine.signal(candles.subList(0, i + 1), i, tf) }

    @Test
    fun `bullish gap fills at its edge on the first touch`() {
        val f = bullish()
        val s = requireNotNull(engine.signal(f.candles.subList(0, f.touch + 1), f.touch, Timeframe.M15))
        assertEquals(Direction.BULLISH, s.direction)
        assertEquals(f.touch, s.index)
        assertEquals(100.40, s.entry, 1e-9)
        val risk = s.entry - s.stopLoss
        // Stop: origin low 99.95 minus 0.1 ATR.
        assert(s.stopLoss < 99.95 && s.stopLoss > 99.9) { "stop ${s.stopLoss}" }
        assertEquals(s.entry + 2.0 * risk, s.takeProfit, 1e-9)
        assertEquals("SCALP_FVG_BULL", s.setupType)
    }

    @Test
    fun `signal fires once across the whole history`() {
        val f = bullish()
        val all = scanAll(f.candles)
        assertEquals(1, all.size)
        assertEquals(f.touch, all.single().index)
    }

    @Test
    fun `bearish mirror fires in a down-trend`() {
        val f = bullish()
        val all = scanAll(mirror(f.candles))
        assertEquals(1, all.size)
        val s = all.single()
        assertEquals(Direction.BEARISH, s.direction)
        assertEquals(200 - 100.40, s.entry, 1e-9)
        assertEquals("SCALP_FVG_BEAR", s.setupType)
    }

    @Test
    fun `gap against the H1 trend is ignored`() {
        val f = bullish()
        // Bearish history, then the same bullish pattern on top.
        val down = mirror(f.candles.subList(0, f.k - 2)).map {
            Candle(it.timestamp, it.open - 100, it.high - 100, it.low - 100, it.close - 100, 1.0)
        }
        val shift = f.candles[f.k - 2].open - down.last().close
        val pattern = f.candles.subList(f.k - 2, f.candles.size).map {
            Candle(it.timestamp, it.open - shift, it.high - shift, it.low - shift, it.close - shift, 1.0)
        }
        assertEquals(0, scanAll(down + pattern).count { it.direction == Direction.BULLISH })
        val relaxed = ScalpFvgEngine(ScalpFvgConfig(requireHtfTrend = false))
        val candles = down + pattern
        assertNotNull(relaxed.signal(candles.subList(0, f.touch + 1), f.touch, Timeframe.M15))
    }

    @Test
    fun `gap outside London and New York hours is ignored`() {
        // Shift the clock by 12 hours: the pattern forms at 22:30 UTC.
        val f = bullish(start = monday + 12 * 3_600_000L)
        assertNull(engine.signal(f.candles.subList(0, f.touch + 1), f.touch, Timeframe.M15))
    }

    @Test
    fun `stop below the fee floor is ignored`() {
        val f = bullish()
        val strict = ScalpFvgEngine(ScalpFvgConfig(minStopPercent = 0.6))
        assertNull(strict.signal(f.candles.subList(0, f.touch + 1), f.touch, Timeframe.M15))
    }

    @Test
    fun `too little H1 history means no trend and no signal`() {
        val f = bullish(warmup = 400) // ≈100 completed H1 bars
        assertEquals(0, scanAll(f.candles).size)
    }

    @Test
    fun `H1 and higher charts are not supported`() {
        val f = bullish()
        assertNull(engine.signal(f.candles.subList(0, f.touch + 1), f.touch, Timeframe.H1))
    }

    @Test
    fun `result at a bar never depends on later bars`() {
        val f = bullish()
        val full = engine.signal(f.candles, f.touch, Timeframe.M15)
        val prefix = engine.signal(f.candles.subList(0, f.touch + 1), f.touch, Timeframe.M15)
        assertEquals(prefix, full)
    }

    @Test
    fun `strategy library routes SCALP_FVG to the engine`() {
        val library = StrategyLibrary(
            smcDetector = SmcDetector(),
            analyzeStructure = AnalyzeMarketStructureUseCase(),
            ichimokuCloud = IchimokuCloud(),
            litXEngine = LitXEngine(
                smcDetector = SmcDetector(),
                analyzeStructure = AnalyzeMarketStructureUseCase(),
                sessionDetector = SessionDetector(),
                displacementDetector = DisplacementDetector(),
                mitigationDetector = MitigationBlockDetector(),
                premiumDiscount = PremiumDiscountCalculator(),
                mssClassifier = MssClassifier(),
                scorer = LitXConfidenceScorer(),
            ),
        )
        val f = bullish()
        val def = library.get(StrategyType.SCALP_FVG, "TEST", Timeframe.M15)
        val s = def.function(f.candles.subList(0, f.touch + 1), f.touch)
        assertNotNull(s)
        assertEquals(100.40, s!!.entry, 1e-9)
        assertNull(def.function(f.candles.subList(0, f.touch + 2), f.touch + 1))
    }
}
