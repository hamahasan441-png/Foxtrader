package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.ui.theme.ChartPalette
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Layer 1 — viewport-culled candle bodies and wicks.
//
// Pure draw code - no Compose state - which is what keeps it cheap enough for
// the 120fps budget. Paints and scratch buffers are reused across frames.
//
// Rendering rules (why candles looked "broken" before):
// - Bodies and wicks were drawn at fractional coordinates with anti-aliasing
//   off, so the rasteriser rounded each edge independently: neighbouring
//   candles came out one pixel wider or narrower, and the wick drifted off the
//   body's centre as the chart panned. Every candle now uses one integer body
//   width and one integer wick width per frame, the wick is centred inside the
//   body by construction, and each edge is snapped to the pixel grid once.
// - A bar whose open or close lies outside its high/low (a provider glitch or
//   a half-updated live bar) drew a body poking out of its wick. The drawn
//   range is widened to contain the body, and a non-finite bar is skipped
//   instead of reaching the native canvas.

private var bullLineScratch = FloatArray(1024)
private var bearLineScratch = FloatArray(1024)

private val bullPaint = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }
private val bearPaint = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }
private var paintsInitialised = false

private fun ensurePaints() {
    if (paintsInitialised) return
    bullPaint.color = ChartPalette.CandleUp.toArgb()
    bearPaint.color = ChartPalette.CandleDown.toArgb()
    paintsInitialised = true
}

private fun ensureCapacity(buffer: FloatArray, needed: Int): FloatArray =
    if (buffer.size >= needed) buffer
    else FloatArray(Integer.highestOneBit(max(needed - 1, 1)) shl 1)

private fun Candle.isDrawable(): Boolean =
    open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite()

/**
 * Candle bodies + wicks — viewport culled, pixel snapped, glitch tolerant.
 */
internal fun DrawScope.drawCandleLayer(
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
) {
    val start = max(0, viewport.startIndex.toInt())
    val end = min(candles.size, (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    if (end <= start || cw <= 0f || ch <= 0f) return
    val barWidth = viewport.barWidthPx(cw)
    if (!barWidth.isFinite() || barWidth <= 0f) return
    ensurePaints()

    val canvas = drawContext.canvas.nativeCanvas

    if (barWidth < THIN_BAR_THRESHOLD_PX) {
        drawThinBars(candles, viewport, cw, ch, start, end, barWidth)
        return
    }

    val widths = candleWidths(barWidth, density)
    val bodyW = widths.body
    val wickW = widths.wick
    val wickInset = (bodyW - wickW) / 2
    val halfBody = bodyW / 2f

    for (i in start until end) {
        val c = candles[i]
        if (!c.isDrawable()) continue
        val cx = viewport.xForIndex(i + 0.5f, cw)
        if (!cx.isFinite()) continue

        val top = max(c.high, max(c.open, c.close))
        val bottom = min(c.low, min(c.open, c.close))
        val yHigh = viewport.yForPrice(top, ch)
        val yLow = viewport.yForPrice(bottom, ch)
        val yOpen = viewport.yForPrice(c.open, ch)
        val yClose = viewport.yForPrice(c.close, ch)
        if (!yHigh.isFinite() || !yLow.isFinite() || !yOpen.isFinite() || !yClose.isFinite()) continue
        // Fully off-screen vertically: nothing to draw.
        if (yLow < 0f || yHigh > ch) continue

        val paint = if (c.isBullish) bullPaint else bearPaint
        val left = (cx - halfBody).roundToInt().toFloat()
        val right = left + bodyW

        // Wick: one rectangle, exactly centred in the body.
        val wickLeft = left + wickInset
        val wickTop = floor(yHigh)
        val wickBottom = max(wickTop + 1f, floor(yLow) + 1f)
        canvas.drawRect(wickLeft, wickTop, wickLeft + wickW, wickBottom, paint)

        // Body: at least one pixel tall so a doji is still a visible tick.
        val bodyTop = floor(min(yOpen, yClose))
        val bodyBottom = max(bodyTop + 1f, floor(max(yOpen, yClose)) + 1f)
        canvas.drawRect(left, bodyTop, right, bodyBottom, paint)
    }
}

/**
 * Very zoomed-out view: one vertical line per pixel column, merging the bars
 * that fall into the same column so the shape of the range is preserved.
 */
private fun DrawScope.drawThinBars(
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    start: Int,
    end: Int,
    barWidth: Float,
) {
    val canvas = drawContext.canvas.nativeCanvas
    val visible = end - start
    bullLineScratch = ensureCapacity(bullLineScratch, visible * 4)
    bearLineScratch = ensureCapacity(bearLineScratch, visible * 4)
    val bullPts = bullLineScratch
    val bearPts = bearLineScratch
    var bullCount = 0
    var bearCount = 0

    val lineWidth = barWidth.coerceIn(1f, 1.5f)
    var colX = Float.NaN
    var colHigh = 0f
    var colLow = 0f
    var colOpen = 0.0
    var colClose = 0.0

    fun flushColumn() {
        if (colX.isNaN()) return
        val bottom = max(colLow, colHigh + 1f)
        if (colClose >= colOpen) {
            bullPts[bullCount++] = colX; bullPts[bullCount++] = colHigh
            bullPts[bullCount++] = colX; bullPts[bullCount++] = bottom
        } else {
            bearPts[bearCount++] = colX; bearPts[bearCount++] = colHigh
            bearPts[bearCount++] = colX; bearPts[bearCount++] = bottom
        }
    }

    for (i in start until end) {
        val c = candles[i]
        if (!c.isDrawable()) continue
        val cx = floor(viewport.xForIndex(i + 0.5f, cw)) + 0.5f
        val yHigh = viewport.yForPrice(max(c.high, max(c.open, c.close)), ch)
        val yLow = viewport.yForPrice(min(c.low, min(c.open, c.close)), ch)
        if (!cx.isFinite() || !yHigh.isFinite() || !yLow.isFinite()) continue
        if (!colX.isNaN() && cx == colX) {
            if (yHigh < colHigh) colHigh = yHigh
            if (yLow > colLow) colLow = yLow
            colClose = c.close
        } else {
            flushColumn()
            colX = cx
            colHigh = yHigh
            colLow = yLow
            colOpen = c.open
            colClose = c.close
        }
    }
    flushColumn()

    bullPaint.strokeWidth = lineWidth
    bearPaint.strokeWidth = lineWidth
    if (bullCount > 0) canvas.drawLines(bullPts, 0, bullCount, bullPaint)
    if (bearCount > 0) canvas.drawLines(bearPts, 0, bearCount, bearPaint)
}

private const val THIN_BAR_THRESHOLD_PX = 3f
