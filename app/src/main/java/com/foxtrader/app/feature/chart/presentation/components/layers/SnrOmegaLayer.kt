package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrVisualMode
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcome
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrStage
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import com.foxtrader.app.feature.snromega.presentation.SnrOmegaView

private val SnrFinished = Color(0xFF8A8F98)
private const val MAX_EXIT_MARKS = 60
private const val MAX_STAGE_MARKS = 120

/**
 * SNR OMEGA zones and signal results on the price chart.
 *
 * Everything is placed by candle time, because the engine reads a deeper history
 * than the chart holds. Nothing after the last chart candle is drawn, so the same
 * layer is safe in replay. Buy and sell arrows come from the shared signal layer.
 */
@Suppress("LongParameterList")
internal fun DrawScope.drawSnrOmega(
    analysis: SnrOmegaAnalysis,
    zones: List<SnrZone>,
    config: SnrOmegaConfig,
    selectedZoneId: String?,
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
) {
    val range = viewport.priceHigh - viewport.priceLow
    if (candles.isEmpty() || !cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return
    if (!range.isFinite() || range <= 0.0) return
    labelPaint.textSize = SL_LABEL_DP * density
    labelPaint.textAlign = Paint.Align.LEFT
    SnrDrawing(analysis, zones, config, selectedZoneId, candles, viewport, cw, ch, density).run { draw(labelPaint) }
}

@Suppress("LongParameterList")
private class SnrDrawing(
    private val analysis: SnrOmegaAnalysis,
    private val zones: List<SnrZone>,
    private val config: SnrOmegaConfig,
    private val selectedZoneId: String?,
    private val candles: List<Candle>,
    private val viewport: ChartViewport,
    private val cw: Float,
    private val ch: Float,
    private val scale: Float,
) {
    private val labels = ArrayList<OverlayLabel>()
    private val lastTime = candles.last().timestamp
    private val dash = PathEffect.dashPathEffect(floatArrayOf(4f * scale, 3f * scale))

    fun DrawScope.draw(paint: Paint) {
        zones.forEach { zone(it) }
        if (config.visualMode == SnrVisualMode.RESEARCH) stages()
        if (config.showSignals) signals()
        drawLabels(labels, cw, ch, scale, paint)
    }

    /** Screen position of a time. Times before the first candle sit on the left edge. */
    private fun x(time: Long): Float {
        val at = candles.binarySearchBy(time) { it.timestamp }
        return viewport.xForIndex((if (at >= 0) at else (-at - 2).coerceAtLeast(0)).toFloat(), cw)
    }

    private fun color(zone: SnrZone): Color = when {
        zone.lifecycle.isTerminal || zone.lifecycle == SnrLifecycle.BROKEN -> SnrFinished
        zone.role == SnrRole.SUPPORT -> SlBuyColor
        else -> SlSellColor
    }

    private fun DrawScope.zone(zone: SnrZone) {
        val from = SnrOmegaView.visibleFrom(zone)
        if (from > lastTime) return
        val left = x(from).coerceAtLeast(0f)
        val right = SnrOmegaView.visibleUntil(zone)?.let { x(it) }?.coerceAtMost(cw) ?: cw
        val top = viewport.yForPrice(zone.upper, ch)
        val bottom = viewport.yForPrice(zone.lower, ch)
        if (!top.isFinite() || !bottom.isFinite() || bottom < 0f || top > ch || right <= left) return
        val y0 = top.coerceIn(0f, ch)
        val y1 = bottom.coerceIn(0f, ch)
        val height = (y1 - y0).coerceAtLeast(1.5f * scale)
        val color = color(zone)
        val selected = zone.id == selectedZoneId
        val candidate = zone.lifecycle == SnrLifecycle.CANDIDATE
        drawRect(color.copy(alpha = if (selected) 0.26f else 0.12f), Offset(left, y0), Size(right - left, height))
        drawRect(
            color.copy(alpha = if (selected) 0.95f else 0.45f), Offset(left, y0), Size(right - left, height),
            style = Stroke(
                width = (if (selected) 1.6f else 0.8f) * scale,
                pathEffect = if (candidate || zone.lifecycle == SnrLifecycle.BREAK_PENDING) dash else null,
            ),
        )
        labels += OverlayLabel(
            text = text(zone), x = right - 3f * scale, baseline = y0 - 2f * scale, color = color,
            priority = if (selected) PRIORITY_EDGE else PRIORITY_OUTCOME + 1, alignRight = true, tag = selected,
        )
    }

    private fun text(zone: SnrZone): String {
        val name = "${zone.pattern.shortTag} ${zone.originTimeframe.label}"
        if (config.visualMode == SnrVisualMode.SMART) return name
        val also = zone.confluentTimeframes.filter { it != zone.originTimeframe }.joinToString("") { "+${it.label}" }
        return "$name$also · ${zone.lifecycle.name.lowercase().replace('_', ' ')} · ${zone.encounterCount}× · score ${zone.strength}"
    }

    /** Where predictions were written down, coloured by what happened afterwards. */
    private fun DrawScope.stages() {
        val outcomes = analysis.outcomes.associateBy { it.snapshotId }
        val first = candles.first().timestamp
        analysis.snapshots.asReversed().asSequence()
            .filter { it.stage == SnrStage.APPROACH_NEAR || it.stage == SnrStage.CONTACT }
            .takeWhile { it.timestamp >= first }.filter { it.timestamp <= lastTime }.take(MAX_STAGE_MARKS)
            .forEach { snapshot ->
                val at = x(snapshot.timestamp)
                val y = viewport.yForPrice(snapshot.price, ch)
                if (at !in 0f..cw || !y.isFinite() || y !in 0f..ch) return@forEach
                val color = when (outcomes[snapshot.id]?.outcome) {
                    SnrOutcome.REVERSAL -> SlBuyColor
                    SnrOutcome.BREAKOUT -> SlSellColor
                    SnrOutcome.UNRESOLVED -> SlTimeColor
                    null -> DnAmber
                }
                if (snapshot.stage == SnrStage.CONTACT) drawCircle(color, 2.2f * scale, Offset(at, y))
                else drawCircle(color, 2.2f * scale, Offset(at, y), style = Stroke(1f * scale))
            }
    }

    private fun DrawScope.signals() {
        val first = candles.first().timestamp
        for (signal in analysis.signals.asReversed().take(MAX_EXIT_MARKS)) {
            if (signal.timestamp < first) break
            val result = analysis.results[signal.id]
            val exitTime = result?.exitTimestamp
            val exitPrice = result?.exitPrice
            if (result != null && result.exit != SnrExit.OPEN && exitTime != null && exitPrice != null) {
                val at = x(exitTime)
                val y = viewport.yForPrice(exitPrice, ch)
                if (exitTime > lastTime || at !in 0f..cw || !y.isFinite() || y !in 0f..ch) continue
                val r = result.grossR ?: 0.0
                val color = if (r >= 0.0) SlBuyColor else SlSellColor
                drawCircle(color, 3f * scale, Offset(at, y), style = Stroke(1.4f * scale))
                labels += OverlayLabel(
                    "${result.exit.name} ${HighWinFormat.r(r)}", at + 5f * scale, y + 3f * scale, color, PRIORITY_OUTCOME,
                )
            } else if (signal === analysis.signals.last()) {
                level(signal.entry, signal.timestamp, SlTimeColor, "entry")
                level(signal.stopLoss, signal.timestamp, SlSellColor, "SL")
                level(signal.takeProfit, signal.timestamp, SlBuyColor, "TP")
            }
        }
    }

    private fun DrawScope.level(price: Double, from: Long, color: Color, name: String) {
        val y = viewport.yForPrice(price, ch)
        val left = x(from).coerceAtLeast(0f)
        if (!y.isFinite() || y !in 0f..ch || left >= cw) return
        drawLine(color, Offset(left, y), Offset(cw, y), 1f * scale, pathEffect = dash)
        labels += OverlayLabel(
            "SNR $name ${HighWinFormat.price(price)}", cw - 3f * scale, y - 3f * scale, color, PRIORITY_OPEN_TRADE,
            alignRight = true, tag = true,
        )
    }
}
