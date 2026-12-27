package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.feature.chart.presentation.ImmutableDoubleSeries
import com.foxtrader.app.feature.chart.presentation.ImmutableIntSeries
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.ui.theme.ChartPalette
import com.foxtrader.app.ui.theme.FoxBearish
import com.foxtrader.app.ui.theme.FoxBullish
import kotlin.math.max
import kotlin.math.min

// Layer 2 — indicator overlays (EMA, Bollinger, SuperTrend, PSAR, VWAP, Ichimoku).
// Renderers are deliberately tolerant of short/partially-defined series because
// live candles can arrive one frame before their indicator arrays are refreshed.

private val IchimokuTenkanColor = ChartPalette.IchimokuTenkan
private val IchimokuKijunColor = ChartPalette.IchimokuKijun
private val IchimokuChikouColor = ChartPalette.IchimokuChikou.copy(alpha = 0.8f)
private val IchimokuBullishCloudColor = ChartPalette.IchimokuSpanA.copy(alpha = 0.12f)
private val IchimokuBearishCloudColor = ChartPalette.IchimokuSpanB.copy(alpha = 0.12f)
private val IchimokuSenkouAColor = ChartPalette.IchimokuSpanA.copy(alpha = 0.75f)
private val IchimokuSenkouBColor = ChartPalette.IchimokuSpanB.copy(alpha = 0.75f)
internal val SessionVwapColor = ChartPalette.Vwap
private const val IchimokuPrimaryStroke = 1.2f
private const val IchimokuChikouStroke = 0.8f

