package com.foxtrader.app.feature.chart.presentation.components.layers

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

// Pure candle geometry, kept free of android.graphics so it is JVM-testable.

/**
 * Integer body and wick widths for one frame.
 *
 * The body keeps a visible gap to its neighbour (at least one pixel), and the
 * wick width has the same parity as the body width so `(body - wick) / 2` is a
 * whole number of pixels: the wick sits exactly in the middle.
 */
internal data class CandleWidths(val body: Int, val wick: Int)

internal fun candleWidths(barWidth: Float, density: Float): CandleWidths {
    val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val slot = barWidth.takeIf { it.isFinite() && it > 0f } ?: 1f
    val gap = max(1f, slot * 0.2f)
    var body = floor(slot - gap).toInt().coerceAtLeast(1)
    var wick = (safeDensity * 0.5f).roundToInt().coerceIn(1, 3)
    if (wick > body) wick = body
    if ((body - wick) % 2 != 0) {
        if (body > wick + 1) body -= 1 else wick = max(1, wick - 1)
        if ((body - wick) % 2 != 0) body += 1
    }
    return CandleWidths(body = body, wick = wick)
}
