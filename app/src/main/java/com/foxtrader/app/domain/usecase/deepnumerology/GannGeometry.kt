package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Geometric engines (01, 02, 03, 11, 17, 18).
 *
 * All angles are in degrees. Square-of-nine scaling works in square-root price
 * space, where 180 degrees adds one unit to sqrt(price). Every projection is a
 * hypothesis to be tested against history; none is treated as a law.
 */

/** Engine 01 - Gann Square of Nine. */
object GannSquareOfNine {
    val angles: DoubleArray
        get() = doubleArrayOf(22.5, 45.0, 67.5, 90.0, 135.0, 180.0, 225.0, 270.0, 360.0)
    val alternativeAngles: DoubleArray get() = doubleArrayOf(30.0, 60.0, 72.0, 120.0, 144.0, 240.0, 300.0)

    /**
     * P(theta) = (sqrt(P0) + sign * theta / 180)^2.
     *
     * For `up = false` the lower projection is valid only while
     * sqrt(P0) > theta / 180, so the bracket stays positive. Returns null when
     * the input is invalid or the lower projection would cross zero.
     */
    fun project(anchorPrice: Double, angleDeg: Double, up: Boolean = true): Double? {
        if (!anchorPrice.isFinite() || anchorPrice <= 0.0 || !angleDeg.isFinite() || angleDeg < 0.0) return null
        val root = sqrt(anchorPrice)
        val delta = angleDeg / 180.0
        val bracket = if (up) root + delta else root - delta
        if (bracket <= 0.0) return null
        return bracket * bracket
    }

    fun projectAll(anchorPrice: Double, up: Boolean, angles: DoubleArray = this.angles, tick: Double? = null): List<Double> =
        angles.toList().mapNotNull { a -> project(anchorPrice, a, up)?.let { p -> if (tick != null) roundToTick(p, tick) else p } }

    /** Inverse: signed angle (degrees) of [price] relative to [anchorPrice]. Positive = above the anchor. */
    fun inverseAngle(anchorPrice: Double, price: Double): Double? {
        if (!anchorPrice.isFinite() || anchorPrice <= 0.0 || !price.isFinite() || price <= 0.0) return null
        return 180.0 * (sqrt(price) - sqrt(anchorPrice))
    }

    /** Smallest absolute angle between a projection and the observed price, in degrees. */
    fun angularError(anchorPrice: Double, price: Double, baseAngleDeg: Double, up: Boolean): Double? {
        val target = project(anchorPrice, baseAngleDeg, up) ?: return null
        val a = inverseAngle(anchorPrice, price) ?: return null
        val b = inverseAngle(anchorPrice, target) ?: return null
        return abs(a - b)
    }

    /** Deterministic random angles in [0, 360) for matched-control comparisons. */
    fun randomAngles(count: Int, seed: Long): DoubleArray {
        require(count >= 0)
        val rng = kotlin.random.Random(seed)
        return DoubleArray(count) { rng.nextDouble(0.0, 360.0) }
    }
}

/** Engine 02 - Gann Square of 144: a 144-cell wheel with subdivisions and intersections. */
object GannSquareOf144 {
    const val CELLS = 144
    const val DEGREES_PER_CELL = 360.0 / CELLS
    val subdivisions: IntArray get() = intArrayOf(12, 24, 36, 48, 72, 144)

    /**
     * One full 360-degree turn is 144 cells; one cell moves sqrt(price) by
     * 2 / 144 = 1 / 72. P(k) = (sqrt(P0) + sign * k / 72)^2.
     */
    fun projectCells(anchorPrice: Double, cells: Double, up: Boolean = true): Double? {
        if (!anchorPrice.isFinite() || anchorPrice <= 0.0 || !cells.isFinite()) return null
        val bracket = sqrt(anchorPrice) + (if (up) 1.0 else -1.0) * cells / 72.0
        if (bracket <= 0.0) return null
        return bracket * bracket
    }

    fun projectDegrees(anchorPrice: Double, degrees: Double, up: Boolean = true): Double? =
        projectCells(anchorPrice, degrees / DEGREES_PER_CELL, up)