/** EMA/SMA indicator lines drawn over candles. */
internal fun DrawScope.drawIndicatorLayer(
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    emaShort: ImmutableDoubleSeries?,
    emaLong: ImmutableDoubleSeries?,
) {
    val start = max(0, viewport.startIndex.toInt())
    val end = min(candles.size, (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    if (emaShort != null) {
        drawEmaLine(viewport, cw, ch, emaShort, start, min(end, emaShort.size), ChartPalette.EmaFast.copy(alpha = 0.9f))
    }
    if (emaLong != null) {
        drawEmaLine(viewport, cw, ch, emaLong, start, min(end, emaLong.size), ChartPalette.EmaSlow.copy(alpha = 0.85f))
    }
}

private val linePathScratch = Path()

private fun lodStride(start: Int, end: Int, cw: Float): Int {
    val points = end - start
    if (points <= 0) return 1
    val maxPoints = cw.toInt().coerceAtLeast(2)
    return if (points <= maxPoints) 1 else (points + maxPoints - 1) / maxPoints
}

/**
 * Next sampled index when a line is down-sampled.
 *
 * Samples sit on absolute multiples of [stride] (plus the first and last
 * visible point). Sampling relative to the first visible bar meant every
 * one-bar pan picked a different set of points, so zoomed-out indicator lines
 * shimmered and changed shape while the chart was dragged.
 */
private fun nextSampleIndex(i: Int, stride: Int, end: Int): Int {
    if (stride <= 1) return i + 1
    val next = (i / stride + 1) * stride
    return if (next >= end - 1 && i < end - 1) end - 1 else next
}

/**
 * Indicator stroke in pixels for a width given at 1x.
 *
 * Widths were raw pixels, so on a 3x phone a "1.5" line was a jagged hairline.
 * Scaling with density (softly, capped at 2x) keeps lines smooth and even.
 */
internal fun DrawScope.indicatorStrokePx(base: Float): Float =
    base * (density * 0.65f).coerceIn(1f, 2f)

/**
 * Core batched polyline. NaN, Infinity, zero and negative prices split the path
 * rather than being forwarded to the viewport transform/native Canvas.
 */
private fun DrawScope.strokeSeriesPath(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    values: ImmutableDoubleSeries,
    start: Int,
    end: Int,
    color: Color,
    strokeWidth: Float,
) {
    val safeStart = start.coerceIn(0, values.size)
    val safeEnd = end.coerceIn(safeStart, values.size)
    if (safeEnd - safeStart < 2) return
    val stride = lodStride(safeStart, safeEnd, cw)
    val path = linePathScratch
    path.rewind()
    var penDown = false
    var hasSegment = false
    var i = safeStart
    while (i < safeEnd) {
        val v = values[i]
        if (!v.isDrawableIndicatorPrice()) {
            penDown = false
        } else {
            val x = viewport.xForIndex(i + 0.5f, cw)
            val y = viewport.yForPrice(v, ch)
            if (x.isFinite() && y.isFinite()) {
                if (penDown) {
                    path.lineTo(x, y)
                    hasSegment = true
                } else {
                    path.moveTo(x, y)
                    penDown = true
                }
            } else {
                penDown = false
            }
        }
        i = nextSampleIndex(i, stride, safeEnd)
    }
    if (hasSegment) {
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = indicatorStrokePx(strokeWidth), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

internal fun DrawScope.drawEmaLine(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    values: ImmutableDoubleSeries,
    start: Int,
    end: Int,
    color: Color,
) {
    strokeSeriesPath(viewport, cw, ch, values, start, end, color, strokeWidth = 1.5f)
}

internal fun DrawScope.drawLineSeries(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    values: ImmutableDoubleSeries,
    color: Color,
    strokeWidth: Float,
) {
    val start = max(0, viewport.startIndex.toInt())
    val end = min(values.size, (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    strokeSeriesPath(viewport, cw, ch, values, start, end, color, strokeWidth)
}

internal fun DrawScope.drawNaNSafeLineSeries(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    values: ImmutableDoubleSeries,
    color: Color,
    strokeWidth: Float,
) = drawLineSeries(viewport, cw, ch, values, color, strokeWidth)

internal fun DrawScope.drawAnchoredVwap(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    vwap: ImmutableDoubleSeries,
    upper: ImmutableDoubleSeries?,
    lower: ImmutableDoubleSeries?,
) {
    val lineColor = ChartPalette.AnchoredVwap
    val bandColor = ChartPalette.AnchoredVwap.copy(alpha = 0.45f)
    drawNaNSafeLineSeries(viewport, cw, ch, vwap, lineColor, 1.6f)
    if (upper != null) drawNaNSafeLineSeries(viewport, cw, ch, upper, bandColor, 1f)
    if (lower != null) drawNaNSafeLineSeries(viewport, cw, ch, lower, bandColor, 1f)
}

internal fun DrawScope.drawBollinger(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    upper: ImmutableDoubleSeries,
    middle: ImmutableDoubleSeries,
    lower: ImmutableDoubleSeries,
) {
    val bandColor = ChartPalette.Bollinger.copy(alpha = 0.55f)
    val midColor = ChartPalette.Bollinger.copy(alpha = 0.8f)
    drawLineSeries(viewport, cw, ch, upper, bandColor, 1.1f)
    drawLineSeries(viewport, cw, ch, lower, bandColor, 1.1f)
    drawLineSeries(viewport, cw, ch, middle, midColor, 1f)
}

private val bucketPathA = Path()
private val bucketPathB = Path()

/** SuperTrend line with invalid-point containment and short-array culling. */
internal fun DrawScope.drawSuperTrend(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    values: ImmutableDoubleSeries,
    dir: ImmutableIntSeries,
) {
    val start = max(0, viewport.startIndex.toInt())
    val end = min(minOf(values.size, dir.size), (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    if (end - start < 2) return

    val bullPath = bucketPathA
    val bearPath = bucketPathB
    bullPath.rewind()
    bearPath.rewind()
    var bullDown = false
    var bearDown = false
    var hasBull = false
    var hasBear = false
    var previousIndex: Int? = null

    for (i in start until end) {
        val value = values[i]
        if (!value.isDrawableIndicatorPrice() || (dir[i] != 1 && dir[i] != -1)) {
            previousIndex = null
            bullDown = false
            bearDown = false
            continue
        }
        val x = viewport.xForIndex(i + 0.5f, cw)
        val y = viewport.yForPrice(value, ch)
        if (!x.isFinite() || !y.isFinite()) {
            previousIndex = null
            bullDown = false
            bearDown = false
            continue
        }

        val prev = previousIndex
        if (prev != null) {
            val prevValue = values[prev]
            val prevX = viewport.xForIndex(prev + 0.5f, cw)
            val prevY = viewport.yForPrice(prevValue, ch)
            if (dir[i] == 1) {
                if (!bullDown) { bullPath.moveTo(prevX, prevY); bullDown = true }
                bullPath.lineTo(x, y)
                hasBull = true
                bearDown = false
            } else {
                if (!bearDown) { bearPath.moveTo(prevX, prevY); bearDown = true }
                bearPath.lineTo(x, y)
                hasBear = true
                bullDown = false
            }
        }
        previousIndex = i
    }

    val stroke = Stroke(width = indicatorStrokePx(1.8f), cap = StrokeCap.Round, join = StrokeJoin.Round)
    if (hasBull) drawPath(bullPath, FoxBullish.copy(alpha = 0.9f), style = stroke)
    if (hasBear) drawPath(bearPath, FoxBearish.copy(alpha = 0.9f), style = stroke)
}

private var sarPointScratch = FloatArray(512)
private val sarPointPaint = android.graphics.Paint().apply {
    color = ChartPalette.ParabolicSar.copy(alpha = 0.85f).toArgb()
    strokeWidth = 4f
    strokeCap = android.graphics.Paint.Cap.ROUND
    style = android.graphics.Paint.Style.STROKE
    isAntiAlias = true
}

internal fun DrawScope.drawParabolicSar(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    sar: ImmutableDoubleSeries,
) {
    val start = max(0, viewport.startIndex.toInt())
    val end = min(sar.size, (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    if (end <= start) return

    val needed = (end - start) * 2
    if (sarPointScratch.size < needed) {
        sarPointScratch = FloatArray(Integer.highestOneBit(needed - 1) shl 1)
    }
    val pts = sarPointScratch
    var count = 0
    for (i in start until end) {
        val price = sar[i]
        if (!price.isDrawableIndicatorPrice()) continue
        val y = viewport.yForPrice(price, ch)
        if (!y.isFinite() || y < 0f || y > ch) continue
        val x = viewport.xForIndex(i + 0.5f, cw)
        if (!x.isFinite()) continue
        pts[count++] = x
        pts[count++] = y
    }
    if (count > 0) {
        sarPointPaint.strokeWidth = indicatorStrokePx(2.6f)
        drawContext.canvas.nativeCanvas.drawPoints(pts, 0, count, sarPointPaint)
    }
}

internal fun DrawScope.drawIchimoku(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    tenkan: ImmutableDoubleSeries,
    kijun: ImmutableDoubleSeries,
    senkouA: ImmutableDoubleSeries,
    senkouB: ImmutableDoubleSeries,
    chikou: ImmutableDoubleSeries,
) {
    drawLineSeries(viewport, cw, ch, tenkan, IchimokuTenkanColor, IchimokuPrimaryStroke)
    drawLineSeries(viewport, cw, ch, kijun, IchimokuKijunColor, IchimokuPrimaryStroke)
    drawLineSeries(viewport, cw, ch, chikou, IchimokuChikouColor, IchimokuChikouStroke)

    val start = max(0, viewport.startIndex.toInt())
    val end = min(minOf(senkouA.size, senkouB.size), (viewport.startIndex + viewport.visibleBars).toInt() + 1)
    if (start < end) {
        val bullCloud = bucketPathA
        val bearCloud = bucketPathB
        bullCloud.rewind()
        bearCloud.rewind()
        var hasBullCloud = false
        var hasBearCloud = false
        var i = start

        while (i < end) {
            while (i < end && !isValidCloudPoint(senkouA[i], senkouB[i])) i++
            if (i >= end) break

            val runStart = i
            val runBullish = senkouA[i] >= senkouB[i]
            var runEnd = i
            i++
            while (
                i < end &&
                isValidCloudPoint(senkouA[i], senkouB[i]) &&
                (senkouA[i] >= senkouB[i]) == runBullish
            ) {
                runEnd = i
                i++
            }

            val path = if (runBullish) bullCloud else bearCloud
            // Bar centres (index + 0.5), the same x the Senkou lines use; the
            // cloud used to be drawn half a bar to the right of its own edges.
            val firstX = viewport.xForIndex(runStart + 0.5f, cw)
            val firstTop = viewport.yForPrice(max(senkouA[runStart], senkouB[runStart]), ch)
            if (!firstX.isFinite() || !firstTop.isFinite()) continue
            path.moveTo(firstX, firstTop)
            for (j in runStart..runEnd) {
                path.lineTo(
                    viewport.xForIndex(j + 0.5f, cw),
                    viewport.yForPrice(max(senkouA[j], senkouB[j]), ch),
                )
            }
            for (j in runEnd downTo runStart) {
                path.lineTo(
                    viewport.xForIndex(j + 0.5f, cw),
                    viewport.yForPrice(min(senkouA[j], senkouB[j]), ch),
                )
            }
            path.lineTo(
                viewport.xForIndex(runStart + 0.5f, cw),
                viewport.yForPrice(min(senkouA[runStart], senkouB[runStart]), ch),
            )
            path.close()
            if (runBullish) hasBullCloud = true else hasBearCloud = true
        }

        if (hasBullCloud) drawPath(bullCloud, IchimokuBullishCloudColor)
        if (hasBearCloud) drawPath(bearCloud, IchimokuBearishCloudColor)
    }
    drawLineSeries(viewport, cw, ch, senkouA, IchimokuSenkouAColor, 1f)
    drawLineSeries(viewport, cw, ch, senkouB, IchimokuSenkouBColor, 1f)
}

private val KeltnerBandColor = ChartPalette.Keltner.copy(alpha = 0.55f)
private val KeltnerMidColor = ChartPalette.Keltner.copy(alpha = 0.8f)
private val DonchianBandColor = ChartPalette.Donchian.copy(alpha = 0.55f)
private val DonchianMidColor = ChartPalette.Donchian.copy(alpha = 0.7f)

internal fun DrawScope.drawKeltnerChannel(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    upper: ImmutableDoubleSeries,
    middle: ImmutableDoubleSeries,
    lower: ImmutableDoubleSeries,
) {
    drawLineSeries(viewport, cw, ch, upper, KeltnerBandColor, 1.2f)
    drawLineSeries(viewport, cw, ch, lower, KeltnerBandColor, 1.2f)
    drawLineSeries(viewport, cw, ch, middle, KeltnerMidColor, 1f)
}

internal fun DrawScope.drawDonchianChannel(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    upper: ImmutableDoubleSeries,
    middle: ImmutableDoubleSeries,
    lower: ImmutableDoubleSeries,
) {
    drawLineSeries(viewport, cw, ch, upper, DonchianBandColor, 1.2f)
    drawLineSeries(viewport, cw, ch, lower, DonchianBandColor, 1.2f)
    drawLineSeries(viewport, cw, ch, middle, DonchianMidColor, 0.9f)
}

internal fun DrawScope.drawPivotLevels(
    levels: com.foxtrader.app.domain.usecase.indicators.PivotPoints.PivotLevels,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
) {
    val prices = doubleArrayOf(levels.r3, levels.r2, levels.r1, levels.pivot, levels.s1, levels.s2, levels.s3)
    for (row in prices.indices) {
        val label = PivotLabels[row]
        val price = prices[row]
        val color = PivotColors[row]
        if (!price.isDrawableIndicatorPrice()) continue
        val y = viewport.yForPrice(price, ch)
        if (!y.isFinite() || y < 0f || y > ch) continue

        val isPivot = label == "P"
        drawLine(
            color = color,
            start = Offset(0f, y),
            end = Offset(cw, y),
            strokeWidth = indicatorStrokePx(if (isPivot) 1.3f else 0.9f),
            pathEffect = if (isPivot) null else PivotDash,
        )
        labelPaint.color = color.copy(alpha = 1f).toArgb()
        drawContext.canvas.nativeCanvas.drawText(label, 6f * density, y - 3f * density, labelPaint)
    }
}

private fun Double.isDrawableIndicatorPrice(): Boolean = isFinite() && this > 0.0
private fun isValidCloudPoint(a: Double, b: Double): Boolean =
    a.isDrawableIndicatorPrice() && b.isDrawableIndicatorPrice()

private val PivotDash = PathEffect.dashPathEffect(floatArrayOf(8f, 7f), 0f)
private val PivotLabels = arrayOf("R3", "R2", "R1", "P", "S1", "S2", "S3")
private val PivotColors = arrayOf(
    ChartPalette.PivotResistance.copy(alpha = 0.55f),
    ChartPalette.PivotResistance.copy(alpha = 0.65f),
    ChartPalette.PivotResistance.copy(alpha = 0.75f),
    ChartPalette.PivotCentral.copy(alpha = 0.85f),
    ChartPalette.PivotSupport.copy(alpha = 0.75f),
    ChartPalette.PivotSupport.copy(alpha = 0.65f),
    ChartPalette.PivotSupport.copy(alpha = 0.55f),
)
