package com.foxtrader.app.domain.usecase.deepnumerology

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class NumerologyMathTest {

    // ---- Engine 06: digital root ----

    @Test
    fun digitalRootFollowsDefinitionIncludingZeroAndNegatives() {
        assertEquals(0, DigitalRoot.of(0))
        assertEquals(9, DigitalRoot.of(9))
        assertEquals(1, DigitalRoot.of(10))
        assertEquals(6, DigitalRoot.of(123))
        assertEquals(6, DigitalRoot.of(-123))
        assertEquals(6, DigitalRoot.iteratedDigitSum(12345))
        assertEquals(9, DigitalRoot.of(999999))
        assertEquals(15, DigitalRoot.of(255, base = 16))
        for (n in 1L..200L) {
            val dr = DigitalRoot.of(n)
            assertTrue(dr in 1..9)
            assertEquals(0L, (n - dr) % 9L)
            assertEquals(dr, DigitalRoot.iteratedDigitSum(n))
        }
    }

    @Test
    fun digitalRootSeriesAndTransitions() {
        val ticks = longArrayOf(1, 2, 9, 10, 11)
        val roots = DigitalRoot.series(ticks)
        assertTrue(roots.contentEquals(intArrayOf(1, 2, 9, 1, 2)))
        val transitions = DigitalRoot.transitions(ticks)
        assertTrue(transitions.contentEquals(intArrayOf(1, 2, 3, 4)))
        assertEquals(1000L, DigitalRoot.tickIndex(10.0, 0.01))
        assertNull(DigitalRoot.tickIndex(Double.NaN, 0.01))
        assertNull(DigitalRoot.tickIndex(10.0, 0.0))
        assertTrue(DigitalRoot.alternativeBases.contains(11))
    }

    // ---- Engine 07: modular arithmetic ----

    @Test
    fun modularArithmeticHandlesNegativeValuesAndModuli() {
        assertEquals(143, ModularArithmetic.mod(-1, 144))
        assertEquals(0, ModularArithmetic.mod(-144, 144))
        assertEquals(45, ModularArithmetic.priceResidue(45.0, 1.0, 144))
        assertEquals(0, ModularArithmetic.timeResidue(1440 * 60_000L, 60_000L, 144))
        assertEquals(3 * 9 + 4, ModularArithmetic.jointState(3, 4, 9))
        val a = ModularArithmetic.next(42, 144)
        val b = ModularArithmetic.next(42, 144)
        assertEquals(a, b)
        assertTrue(a in 0 until 144)
        val levels = ModularArithmetic.levels(100.0, 1.0, 144, 3, up = true)
        assertEquals(3, levels.size)
        assertTrue(levels.all { it > 100.0 })
        assertTrue(levels.all { ModularArithmetic.priceResidue(it, 1.0, 144) == 0 })
        assertTrue(ModularArithmetic.controlModuli.all { it !in ModularArithmetic.moduli })
    }

    // ---- Engine 08: 3-6-9 ----

    @Test
    fun threeSixNineAlignsMultiplesAndPhases() {
        assertTrue(ThreeSixNine.isMultiple(9, ThreeSixNine.PRIMARY))
        assertTrue(ThreeSixNine.isMultiple(12, ThreeSixNine.PRIMARY))
        assertFalse(ThreeSixNine.isMultiple(0, ThreeSixNine.PRIMARY))
        assertFalse(ThreeSixNine.isMultiple(8, ThreeSixNine.PRIMARY))
        assertTrue(ThreeSixNine.aligned(9, 6, ThreeSixNine.PRIMARY))
        assertFalse(ThreeSixNine.aligned(9, 8, ThreeSixNine.PRIMARY))
        assertTrue(ThreeSixNine.digitalAligned(36, 18))
        assertFalse(ThreeSixNine.digitalAligned(35, 18))
        assertEquals(6, ThreeSixNine.phase(123))
        val levels = ThreeSixNine.priceLevels(100.0, 1.0, setOf(9), 3, up = true)
        assertEquals(listOf(108.0, 117.0, 126.0), levels)
        val offsets = ThreeSixNine.timeOffsets(ThreeSixNine.PRIMARY, 1, 12)
        assertTrue(offsets.contentEquals(intArrayOf(3, 6, 9, 12)))
        assertTrue(ThreeSixNine.CONTROL_A.containsAll(listOf(2, 4, 8)))
        assertTrue(ThreeSixNine.CONTROL_B.containsAll(listOf(5, 7, 11)))
    }

    // ---- Engine 09: primes ----

    @Test
    fun primesSieveGapsAndControls() {
        val p = Primes.sieve(30)
        assertTrue(p.contentEquals(intArrayOf(2, 3, 5, 7, 11, 13, 17, 19, 23, 29)))
        assertTrue(Primes.isPrime(97))
        assertFalse(Primes.isPrime(1))
        assertFalse(Primes.isPrime(100))
        assertTrue(Primes.gaps(30).contentEquals(intArrayOf(1, 2, 2, 4, 2, 4, 2, 4, 6)))
        assertEquals(7, Primes.nearestBelow(10))
        assertEquals(11, Primes.nearestAbove(10))
        assertEquals(0.25, Primes.density(100), 1e-12)
        assertNull(Primes.nearestBelow(2))
        val levels = Primes.priceLevels(1000.0, 1.0, 4, up = true)
        assertEquals(listOf(1002.0, 1003.0, 1005.0, 1007.0), levels)
        val composites = Primes.matchedComposites(1000.0, 1.0, 4, up = true)
        assertEquals(4, composites.size)
        assertTrue(composites.none { Primes.isPrime((it - 1000.0).toInt()) })
        assertTrue(Primes.timeOffsets(3, 20).contentEquals(intArrayOf(2, 3, 5)))
    }

    // ---- Engines 03, 04, 05: sequences ----

    @Test
    fun fibonacciLucasPadovanAndHexagonalSequences() {
        assertTrue(Sequences.fibonacci(10).contentEquals(longArrayOf(0, 1, 1, 2, 3, 5, 8, 13, 21, 34)))
        assertTrue(Sequences.lucas(10).contentEquals(longArrayOf(2, 1, 3, 4, 7, 11, 18, 29, 47, 76)))
        assertTrue(Sequences.padovan(11).contentEquals(longArrayOf(1, 1, 1, 2, 2, 3, 4, 5, 7, 9, 12)))
        assertTrue(Sequences.hexagonal(5).contentEquals(longArrayOf(1, 7, 19, 37, 61)))
        assertTrue(Sequences.polygonal(3, 5).contentEquals(longArrayOf(1, 3, 6, 10, 15)))
        assertTrue(Sequences.polygonal(4, 5).contentEquals(longArrayOf(1, 4, 9, 16, 25)))
        assertEquals(61.8, Sequences.retracement(0.0, 100.0, 0.618), 1e-9)
        assertEquals(261.8, Sequences.extension(100.0, 200.0, 1.618), 1e-9)
        assertTrue(Sequences.timeOffsets(0, 5, 15).contentEquals(intArrayOf(3, 5, 8, 13)))
        assertTrue(Sequences.lucasTimeOffsets(0, 4, 15).contentEquals(intArrayOf(4, 7, 11)))
        assertTrue(Sequences.intersections(intArrayOf(3, 5, 8, 13), intArrayOf(4, 7, 11, 13)).contentEquals(intArrayOf(13)))
        val levels = Sequences.priceLevels(100.0, 2.0, Sequences.hexagonal(3), up = true)
        assertEquals(listOf(102.0, 114.0, 138.0), levels)
    }

    // ---- Engine 10: golden ratio ----

    @Test
    fun goldenRatioIdentitiesAndNeighbourControls() {
        assertEquals(GoldenRatio.PHI * GoldenRatio.PHI, GoldenRatio.PHI + 1.0, 1e-12)
        assertEquals(1.0, GoldenRatio.PHI * GoldenRatio.INV_PHI, 1e-12)
        val levels = GoldenRatio.levels(100.0, -1, 2)
        assertEquals(4, levels.size)
        assertEquals(100.0 / GoldenRatio.PHI, levels[0], 1e-9)
        assertEquals(100.0 * GoldenRatio.PHI, levels[2], 1e-9)
        assertEquals(2, GoldenRatio.nearestPower(2.618))
        assertEquals(-1, GoldenRatio.nearestPower(0.618))
        assertEquals(10, GoldenRatio.transforms(100.0, 5).size)
        assertTrue(GoldenRatio.transforms(100.0, 5).all { it > 0.0 })
        assertFalse(GoldenRatio.neighbors.toList().contains(GoldenRatio.PHI))
        assertEquals(4, GoldenRatio.neighborLevels(100.0, 1.6).size)
        assertTrue(GoldenRatio.levels(-5.0).isEmpty())
    }

    // ---- Engine 01: Gann Square of Nine ----

    @Test
    fun gannSquareOfNineProjectionInverseAndDomain() {
        assertEquals(121.0, GannSquareOfNine.project(100.0, 180.0, true)!!, 1e-9)
        assertEquals(110.25, GannSquareOfNine.project(100.0, 90.0, true)!!, 1e-9)
        assertEquals(81.0, GannSquareOfNine.project(100.0, 180.0, false)!!, 1e-9)
        assertNull(GannSquareOfNine.project(1.0, 360.0, false))
        assertNull(GannSquareOfNine.project(-1.0, 90.0, true))
        assertNull(GannSquareOfNine.project(100.0, Double.NaN, true))
        val projected = GannSquareOfNine.project(100.0, 135.0, true)!!
        assertEquals(135.0, GannSquareOfNine.inverseAngle(100.0, projected)!!, 1e-9)
        assertEquals(0.0, GannSquareOfNine.angularError(100.0, projected, 135.0, true)!!, 1e-9)
        val all = GannSquareOfNine.projectAll(100.0, true, tick = 0.01)
        assertEquals(9, all.size)
        assertEquals(9, GannSquareOfNine.angles.size)
        assertEquals(9, GannSquareOfNine.angles.toSet().size)
        val r1 = GannSquareOfNine.randomAngles(20, 7L)
        val r2 = GannSquareOfNine.randomAngles(20, 7L)
        assertTrue(r1.contentEquals(r2))
        assertTrue(r1.all { it in 0.0..360.0 })
        assertTrue(GannSquareOfNine.alternativeAngles.toList().all { it !in GannSquareOfNine.angles.toList() })
    }

    // ---- Engine 02: Gann Square of 144 ----

    @Test
    fun gannSquareOf144IsA144CellWheelWithDistinctSubdivisions() {
        assertEquals(121.0, GannSquareOf144.projectCells(100.0, 72.0, true)!!, 1e-9)
        assertEquals(GannSquareOfNine.project(100.0, 180.0, true)!!, GannSquareOf144.projectCells(100.0, 72.0, true)!!, 1e-9)
        assertEquals(2.5, GannSquareOf144.DEGREES_PER_CELL, 1e-12)
        assertEquals(36.0, GannSquareOf144.subdivisionStep(4), 1e-12)
        assertEquals(100.0, GannSquareOf144.projectCells(100.0, 0.0, true)!!, 1e-12)
        assertNull(GannSquareOf144.projectCells(1.0, 200.0, false))
        assertTrue(GannSquareOf144.timeOffsets(0, 150).contentEquals(intArrayOf(12, 24, 36, 48, 72, 144)))
        assertEquals(144.0, GannSquareOf144.intersection(100.0, 0, 144, true)!!, 1e-6)
        assertEquals(6, GannSquareOf144.subdivisionLevels(100.0, 24, 6).size)
    }

    // ---- Engine 03: hexagonal ----

    @Test
    fun hexagonalGeometryUsesSixfoldSymmetry() {
        assertEquals(6, HexagonalGeometry.angles.dropLast(1).size)
        val at220 = GannSquareOfNine.project(100.0, 180.0, true)!!
        assertEquals(at220, HexagonalGeometry.angularProjections(100.0, true)[2], 1e-9)
        val levels = HexagonalGeometry.numberLevels(100.0, 1.0, 4, true)
        assertEquals(listOf(101.0, 107.0, 119.0, 137.0), levels)
        assertEquals(1, HexagonalGeometry.ringOf(1.0))
        assertEquals(2, HexagonalGeometry.ringOf(7.0))
        assertEquals(3, HexagonalGeometry.ringOf(19.0))
        assertNull(HexagonalGeometry.intersection(200.0, 100.0, 90.0))
        val cross = HexagonalGeometry.intersection(100.0, 121.0, 90.0)
        assertNotNull(cross)
        assertEquals(cross!!, HexagonalGeometry.intersection(100.0, 121.0, 90.0)!!, 0.0)
    }

    // ---- Engine 11: deep geometry ----

    @Test
    fun deepGeometryFormulasAreExplicit() {
        val circle = DeepGeometry.circleLevels(100.0, 10.0, 12)
        assertEquals(12, circle.size)
        assertTrue(circle.any { abs(it - 110.0) < 1e-9 })
        assertTrue(circle.any { abs(it - 90.0) < 1e-9 })
        val square = DeepGeometry.squareLevels(100.0, 120.0)
        assertTrue(square.contains(100.0) && square.contains(120.0) && square.contains(110.0))
        assertTrue(square.any { abs(it - (110.0 + 10.0 * kotlin.math.sqrt(2.0))) < 1e-9 })
        assertTrue(DeepGeometry.triangleLevels(100.0, 130.0).all { it >= 100.0 && it <= 130.0 })
        val spiral = DeepGeometry.spiralLevels(100.0, turns = 1.0, stepsPerTurn = 4)
        assertEquals(100.0, spiral[0], 1e-9)
        assertEquals(100.0 * GoldenRatio.PHI, spiral[1], 1e-9)
        assertEquals(100.0 * Math.pow(GoldenRatio.PHI, 4.0), spiral[4], 1e-9)
        assertEquals(110.0, DeepGeometry.symmetryAxis(100.0, 120.0)!!, 1e-12)
        assertNull(DeepGeometry.symmetryAxis(120.0, 100.0))
        assertEquals(90.0, DeepGeometry.rotate(100.0, 110.0, 180.0), 1e-9)
        assertEquals(110.0, DeepGeometry.rotate(100.0, 110.0, 360.0), 1e-9)
        assertTrue(DeepGeometry.circleLevels(100.0, -1.0).isEmpty())
        assertTrue(DeepGeometry.polygonalLevels(100.0, 1.0, 6, 3).isNotEmpty())
    }

    // ---- Engine 17: price-time squaring ----

    @Test
    fun priceTimeSquaringNormalisesAndIntersects() {
        assertEquals(105.0, PriceTimeSquaring.diagonalPrice(100.0, 10.0, 0, 10, 5, true)!!, 1e-12)
        assertEquals(95.0, PriceTimeSquaring.diagonalPrice(100.0, 10.0, 0, 10, 5, false)!!, 1e-12)
        assertNull(PriceTimeSquaring.diagonalPrice(100.0, 10.0, 0, 10, 0, true))
        assertNull(PriceTimeSquaring.diagonalPrice(100.0, 0.0, 0, 10, 5, true))
        val coords = PriceTimeSquaring.normalised(100.0, 10.0, 0, 10, 5, 105.0)!!
        assertEquals(0.5, coords.first, 1e-12)
        assertEquals(0.5, coords.second, 1e-12)
        assertEquals(45.0, PriceTimeSquaring.diagonalAngle(1.0, 1.0), 1e-9)
        val cross = PriceTimeSquaring.forwardIntersection(100.0, 1.0, 0, 90.0, 2.0, 0)!!
        assertEquals(10, cross.first)
        assertEquals(110.0, cross.second, 1e-9)
        assertNull(PriceTimeSquaring.forwardIntersection(100.0, 1.0, 0, 100.0, 1.0, 5))
        assertNull(PriceTimeSquaring.forwardIntersection(100.0, 1.0, 0, 100.0, 1.0, 0))
        assertEquals(20, PriceTimeSquaring.barsToSquare(10.0, 0.5))
        assertNull(PriceTimeSquaring.barsToSquare(10.0, 0.0))
    }

    // ---- Engine 18: numerical symmetry ----

    @Test
    fun numericalSymmetryQuantifiesReflectionAndRecurrence() {
        assertEquals(60.0, NumericalSymmetry.reflect(50.0, 40.0), 1e-12)
        assertEquals(110.0, NumericalSymmetry.repeatDistance(100.0, 10.0, true), 1e-12)
        assertEquals(90.0, NumericalSymmetry.repeatDistance(100.0, 10.0, false), 1e-12)
        assertEquals(16, NumericalSymmetry.mirroredTime(10, 4))
        assertEquals(40.0, NumericalSymmetry.rotate90(50.0, 60.0), 1e-12)
        val clusters = NumericalSymmetry.clusters(listOf(1.0, 1.02, 2.0, 2.03, 3.5), 0.05)
        assertEquals(3, clusters.size)
        assertEquals(2, clusters[0].size)
        assertEquals(0.5, NumericalSymmetry.reflectionScore(listOf(40.0, 60.0), 50.0, 10.0), 1e-12)
        assertEquals(1.0, NumericalSymmetry.reflectionScore(listOf(50.0, 50.0), 50.0, 10.0), 1e-12)
        assertTrue(NumericalSymmetry.reflectionScore(listOf(40.0, 70.0), 50.0, 10.0) < 0.5)
        val (rate, hits) = NumericalSymmetry.recurrenceRate(listOf(1.0, 1.01, 2.0, 2.0, 3.0), 0.02)
        assertEquals(2, hits)
        assertEquals(0.5, rate, 1e-12)
    }

    // ---- Engines 12-16: cycle analysis ----

    private fun sine(n: Int, period: Double, amplitude: Double = 1.0, noise: Double = 0.0): DoubleArray =
        DoubleArray(n) { i -> amplitude * sin(2.0 * PI * i / period) + noise * sin(i * 12.9898) }

    @Test
    fun fftRoundTripAndSpectrumFindSinePeriod() {
        val n = 256
        val values = sine(n, period = 16.0)
        val re = values.copyOf()
        val im = DoubleArray(n)
        FourierEngine.fft(re, im, inverse = false)
        FourierEngine.fft(re, im, inverse = true)
        for (i in 0 until n) assertEquals(values[i], re[i], 1e-9)
        val spectrum = FourierEngine.spectrum(values)!!
        assertEquals(256, spectrum.windowSize)
        assertEquals(16.0, spectrum.dominantPeriodBars!!, 0.6)
        assertTrue(spectrum.peaks.isNotEmpty())
        assertTrue(spectrum.spectralEntropy in 0.0..1.0)
        assertTrue(spectrum.nyquist == 0.5)
        assertNull(FourierEngine.spectrum(DoubleArray(8) { 1.0 }))
        assertEquals(4, FourierEngine.adaptiveWindows(300))
        assertTrue(FourierEngine.spectrum(values, maxPeaks = 6)!!.peaks.size in 1..6)
        assertEquals(16, FourierEngine.highestPowerOfTwo(17))
    }

    @Test
    fun harmonicResonanceFindsFundamentalHarmonicsCoherenceAndRatio() {
        val n = 256
        val values = DoubleArray(n) { i -> sin(2.0 * PI * i / 16.0) + 0.4 * sin(2.0 * PI * i / 8.0) }
        val result = HarmonicResonance.analyse(values)!!
        assertEquals(16.0, result.fundamentalPeriodBars, 1.0)
        assertEquals(1.0 / result.fundamentalPeriodBars, result.fundamentalFrequency, 1e-9)
        assertTrue(result.coherence > 0.85)
        assertTrue(result.harmonics.size == 3)
        assertEquals(2.0, result.harmonicRatio, 0.25)
        assertEquals(1.0, result.ratioMatch!!, 0.2)
        assertTrue(result.stability > 0.5)
        assertTrue(result.amplitude > 0.5)
        assertNull(HarmonicResonance.analyse(DoubleArray(32) { 1.0 }))
        assertNull(HarmonicResonance.analyse(DoubleArray(128) { 0.0 }))
        assertEquals(0.95, HarmonicResonance.simpleRatioMatch(1.9)!!, 1e-9)
        assertNull(HarmonicResonance.simpleRatioMatch(0.0))
        val detrended = HarmonicResonance.detrend(doubleArrayOf(1.0, 2.0, 3.0, 4.0), 0, 3)
        assertTrue(detrended.all { abs(it) < 1e-9 })
        assertNull(HarmonicResonance.solveLinear(arrayOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(0.0, 1.0)), doubleArrayOf(1.0, 1.0)))
    }

    @Test
    fun causalWaveletUsesOnlyPastBarsAndReportsDelays() {
        val n = 64
        val values = DoubleArray(n) { i -> if (i == n - 1) 10.0 else 0.0 }
        val result = WaveletEngine.analyse(values, levels = 4)!!
        assertEquals(4, result.levels.size)
        val level1 = result.levels[0]
        assertEquals(1, level1.scaleBars)
        assertEquals(0.5 * 10.0, level1.latestDetail, 1e-12)
        assertEquals(n - 1, level1.validBars)
        val level2 = result.levels[1]
        assertEquals(2, level2.scaleBars)
        assertEquals(n - 3, level2.validBars)
        assertEquals(1.0, result.crossScaleResonance, 1e-12)
        assertTrue(result.transient)
        assertEquals(8, result.coarsestDelayBars)
        assertNull(WaveletEngine.analyse(DoubleArray(4) { 1.0 }))
        val flat = WaveletEngine.analyse(DoubleArray(32) { 5.0 }, levels = 2)!!
        assertTrue(flat.levels.all { abs(it.latestDetail) < 1e-12 })
        assertFalse(flat.transient)
    }

    @Test
    fun fractalEstimatorsAndUncertainty() {
        val trend = DoubleArray(256) { it.toDouble() }
        val linear = FractalMath.varianceHurst(trend)!!
        assertEquals(1.0, linear.hurst, 0.05)
        assertTrue(linear.ciHigh >= linear.hurst && linear.ciLow <= linear.hurst)
        assertEquals(1.0, linear.fractalDimension, 0.05)
        // Deterministic pseudo-random walk: H should be near 0.5.
        var seed = 12345L
        val noise = DoubleArray(512) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) - 0.5
        }
        val walk = DoubleArray(512)
        var acc = 0.0
        for (i in walk.indices) {
            acc += noise[i]
            walk[i] = acc
        }
        val est = FractalMath.varianceHurst(walk)!!
        assertTrue("H=${est.hurst}", est.hurst in 0.25..0.75)
        assertTrue(est.lags >= 4)
        val rs = FractalMath.rsHurst(noise.takeLast(256).toDoubleArray())
        assertNotNull(rs)
        val box = FractalMath.boxCountingDimension(walk.takeLast(256).toDoubleArray())!!
        assertTrue(box in 1.0..2.2)
        val width = FractalMath.multifractalWidth(walk.takeLast(256).toDoubleArray())!!
        assertTrue(width.isFinite())
        assertTrue(FractalMath.recurrenceRate(doubleArrayOf(1.0, 2.0, -1.0, -2.0, 3.0)) in 0.0..1.0)
        assertNull(FractalMath.varianceHurst(DoubleArray(8) { 1.0 }))
        assertNull(FractalMath.generalizedHurst(walk, 0.0))
        assertNull(FractalMath.boxCountingDimension(DoubleArray(64) { 1.0 }))
    }

    @Test
    fun phaseSyncComputesLockingAndCausalPhase() {
        val n = 320
        val wave = DoubleArray(n) { i -> sin(2.0 * PI * i / 16.0) + 0.2 * sin(2.0 * PI * i / 64.0) }
        val phase = PhaseSync.analyticPhase(wave, n - 1, 64)
        assertNotNull(phase)
        assertNull(PhaseSync.analyticPhase(wave, -1, 64))
        assertNull(PhaseSync.analyticPhase(wave, 5, 64))
        assertNull(PhaseSync.analyticPhase(wave, 2, 64))
        assertEquals(1.0, PhaseSync.phaseLockingValue(doubleArrayOf(0.0, 1.0, 2.0), doubleArrayOf(0.0, 1.0, 2.0)), 1e-12)
        assertTrue(PhaseSync.phaseLockingValue(doubleArrayOf(0.0, 1.0, 2.0), doubleArrayOf(0.5, 2.5, 0.1)) < 0.99)
        assertEquals(1.0, PhaseSync.circularCoherence(doubleArrayOf(1.0, 1.0, 1.0)), 1e-12)
        assertEquals(1.0, PhaseSync.circularMean(doubleArrayOf(1.0, 1.0))!!, 1e-12)
        assertNull(PhaseSync.circularMean(DoubleArray(0)))
        val sync = PhaseSync.analyse(wave, cyclePeriodBars = 16.0, samples = 12)
        assertTrue(sync.cycleLocking in 0.0..1.0)
        assertTrue(sync.scaleLocking in 0.0..1.0)
        assertEquals(32, sync.delayBars)
        assertNotNull(sync.cyclePhaseRad)
        assertNotNull(sync.pricePhaseRad)
        val short = PhaseSync.analyse(wave.take(40).toDoubleArray(), 16.0)
        assertEquals(0.0, short.cycleLocking, 0.0)
    }
}