    /** Cells per subdivision step; a step of 36 cells is 90 degrees. */
    fun subdivisionStep(cells: Int): Double {
        require(cells > 0 && CELLS % cells == 0) { "cells must divide 144" }
        return CELLS.toDouble() / cells
    }

    fun subdivisionLevels(anchorPrice: Double, cells: Int, count: Int, up: Boolean = true, tick: Double? = null): List<Double> {
        val step = subdivisionStep(cells)
        return (1..count).mapNotNull { i ->
            projectCells(anchorPrice, step * i, up)?.let { p -> if (tick != null) roundToTick(p, tick) else p }
        }
    }

    /** Time offsets in bars for the 144 wheel: cells, thirds, quarters and twelfths of 144. */
    fun timeOffsets(anchorBar: Int, horizon: Int): IntArray =
        intArrayOf(12, 24, 36, 48, 72, 144)
            .map { anchorBar + it }
            .filter { it > anchorBar && it <= horizon }
            .toIntArray()

    /**
     * Forward price-time intersection: after [bars] elapsed from the anchor,
     * the diagonal of the 144 square lies at the projected cell price.
     */
    fun intersection(anchorPrice: Double, anchorBar: Int, barIndex: Int, up: Boolean = true): Double? {
        val elapsed = barIndex - anchorBar
        if (elapsed <= 0) return null
        return projectCells(anchorPrice, elapsed.coerceAtMost(CELLS * 4).toDouble(), up)
    }
}

/** Engine 03 - hexagonal geometry: sixfold symmetry and hexagonal number grids. */
object HexagonalGeometry {
    val angles: DoubleArray get() = doubleArrayOf(0.0, 60.0, 120.0, 180.0, 240.0, 300.0, 360.0)

    /** Hexagonal number grid levels: anchor +/- H(n) * unit, H(n)=3n(n-1)+1. */
    fun numberLevels(anchorPrice: Double, unit: Double, count: Int, up: Boolean = true): List<Double> =
        Sequences.priceLevels(anchorPrice, unit, Sequences.hexagonal(count), up)

    /** Sixfold sqrt-space projections: P(theta) = (sqrt(P0) + sign*theta/180)^2 for multiples of 60. */
    fun angularProjections(anchorPrice: Double, up: Boolean = true, tick: Double? = null): List<Double> =
        angles.drop(1).mapNotNull { a ->
            GannSquareOfNine.project(anchorPrice, a, up)?.let { p -> if (tick != null) roundToTick(p, tick) else p }
        }

    /**
     * Intersection of an upward projection from [lowPrice] and a downward
     * projection from [highPrice] at the same angle. Returns the crossing
     * price, or null when the two rays do not cross at a positive price.
     */
    fun intersection(lowPrice: Double, highPrice: Double, angleDeg: Double, tick: Double? = null): Double? {
        if (!lowPrice.isFinite() || !highPrice.isFinite() || lowPrice <= 0.0 || highPrice <= lowPrice) return null
        val up = GannSquareOfNine.project(lowPrice, angleDeg, true) ?: return null
        val down = GannSquareOfNine.project(highPrice, angleDeg, false) ?: return null
        val mid = (up + down) / 2.0
        return if (tick != null) roundToTick(mid, tick) else mid
    }

    /** Hexagonal lattice radius n for a distance, the inverse of the ring size 6n. */
    fun ringOf(distanceInSteps: Double): Int {
        if (!distanceInSteps.isFinite() || distanceInSteps <= 0.0) return 0
        return kotlin.math.ceil((sqrt(1.0 + 4.0 * distanceInSteps / 3.0) - 1.0) / 2.0 - 1e-12).toInt().coerceAtLeast(1)
    }
}

/** Engine 11 - circles, squares, triangles, polygonal numbers and spirals as explicit formulas. */
object DeepGeometry {
    /** Circle: points on a circle of [radius] around [center] at every 30 degrees. */
    fun circleLevels(center: Double, radius: Double, steps: Int = 12): List<Double> {
        if (!center.isFinite() || !radius.isFinite() || radius <= 0.0) return emptyList()
        require(steps >= 1)
        return (0 until steps).map { center + radius * cos(2.0 * PI * it / steps) }.filter { it > 0.0 }
    }

