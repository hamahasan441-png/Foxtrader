package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.stronglevel.ExitReason
import com.foxtrader.app.domain.usecase.stronglevel.LevelSource
import com.foxtrader.app.domain.usecase.stronglevel.LevelState
import com.foxtrader.app.domain.usecase.stronglevel.PoiTimeframe
import com.foxtrader.app.domain.usecase.stronglevel.PoiType
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelPoi
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import com.foxtrader.app.feature.chart.presentation.chartOverlayLabelBaseline
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import java.util.Locale

private val SlD1Color = Color(0xFFD4A84E)
private val SlH4Color = Color(0xFF7FA6D9)
private val SlBuyColor = Color(0xFF3FBF8F)
private val SlSellColor = Color(0xFFE0655A)
private val SlSkippedColor = Color(0xFF8A8F98)
private val SlTimeColor = Color(0xFFB0B6C0)
private const val SL_LABEL_DP = 8.5f

/**
 * Chart overlay for Strong Level Breakout + POI on the main price chart.
 *
 * - D1 / H4 level lines: thin solid when active, thick dashed when armed.
 * - Fresh POI zones: translucent boxes, drawn from their activation bar and
 *   only when they intersect the visible price range.
 * - OK signals: BUY/SELL arrow at entry with entry, SL and TP lines and the
 *   outcome marker (SL / TP / TIME with gross R).
 * - Skipped signals: small grey dots at entry.
 *
 * Nothing is drawn before a level, zone or signal was confirmed: every shape
 * starts at its activation / signal bar. No look-ahead.
 */
