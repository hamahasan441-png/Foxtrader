package com.foxtrader.app.domain.usecase.snromega

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Numerics that cannot return a non-finite value unless "unknown" (NaN) is the honest answer. */
internal object SnrMath {
    const val EPSILON = 1e-12

    fun ratio(numerator: Double, denominator: Double, fallback: Double = 0.0): Double {
        if (!numerator.isFinite() || !denominator.isFinite() || abs(denominator) <= EPSILON) return fallback
        val value = numerator / denominator
        return if (value.isFinite()) value else fallback
    }

    fun clamp(value: Double, low: Double, high: Double): Double =
        if (value.isNaN()) (low + high) / 2.0 else max(low, min(high, value))

    fun unit(value: Double): Double = clamp(value, -1.0, 1.0)

    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /** D = 1 - latest / max(first, ε), or NaN with fewer than two reactions. */
    fun reactionDecay(reactions: List<Double>): Double {
        if (reactions.size < 2) return Double.NaN
        return clamp(1.0 - reactions.last() / max(reactions.first(), DECAY_FLOOR), -1.0, 1.0)
    }

    /** Least-squares slope of [values] against 0..n-1. */
    fun slope(values: DoubleArray): Double {
        val n = values.size
        if (n < 2) return 0.0
        val meanX = (n - 1) / 2.0
        var meanY = 0.0
        for (v in values) meanY += v
        meanY /= n
        var xy = 0.0
        var xx = 0.0
        for (i in 0 until n) {
            val dx = i - meanX
            xy += dx * (values[i] - meanY)
            xx += dx * dx
        }
        return ratio(xy, xx)
    }

    /** 95% Wilson interval for a proportion that may be a smoothed estimate. */
    fun wilson(proportion: Double, samples: Double): Pair<Double, Double> {
        if (samples <= 0.0) return 0.0 to 1.0
        val z = 1.959963984540054
        val z2 = z * z
        val denominator = 1.0 + z2 / samples
        val centre = (proportion + z2 / (2.0 * samples)) / denominator
        val half = z * sqrt(proportion * (1.0 - proportion) / samples + z2 / (4.0 * samples * samples)) / denominator
        return clamp(centre - half, 0.0, 1.0) to clamp(centre + half, 0.0, 1.0)
    }

    /** FNV-1a, used for identities that must be equal across devices and restarts. */
    fun fnv64(text: String): String {
        var hash = -0x340d631b7bdddcdbL
        for (ch in text) {
            hash = hash xor ch.code.toLong()
            hash *= 0x100000001b3L
        }
        return java.lang.Long.toHexString(hash).padStart(16, '0')
    }

    private const val DECAY_FLOOR = 0.10
}
