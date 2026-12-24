package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.foxtrader.app.domain.usecase.liquiditysweep.LevelSource
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquidityLevel
import com.foxtrader.app.feature.chart.presentation.chartOverlayLabelBaseline
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport

private val BuySideLevel = Color(0xFFE8836B)
private val SellSideLevel = Color(0xFF4FC3A1)
private val LevelDash = PathEffect.dashPathEffect(floatArrayOf(7f, 6f))

private const val LABEL_DP = 8.5f
private const val LINE_DP = 1.1f

/**
 * The liquidity a sweep may still target, each from the bar it became known on
 * to the right edge. Taking the level above sets up a sell and the one below a
 * buy, which is what the colours say.
 */
internal fun DrawScope.drawLiquiditySweepLevels(
    levels: List<LiquidityLevel>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
) {
    if (!cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return

    val scale = density
    labelPaint.textSize = LABEL_DP * scale
    labelPaint.textAlign = Paint.Align.LEFT

    for (level in levels) {
        val y = viewport.yForPrice(level.price, ch)
        if (!y.isFinite() || y !in 0f..ch) continue
        val left = viewport.xForIndex(level.knownFromIndex.toFloat(), cw).coerceIn(0f, cw)
        if (left >= cw) continue

        val color = if (level.aboveMarket) BuySideLevel else SellSideLevel
        drawLine(
            color = color.copy(alpha = 0.62f),
            start = Offset(left, y),
            end = Offset(cw, y),
            strokeWidth = LINE_DP * scale,
            pathEffect = LevelDash,
        )

        val label = "${level.source.shortLabel()} ${level.timeframe.label}"
        val textWidth = labelPaint.measureText(label)
        if (cw - left < textWidth * 2.2f) continue
        // A stacked pane can be shorter than one label line.
        val baseline = chartOverlayLabelBaseline(
            requested = y - 3f * scale,
            textSize = labelPaint.textSize,
            chartHeight = ch,
        ) ?: continue
        labelPaint.color = color.copy(alpha = 0.95f).toArgb()
        drawContext.canvas.nativeCanvas.drawText(label, left + 4f * scale, baseline, labelPaint)
    }
}

private fun LevelSource.shortLabel(): String = when (this) {
    LevelSource.MTF_SWING, LevelSource.HTF_SWING -> "Swing"
    LevelSource.EQUAL_LEVELS -> "EQ"
    LevelSource.PREVIOUS_HTF_RANGE -> "Prev"
}