    /** Square: edge, half-diagonal and diagonal projections around the centre of a range. */
    fun squareLevels(low: Double, high: Double): List<Double> {
        if (!low.isFinite() || !high.isFinite() || low <= 0.0 || high <= low) return emptyList()
        val center = (low + high) / 2.0
        val half = (high - low) / 2.0
        val diagHalf = half * sqrt(2.0)
        return listOf(low, center - diagHalf, center - half / sqrt(2.0), center, center + half / sqrt(2.0), center + diagHalf, high)
            .filter { it > 0.0 }
    }

    /** Triangle: 120-degree rotations and the height ratios of an equilateral triangle. */
    fun triangleLevels(low: Double, high: Double): List<Double> {
        if (!low.isFinite() || !high.isFinite() || low <= 0.0 || high <= low) return emptyList()
        val range = high - low
        val h = range * sqrt(3.0) / 2.0
        val third = range / 3.0
        return listOf(low, low + third, low + range * 0.5, high - h / sqrt(3.0), high, low + h)
            .filter { it > 0.0 && it.isFinite() }
            .distinct()
    }

    /** Polygonal number price grid: anchor +/- P(s,k)*unit. */
    fun polygonalLevels(anchorPrice: Double, unit: Double, sides: Int, count: Int, up: Boolean = true): List<Double> =
        Sequences.priceLevels(anchorPrice, unit, Sequences.polygonal(sides, count), up)

    /**
     * Logarithmic spiral: P(theta) = P0 * exp(b * theta), b = ln(phi) / (pi/2)
     * so each quarter turn multiplies price by phi. Negative theta divides.
     */
    fun spiralLevels(anchorPrice: Double, turns: Double = 1.0, stepsPerTurn: Int = 8): List<Double> {
        if (!anchorPrice.isFinite() || anchorPrice <= 0.0 || !turns.isFinite() || turns <= 0.0) return emptyList()
        require(stepsPerTurn >= 1)
        val b = ln(GoldenRatio.PHI) / (PI / 2.0)
        val count = (turns * stepsPerTurn).toInt().coerceAtMost(256)
        return (0..count).map { i ->
            val theta = 2.0 * PI * i / stepsPerTurn
            anchorPrice * exp(b * theta)
        }.filter { it.isFinite() && it > 0.0 }
    }

    /** Symmetry axis price of a confirmed range: midpoint. */
    fun symmetryAxis(low: Double, high: Double): Double? =
        if (low.isFinite() && high.isFinite() && high > low && low > 0.0) (low + high) / 2.0 else null

    /** Rotation of a vector around [center] in price space. */
    fun rotate(center: Double, price: Double, angleDeg: Double): Double {
        val dx = price - center
        val rad = angleDeg * PI / 180.0
        return center + dx * cos(rad)
    }
}

/** Engine 17 - price-time squaring in normalised coordinates. */
object PriceTimeSquaring {
    /**
     * One square leg of [range] price units over [durationBars] bars defines
     * the 1x1 diagonal. At [barIndex] the diagonal price is
     * P0 + sign * range * (barIndex - anchorBar) / durationBars.
     */
    fun diagonalPrice(anchorPrice: Double, range: Double, anchorBar: Int, durationBars: Int, barIndex: Int, up: Boolean = true): Double? {
        if (!anchorPrice.isFinite() || !range.isFinite() || range <= 0.0 || durationBars <= 0) return null
        val elapsed = barIndex - anchorBar
        if (elapsed <= 0) return null
        return anchorPrice + (if (up) 1.0 else -1.0) * range * elapsed / durationBars
    }

    /** Normalised coordinates (time fraction, price fraction) of a point in the square. */
    fun normalised(anchorPrice: Double, range: Double, anchorBar: Int, durationBars: Int, barIndex: Int, price: Double): Pair<Double, Double>? {
        if (range <= 0.0 || durationBars <= 0 || !price.isFinite()) return null
        return (barIndex - anchorBar).toDouble() / durationBars to (price - anchorPrice) / range
    }

