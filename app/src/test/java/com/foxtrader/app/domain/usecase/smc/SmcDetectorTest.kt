package com.foxtrader.app.domain.usecase.smc

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.FvgType
import com.foxtrader.app.domain.model.LiquidityType
import com.foxtrader.app.domain.model.OrderBlockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for SmcDetector.
 * Validates detection of Order Blocks, Fair Value Gaps, Liquidity Pools, and Volume Profile.
 */
class SmcDetectorTest {

    private lateinit var detector: SmcDetector

    @Before
    fun setup() {
        detector = SmcDetector()
    }

    // ========================================================================
    // TEST DATA BUILDERS
    // ========================================================================

    private fun candle(
        open: Double, high: Double, low: Double, close: Double,
        volume: Double = 100.0, timestamp: Long = 0L,
    ) = Candle(timestamp, open, high, low, close, volume)

    /**
     * Creates a sequence with a bearish candle followed by a strong bullish impulse.
     * This should produce a bullish order block.
     */
    private fun buildBullishOBSequence(): List<Candle> {
        val candles = mutableListOf<Candle>()
        // 20 bars of base (for ATR calculation)
        for (i in 0 until 20) {
            candles.add(candle(100.0, 101.0, 99.0, 100.0 + (i % 2) * 0.1, timestamp = i * 60000L))
        }
        // Bearish candle (the order block)
        candles.add(candle(100.5, 101.0, 99.0, 99.5, timestamp = 20 * 60000L))
        // Strong bullish impulse (body > 1.5x ATR)
        candles.add(candle(99.5, 104.0, 99.5, 103.5, timestamp = 21 * 60000L))
        // Follow through
        candles.add(candle(103.5, 105.0, 103.0, 104.5, timestamp = 22 * 60000L))
        return candles
    }

    /**
     * Creates a sequence with a gap between candle 1 high and candle 3 low.
     * This should produce a bullish FVG.
     */
    private fun buildBullishFVGSequence(): List<Candle> {
        return listOf(
            candle(100.0, 101.0, 99.0, 100.5, timestamp = 0L),   // c1: high = 101.0
            candle(101.5, 103.0, 101.0, 102.5, timestamp = 60000L), // c2: impulse candle
            candle(102.5, 104.0, 101.5, 103.5, timestamp = 120000L), // c3: low = 101.5 > c1 high = 101.0 ✓ gap!
        )
    }

    // ========================================================================
    // ORDER BLOCK TESTS
    // ========================================================================

    @Test
    fun `detectOrderBlocks finds bullish OB before impulse`() {
        val candles = buildBullishOBSequence()
        val blocks = detector.detectOrderBlocks(candles, impulseMultiplier = 1.0)
        assertTrue("Should detect at least one OB", blocks.isNotEmpty())
        val bullish = blocks.filter { it.type == OrderBlockType.BULLISH }
        assertTrue("Should have at least one bullish OB", bullish.isNotEmpty())
    }

    @Test
    fun `detectOrderBlocks returns empty for insufficient data`() {
        val candles = listOf(
            candle(100.0, 101.0, 99.0, 100.5),
            candle(100.5, 101.5, 99.5, 101.0),
        )
        val blocks = detector.detectOrderBlocks(candles)
        assertTrue(blocks.isEmpty())
    }

    @Test
    fun `order block has valid price range`() {
        val candles = buildBullishOBSequence()
        val blocks = detector.detectOrderBlocks(candles, impulseMultiplier = 1.0)
        for (ob in blocks) {
            assertTrue("OB high should be > OB low", ob.highPrice > ob.lowPrice)
            assertTrue("OB strength should be in [0,1]", ob.strength in 0.0..1.0)
        }
    }

    // ========================================================================
    // FAIR VALUE GAP TESTS
    // ========================================================================

    @Test
    fun `detectFairValueGaps finds bullish FVG`() {
        val candles = buildBullishFVGSequence()
        val gaps = detector.detectFairValueGaps(candles)
        assertTrue("Should detect at least one FVG", gaps.isNotEmpty())
        val bullish = gaps.filter { it.type == FvgType.BULLISH }
        assertTrue("Should have bullish FVG", bullish.isNotEmpty())
    }

    @Test
    fun `FVG has valid price range`() {
        val candles = buildBullishFVGSequence()
        val gaps = detector.detectFairValueGaps(candles)
        for (gap in gaps) {
            assertTrue("FVG high > FVG low", gap.highPrice > gap.lowPrice)
            assertTrue("Fill percent in [0,1]", gap.fillPercent in 0.0..1.0)
        }
    }