internal fun DrawScope.drawStrongLevelOverlay(
    state: StrongLevelViewState,
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
    settings: StrongLevelSettings,
) {
    if (candles.isEmpty() || !state.supportedSymbol || !state.enabled) return
    if (!cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return
    // Without enough history the engine does not run: no levels or zones, but the
    // recorded signal history stays on the chart.
    val studyReady = !state.insufficientData
    val hi = viewport.priceHigh
    val lo = viewport.priceLow
    val range = hi - lo
    if (!hi.isFinite() || !lo.isFinite() || range <= 0.0) return

    val scale = density
    labelPaint.textSize = SL_LABEL_DP * scale
    labelPaint.textAlign = Paint.Align.LEFT
    val pad = range * 0.02
    val lastTime = candles.last().timestamp

    fun indexAtOrBefore(timeMs: Long): Int {
        var low = 0
        var high = candles.size - 1
        var ans = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (candles[mid].timestamp <= timeMs) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }

    fun xAtOrClamp(timeMs: Long): Float {
        val idx = indexAtOrBefore(timeMs)
        if (idx < 0) return 0f
        return viewport.xForIndex(idx.toFloat(), cw).coerceIn(0f, cw)
    }

    fun drawLabel(text: String, x: Float, y: Float, color: Color) {
        val textWidth = labelPaint.measureText(text)
        val baseline = chartOverlayLabelBaseline(
            requested = y - 3f * scale,
            textSize = labelPaint.textSize,
            chartHeight = ch,
        ) ?: return
        labelPaint.color = color.copy(alpha = 0.95f).toArgb()
        val left = x.coerceIn(0f, (cw - textWidth - 2f * scale).coerceAtLeast(0f))
        drawContext.canvas.nativeCanvas.drawText(text, left, baseline, labelPaint)
    }

    // Skip labels that would overlap a label already drawn at almost the same height.
    val drawnLabelYs = ArrayList<Float>()
    fun drawLabelIfFree(text: String, x: Float, y: Float, color: Color) {
        val spacing = labelPaint.textSize + 2f * scale
        if (drawnLabelYs.any { kotlin.math.abs(it - y) < spacing }) return
        drawLabel(text, x, y, color)
        drawnLabelYs.add(y)
    }

    // ---- Fresh POI zones near the visible price range ----
    if (studyReady && settings.overlayPois) {
        for (z in state.pois) {
            if (!z.freshAtEnd) continue
            if (z.high < lo - pad || z.low > hi + pad) continue
            if (z.activeFromUtcMs > lastTime) continue
            val left = xAtOrClamp(z.activeFromUtcMs)
            if (left >= cw - 2f) continue
            val top = viewport.yForPrice(z.high, ch)
            val bottom = viewport.yForPrice(z.low, ch)
            if (!top.isFinite() || !bottom.isFinite() || bottom < 0f || top > ch) continue
            val topC = top.coerceIn(0f, ch)
            val bottomC = bottom.coerceIn(0f, ch)
            if (bottomC - topC < 1f) continue
            val color = if (z.type == PoiType.DEMAND) SlBuyColor else SlSellColor
            val size = Size(cw - left, bottomC - topC)
            drawRect(color = color.copy(alpha = 0.12f), topLeft = Offset(left, topC), size = size)
            drawRect(color = color.copy(alpha = 0.55f), topLeft = Offset(left, topC), size = size, style = Stroke(width = 1f))
            if (bottomC - topC >= labelPaint.textSize + 4f * scale) {
                drawLabelIfFree(poiText(z), left + 3f * scale, topC + labelPaint.textSize + 2f * scale, color)
            }
        }
    }

    // ---- Level lines labelled D1 / H4; armed levels get a distinct dashed style ----
    if (studyReady && settings.overlayLevels) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f * scale, 5f * scale))
        for (l in state.levels) {
            if (l.state != LevelState.ACTIVE && !l.isArmed) continue
            if (l.price < lo - pad || l.price > hi + pad) continue
            val y = viewport.yForPrice(l.price, ch)
            if (!y.isFinite() || y < 0f || y > ch) continue
            val left = xAtOrClamp(l.activeFromUtcMs)
            if (cw - left < 2f) continue
            val color = if (l.source == LevelSource.D1) SlD1Color else SlH4Color
            if (l.isArmed) {
                drawLine(
                    color = color,
                    start = Offset(left, y),
                    end = Offset(cw, y),
                    strokeWidth = 2.2f * scale,
                    pathEffect = dash,
                )
                val side = if (l.state == LevelState.ARMED_BUY) "ARMED BUY" else "ARMED SELL"
                drawLabelIfFree("${l.source.label} $side ${formatPrice(l.price)}", left + 3f * scale, y, Color.White)
            } else {
                drawLine(
                    color = color.copy(alpha = 0.65f),
                    start = Offset(left, y),
                    end = Offset(cw, y),
                    strokeWidth = 1.0f * scale,
                )
                drawLabelIfFree("${l.source.label} ${formatPrice(l.price)}", left + 3f * scale, y, color)
            }
        }
    }

    // ---- Signals: arrows, entry/SL/TP lines, outcome, skipped grey dots ----
    if (settings.overlaySignals) {
        for (s in state.signals) {
            val idx = indexAtOrBefore(s.timeUtcMs)
            if (idx < 0) continue
            val x = viewport.xForIndex(idx.toFloat(), cw)
            if (x < -1f || x > cw) continue
            val yEntry = viewport.yForPrice(s.entry, ch)
            if (!yEntry.isFinite() || yEntry < 0f || yEntry > ch) continue
            if (s.status != SignalStatus.OK) {
                drawCircle(color = SlSkippedColor.copy(alpha = 0.9f), radius = 2.6f * scale, center = Offset(x, yEntry))
                continue
            }
            val color = if (s.side == SignalSide.BUY) SlBuyColor else SlSellColor
            val ySl = viewport.yForPrice(s.sl, ch)
            val yTp = viewport.yForPrice(s.tp, ch)
            // Entry/SL/TP run to the exit for a closed trade, to the right edge only while open.
            val xEnd = s.exitTimeUtcMs
                ?.let { indexAtOrBefore(it) }
                ?.takeIf { it >= 0 }
                ?.let { viewport.xForIndex(it.toFloat(), cw).coerceIn(x, cw) }
                ?: cw
            if (yTp in 0f..ch) {
                drawLine(SlBuyColor.copy(alpha = 0.5f), Offset(x, yTp), Offset(xEnd, yTp), strokeWidth = 1f * scale)
            }
            if (ySl in 0f..ch) {
                drawLine(SlSellColor.copy(alpha = 0.5f), Offset(x, ySl), Offset(xEnd, ySl), strokeWidth = 1f * scale)
            }
            drawLine(color.copy(alpha = 0.8f), Offset(x, yEntry), Offset(xEnd, yEntry), strokeWidth = 1.2f * scale)

            val a = 6.5f * scale
            val path = Path()
            if (s.side == SignalSide.BUY) {
                path.moveTo(x, yEntry - a)
                path.lineTo(x - a, yEntry + a * 0.75f)
                path.lineTo(x + a, yEntry + a * 0.75f)
            } else {
                path.moveTo(x, yEntry + a)
                path.lineTo(x - a, yEntry - a * 0.75f)
                path.lineTo(x + a, yEntry - a * 0.75f)
            }
            path.close()
            drawPath(path, color)

            drawOutcome(s, viewport, cw, ch, scale, ::indexAtOrBefore, ::drawLabel)
        }
    }
}

private fun DrawScope.drawOutcome(
    signal: StrongLevelSignal,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    scale: Float,
    indexAtOrBefore: (Long) -> Int,
    drawLabel: (String, Float, Float, Color) -> Unit,
) {
    val exitTime = signal.exitTimeUtcMs ?: return
    val exitPrice = signal.exitPrice ?: return
    val idx = indexAtOrBefore(exitTime)
    val x = if (idx >= 0) viewport.xForIndex(idx.toFloat(), cw).coerceIn(0f, cw) else cw
    val y = viewport.yForPrice(exitPrice, ch)
    if (!y.isFinite() || y < 0f || y > ch) return
    val color = when (signal.exitReason) {
        ExitReason.TP -> SlBuyColor
        ExitReason.SL -> SlSellColor
        ExitReason.TIME -> SlTimeColor
        null -> SlSkippedColor
    }
    drawCircle(color = color, radius = 3.4f * scale, center = Offset(x, y), style = Stroke(width = 1.6f * scale))
    val reason = signal.exitReason?.name ?: return
    val r = signal.rGross?.let { String.format(Locale.US, "%+.2fR", it) } ?: ""
    drawLabel("$reason $r", x + 5f * scale, y, color)
}

private fun poiText(z: StrongLevelPoi): String =
    "${z.timeframe.label} ${z.type.name}"

private fun formatPrice(v: Double): String = String.format(Locale.US, "%.2f", v)

@Suppress("unused")
private val poiTimeframes: List<PoiTimeframe> = PoiTimeframe.entries