    /** Angle (degrees) from the square diagonal for a normalised point. */
    fun diagonalAngle(x: Double, y: Double): Double = Math.toDegrees(kotlin.math.atan2(y, x))

    /** When two diagonal rays cross: (time offset, price), or null when parallel or behind. */
    fun forwardIntersection(
        anchorPriceA: Double,
        slopeA: Double,
        anchorBarA: Int,
        anchorPriceB: Double,
        slopeB: Double,
        anchorBarB: Int,
    ): Pair<Int, Double>? {
        if (!anchorPriceA.isFinite() || !anchorPriceB.isFinite() || !slopeA.isFinite() || !slopeB.isFinite()) return null
        if (abs(slopeA - slopeB) < 1e-12) return null
        val bar = (anchorPriceB - anchorPriceA + slopeA * anchorBarA - slopeB * anchorBarB) / (slopeA - slopeB)
        if (!bar.isFinite()) return null
        val rounded = kotlin.math.round(bar).toInt()
        if (rounded <= maxOf(anchorBarA, anchorBarB)) return null
        val price = anchorPriceA + slopeA * (rounded - anchorBarA)
        if (!price.isFinite() || price <= 0.0) return null
        return rounded to price
    }

    /** Bars needed for price to square its range at [atrPerBar] price units per bar. */
    fun barsToSquare(range: Double, atrPerBar: Double): Int? {
        if (!range.isFinite() || !atrPerBar.isFinite() || range <= 0.0 || atrPerBar <= 0.0) return null
        return kotlin.math.round(range / atrPerBar).toInt().coerceAtLeast(1)
    }
}

/** Engine 18 - numerical symmetry: reflection, repeated distances, temporal symmetry, recurrence. */
object NumericalSymmetry {
    /** Reflection of [origin] around an axis at [axis]. */
    fun reflect(axis: Double, origin: Double): Double = 2.0 * axis - origin

    /** Equal-distance projection: repeat the last swing distance [distance] from [pivot]. */
    fun repeatDistance(pivot: Double, distance: Double, up: Boolean): Double =
        pivot + (if (up) 1.0 else -1.0) * abs(distance)

    /** Temporal symmetry: the next bar where the mirrored leg should complete. */
    fun mirroredTime(pivotBar: Int, leftBar: Int): Int = pivotBar + (pivotBar - leftBar)

    /** Rotation cycle map: price rotated by 90 degrees around the range centre. */
    fun rotate90(center: Double, price: Double): Double = center - (price - center)

    /** Groups values that lie within [tolerance] of each other, in order of first value. */
    fun clusters(values: List<Double>, tolerance: Double): List<List<Double>> {
        require(tolerance >= 0.0)
        val out = ArrayList<MutableList<Double>>()
        for (v in values.sorted()) {
            val last = out.lastOrNull()
            if (last != null && abs(v - last.last()) <= tolerance) last += v else out += mutableListOf(v)
        }
        return out
    }

    /**
     * Quantified reflection score: 1 - meanError / (meanError + tolerance).
     * Exact symmetry (mean error 0) gives 1; a mean error equal to [tolerance] gives 0.5.
     */
    fun reflectionScore(values: List<Double>, axis: Double, tolerance: Double): Double {
        if (values.isEmpty() || !axis.isFinite() || !tolerance.isFinite() || tolerance <= 0.0) return 0.0
        val meanError = values.map { abs(it - axis) }.average()
        return (1.0 - meanError / (meanError + tolerance)).coerceIn(0.0, 1.0)
    }

    /** Recurrence rate: share of consecutive distances that repeat within [tolerance]. */
    fun recurrenceRate(distances: List<Double>, tolerance: Double): Pair<Double, Int> {
        if (distances.size < 2) return 0.0 to 0
        var hits = 0
        var checked = 0
        for (i in 1 until distances.size) {
            checked++
            if (abs(distances[i] - distances[i - 1]) <= tolerance) hits++
        }
        return (hits.toDouble() / checked) to hits
    }
}