    @Test
    fun `detectFairValueGaps returns empty for insufficient data`() {
        val candles = listOf(candle(100.0, 101.0, 99.0, 100.5))
        assertTrue(detector.detectFairValueGaps(candles).isEmpty())
    }

    @Test
    fun `no FVG when candles overlap`() {
        // Candles that fully overlap — no gap possible
        val candles = listOf(
            candle(100.0, 102.0, 98.0, 101.0),
            candle(101.0, 102.5, 99.0, 101.5),
            candle(101.5, 102.0, 100.0, 101.0), // low=100 < c1 high=102, no gap
        )
        val gaps = detector.detectFairValueGaps(candles)
        assertTrue("Overlapping candles should produce no FVG", gaps.isEmpty())
    }

    @Test
    fun `FVG fill matches a naive forward scan on a long series`() {
        // Pins the suffix-extreme fill calculation to the original per-gap
        // forward scan: same fillPercent and same filled flag for every gap.
        var seed = 12_345L
        fun next(): Double {
            seed = seed * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            return ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) - 0.5
        }
        val candles = ArrayList<Candle>()
        var price = 100.0
        for (i in 0 until 400) {
            val open = price
            val close = open + next() * 2.0 + if (i % 17 == 0) 1.6 else 0.0
            val high = maxOf(open, close) + kotlin.math.abs(next())
            val low = minOf(open, close) - kotlin.math.abs(next())
            candles += candle(open, high, low, close, timestamp = i * 60_000L)
            price = close
        }

        val gaps = detector.detectFairValueGaps(candles)
        assertTrue("fixture must contain gaps, had ${gaps.size}", gaps.size > 10)

        fun naiveFill(startIndex: Int, low: Double, high: Double, type: FvgType): Double {
            if (startIndex >= candles.size) return 0.0
            val size = high - low
            if (size <= 0.0) return 0.0
            var deepest = 0.0
            for (i in startIndex until candles.size) {
                val c = candles[i]
                val fill = when (type) {
                    FvgType.BULLISH -> ((high - c.low) / size).coerceIn(0.0, 1.0)
                    FvgType.BEARISH -> ((c.high - low) / size).coerceIn(0.0, 1.0)
                }
                deepest = maxOf(deepest, fill)
            }
            return deepest
        }

        for (gap in gaps) {
            val expected = naiveFill(gap.index + 1, gap.lowPrice, gap.highPrice, gap.type)
            assertEquals("fill mismatch at bar ${gap.index}", expected, gap.fillPercent, 0.0)
            assertEquals("filled flag mismatch at bar ${gap.index}", expected >= 1.0, gap.filled)
        }
    }

    // ========================================================================
    // LIQUIDITY POOL TESTS
    // ========================================================================

    @Test
    fun `detectLiquidity finds equal highs`() {
        // Create candles with equal highs at 105.0
        val candles = mutableListOf<Candle>()
        for (i in 0 until 30) {
            val high = if (i == 5 || i == 10 || i == 15) 105.0 else 103.0
            candles.add(candle(100.0, high, 99.0, 101.0, timestamp = i * 60000L))
        }
        val pools = detector.detectLiquidity(candles, tolerance = 0.5, minTouches = 2)
        assertTrue("Should detect liquidity from equal highs", pools.isNotEmpty())
    }

    @Test
    fun `detectLiquidity returns empty for insufficient data`() {
        val candles = listOf(candle(100.0, 101.0, 99.0, 100.5))
        assertTrue(detector.detectLiquidity(candles).isEmpty())
    }

    // ========================================================================
    // VOLUME PROFILE TESTS
    // ========================================================================

    @Test
    fun `computeVolumeProfile returns correct bucket count`() {
        val candles = buildBullishOBSequence()
        val profile = detector.computeVolumeProfile(candles, buckets = 20)
        assertEquals(20, profile.levels.size)
    }

    @Test
    fun `volume profile POC is within price range`() {
        val candles = buildBullishOBSequence()
        val profile = detector.computeVolumeProfile(candles, buckets = 20)
        val high = candles.maxOf { it.high }
        val low = candles.minOf { it.low }
        assertTrue("POC should be within data range",
            profile.pocPrice in low..high)
    }

    @Test
    fun `volume profile total volume equals sum of levels`() {
        val candles = buildBullishOBSequence()
        val profile = detector.computeVolumeProfile(candles, buckets = 10)
        val summed = profile.levels.sumOf { it.volume }
        assertEquals(profile.totalVolume, summed, 0.01)
    }

    @Test
    fun `volume profile empty input`() {
        val profile = detector.computeVolumeProfile(emptyList())
        assertTrue(profile.levels.isEmpty())
        assertEquals(0.0, profile.totalVolume, 0.001)
    }

    // ========================================================================
    // ANALYZE ALL TESTS
    // ========================================================================

    @Test
    fun `analyzeAll produces same results as individual method calls`() {
        val candles = buildBullishOBSequence()
        val allResult = detector.analyzeAll(candles)

        val individualOBs = detector.detectOrderBlocks(candles)
        val individualFVGs = detector.detectFairValueGaps(candles)
        val individualLiquidity = detector.detectLiquidity(candles)
        val individualBreakers = detector.detectBreakers(candles)
        val individualIFVGs = detector.detectIFVG(candles)
        val individualBPRs = detector.detectBPR(candles)

        assertEquals("Order blocks should match", individualOBs, allResult.orderBlocks)
        assertEquals("Fair value gaps should match", individualFVGs, allResult.fairValueGaps)
        assertEquals("Liquidity pools should match", individualLiquidity, allResult.liquidityPools)
        assertEquals("Breaker blocks should match", individualBreakers, allResult.breakerBlocks)
        assertEquals("Inversion FVGs should match", individualIFVGs, allResult.inversionFVGs)
        assertEquals("Balanced price ranges should match", individualBPRs, allResult.balancedPriceRanges)
    }

    @Test
    fun `analyzeAll with FVG sequence produces same results as individual calls`() {
        // Build a longer sequence that has both OBs and FVGs
        val candles = buildBullishOBSequence() + buildBullishFVGSequence()
        val allResult = detector.analyzeAll(candles)

        val individualOBs = detector.detectOrderBlocks(candles)
        val individualFVGs = detector.detectFairValueGaps(candles)
        val individualBreakers = detector.detectBreakers(candles)
        val individualIFVGs = detector.detectIFVG(candles)
        val individualBPRs = detector.detectBPR(candles)

        assertEquals("Order blocks should match", individualOBs, allResult.orderBlocks)
        assertEquals("Fair value gaps should match", individualFVGs, allResult.fairValueGaps)
        assertEquals("Breaker blocks should match", individualBreakers, allResult.breakerBlocks)
        assertEquals("Inversion FVGs should match", individualIFVGs, allResult.inversionFVGs)
        assertEquals("Balanced price ranges should match", individualBPRs, allResult.balancedPriceRanges)
    }

    // ========================================================================
    // FIND PRICE CLUSTERS BUCKETING TESTS
    // ========================================================================

    @Test
    fun `findPriceClusters with bucketing produces correct clusters`() {
        // Create candles with equal highs at 105.0 (within tolerance)
        val candles = mutableListOf<Candle>()
        for (i in 0 until 30) {
            val high = when (i) {
                5 -> 104.9
                10 -> 105.0
                15 -> 105.1
                else -> 103.0
            }
            candles.add(candle(100.0, high, 99.0, 101.0, timestamp = i * 60000L))
        }
        // tolerance = 0.5 * avgRange(~4.0) = 2.0 -> prices 104.9, 105.0, 105.1 should cluster
        val pools = detector.detectLiquidity(candles, tolerance = 0.5, minTouches = 2)
        val buySide = pools.filter { it.type == LiquidityType.BUY_SIDE }
        assertTrue("Should detect cluster of near-equal highs", buySide.isNotEmpty())
    }

    @Test
    fun `findPriceClusters does not merge distant prices`() {
        // Create candles with highs that are far apart (should not cluster)
        val candles = mutableListOf<Candle>()
        for (i in 0 until 30) {
            val high = when (i) {
                5 -> 110.0
                10 -> 120.0
                15 -> 130.0
                else -> 103.0
            }
            candles.add(candle(100.0, high, 99.0, 101.0, timestamp = i * 60000L))
        }
        // With tolerance = 0.3, avgRange is small. Highs 110, 120, 130 are far apart
        // and each sits alone (below minTouches), so none of them forms a cluster.
        // The flat 103.0 baseline legitimately clusters — that is expected — so the
        // assertion targets the distant highs specifically: none must merge into a pool.
        val pools = detector.detectLiquidity(candles, tolerance = 0.3, minTouches = 2)
        val buySide = pools.filter { it.type == LiquidityType.BUY_SIDE }
        assertTrue(
            "Distant highs (110/120/130) must not form a cluster",
            buySide.none { it.price > 106.0 },
        )
    }
}
