package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.sweephunter.SweepAnalysis
import com.foxtrader.app.domain.usecase.sweephunter.SweepExit
import com.foxtrader.app.domain.usecase.sweephunter.SweepHunterEngine
import com.foxtrader.app.domain.usecase.sweephunter.SweepMode
import com.foxtrader.app.domain.usecase.sweephunter.SweepStage
import com.foxtrader.app.domain.usecase.sweephunter.SweepTrade
import com.foxtrader.app.domain.usecase.sweephunter.SweepWatch
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat

/** Liquidity: levels and the wicks that took them. */
internal val SweepGold = Color(0xFFE8B84A)

/**
 * Sweep Hunter on the main price chart, on every timeframe. For each trade: the
 * swept level, a glow over the sweep, the entry arrow, the risk and reward boxes
 * and the result. Levels that are watched now run to the right edge with their
 * stage, and an open trade carries its live R.
 */
internal fun DrawScope.drawSweepHunterOverlay(
    analysis: SweepAnalysis,
    modes: Set<SweepMode>,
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
    SweepDrawing(candles, viewport, cw, ch, density).run { draw(analysis, modes, labelPaint) }
}

private class SweepDrawing(
    private val candles: List<Candle>,
    private val viewport: ChartViewport,
    private val cw: Float,
    private val ch: Float,
    private val scale: Float,
) {
    /** End of the last chart candle. In replay nothing after it may be shown. */
    private val horizon = candles.last().timestamp + barSpanMs(candles)
    private val livePrice = candles.last().close
    private val labels = ArrayList<OverlayLabel>()
    private val above = ArrayList<EdgeItem>()
    private val below = ArrayList<EdgeItem>()
    private val dash = PathEffect.dashPathEffect(floatArrayOf(4f * scale, 3f * scale))
    private val dots = PathEffect.dashPathEffect(floatArrayOf(1.5f * scale, 3f * scale))

    fun DrawScope.draw(analysis: SweepAnalysis, modes: Set<SweepMode>, paint: Paint) {
        analysis.trades(modes).forEach { if (it.timeUtcMs <= horizon) drawTrade(it, paint.textSize) }
        // Watched levels belong to now, so they are hidden while an older moment is shown.
        if (horizon >= analysis.untilUtcMs) analysis.watches.filter { it.mode in modes }.forEach { drawWatch(it) }
        drawEdgeTags(above, top = true, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawEdgeTags(below, top = false, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawLabels(labels, cw, ch, scale, paint)
    }

    /** Index of the chart candle that holds [timeMs]; -1 before the first one. */
    private fun indexAt(timeMs: Long): Int {
        val i = candles.binarySearchBy(timeMs) { it.timestamp }
        return if (i >= 0) i else -i - 2
    }

    /** First chart candle within the M15 candle at [timeMs] that reached [price]. */
    private fun indexOfPrice(timeMs: Long, price: Double): Int {
        val from = indexAt(timeMs)
        var i = maxOf(from, 0)
        while (i < candles.size && candles[i].timestamp < timeMs + SweepHunterEngine.BAR_MS) {
            if (price in candles[i].low..candles[i].high) return i
            i++
        }
        return from
    }

    private fun x(index: Int): Float = if (index < 0) -1f else viewport.xForIndex(index.toFloat(), cw)

    private fun y(price: Double): Float = viewport.yForPrice(price, ch)

    private fun DrawScope.drawTrade(t: SweepTrade, textSize: Float) {
        if (t.exit == SweepExit.NO_DATA) return
        val exitTime = t.exitTimeUtcMs?.takeIf { it < horizon }
        val exitPrice = t.exitPrice
        val entryX = x(indexAt(t.timeUtcMs - 1))
        val exitX = if (exitTime != null && exitPrice != null) x(indexOfPrice(exitTime, exitPrice)) else null
        val right = exitX?.let { maxOf(it, entryX + 2f * scale) } ?: cw
        val levelX = x(indexAt(t.levelTimeUtcMs))
        if (!entryX.isFinite() || !right.isFinite() || (exitX ?: cw) < 0f || levelX > cw) return
        drawSweep(t, levelX)
        if (entryX > cw) return

        val x0 = entryX.coerceIn(0f, cw)
        val x1 = right.coerceIn(x0, cw)
        val live = exitX == null
        zone(x0, x1, y(t.entry), y(t.target), SlBuyColor, live)
        zone(x0, x1, y(t.entry), y(t.stop), SlSellColor, live)
        line(x0, x1, y(t.target), SlBuyColor, if (live) 1.4f else 1f)
        line(x0, x1, y(t.stop), SlSellColor, if (live) 1.4f else 1f)
        line(x0, x1, y(t.entry), SlTimeColor, 1f, dash)
        if (exitX != null && exitPrice != null) drawResult(t, entryX, exitX, exitPrice) else addTags(t)
        drawArrow(t, entryX, textSize)
    }

    /** The level from the candle that made it to the sweep, and a glow over the prices beyond it. */
    private fun DrawScope.drawSweep(t: SweepTrade, levelX: Float) {
        val startX = x(indexAt(t.sweepTimeUtcMs))
        val endX = x(indexAt(t.sweepTimeUtcMs + t.sweepCandles * SweepHunterEngine.BAR_MS - 1))
        if (endX < 0f || !startX.isFinite()) return
        val yLevel = y(t.level)
        val yExtreme = y(t.extreme)
        val pad = 3f * scale
        val left = (startX - pad).coerceIn(0f, cw)
        val right = (endX + pad).coerceIn(left, cw)
        line(levelX.coerceIn(0f, cw), right, yLevel, SweepGold, 1.1f, dash)
        val top = minOf(yLevel, yExtreme).coerceIn(0f, ch)
        val bottom = maxOf(yLevel, yExtreme).coerceIn(0f, ch)
        if (right - left >= 1f && bottom - top >= 1f) {
            val fade = listOf(SweepGold.copy(alpha = 0.06f), SweepGold.copy(alpha = 0.38f))
            drawRoundRect(
                brush = Brush.verticalGradient(if (yExtreme >= yLevel) fade else fade.reversed(), startY = top, endY = bottom),
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                cornerRadius = CornerRadius(2f * scale, 2f * scale),
            )
        }
        if (levelX in 0f..cw && yLevel in 0f..ch) drawCircle(SweepGold, 2f * scale, Offset(levelX, yLevel))
        if (yLevel !in 0f..ch) return
        labels += OverlayLabel(
            text = "${t.levelName} ✕",
            x = (maxOf(levelX, 0f) + right) / 2f,
            baseline = if (t.side == SignalSide.BUY) yLevel - 3f * scale else yLevel + 10f * scale,
            color = SweepGold,
            priority = PRIORITY_SWEEP,
            centered = true,
        )
    }

    /** A box that is strongest at its far edge, so entry, stop and target read at a glance. */
    private fun DrawScope.zone(x0: Float, x1: Float, yEntry: Float, yFar: Float, color: Color, live: Boolean) {
        val top = minOf(yEntry, yFar).coerceIn(0f, ch)
        val bottom = maxOf(yEntry, yFar).coerceIn(0f, ch)
        if (bottom - top < 1f || x1 - x0 < 1f) return
        val fade = listOf(color.copy(alpha = 0.03f), color.copy(alpha = if (live) 0.26f else 0.16f))
        drawRoundRect(
            brush = Brush.verticalGradient(if (yFar >= yEntry) fade else fade.reversed(), startY = top, endY = bottom),
            topLeft = Offset(x0, top),
            size = Size(x1 - x0, bottom - top),
            cornerRadius = CornerRadius(2f * scale, 2f * scale),
        )
    }

    private fun DrawScope.line(x0: Float, x1: Float, y: Float, color: Color, width: Float, effect: PathEffect? = null) {
        if (!y.isFinite() || y !in 0f..ch || x1 <= x0) return
        drawLine(color.copy(alpha = 0.75f), Offset(x0, y), Offset(x1, y), width * scale, pathEffect = effect)
    }

    /** A line from entry to exit with a filled dot and the result. */
    private fun DrawScope.drawResult(t: SweepTrade, entryX: Float, exitX: Float, exitPrice: Double) {
        val r = t.r ?: return
        val end = Offset(exitX, y(exitPrice))
        if (!end.y.isFinite()) return
        val color = if (r > 0.0) SlBuyColor else SlSellColor
        drawLine(color.copy(alpha = 0.8f), Offset(entryX, y(t.entry)), end, 1.2f * scale, StrokeCap.Round, dots)
        if (end.x !in 0f..cw || end.y !in 0f..ch) return
        drawCircle(color.copy(alpha = 0.25f), 6f * scale, end)
        drawCircle(color, 2.8f * scale, end)
        val mark = if (r > 0.0) "✓" else "✗"
        val reason = if (t.exit == SweepExit.TIME) "TIME " else ""
        labels += OverlayLabel("$mark $reason${HighWinFormat.r(r)}", end.x + 7f * scale, end.y + 3f * scale, color, PRIORITY_OUTCOME, tag = true)
    }

    private fun DrawScope.drawArrow(t: SweepTrade, x: Float, textSize: Float) {
        val buy = t.side == SignalSide.BUY
        val y = y(t.entry)
        if (x !in 0f..cw || !y.isFinite() || y !in 0f..ch) return
        val color = if (buy) SlBuyColor else SlSellColor
        val a = 6f * scale
        val down = if (buy) 1f else -1f
        drawCircle(color.copy(alpha = 0.18f), 10f * scale, Offset(x, y))
        val path = Path().apply {
            moveTo(x, y - down * a)
            lineTo(x - a, y + down * a * 0.8f)
            lineTo(x, y + down * a * 0.35f)
            lineTo(x + a, y + down * a * 0.8f)
            close()
        }
        drawPath(path, color)
        labels += OverlayLabel(
            text = "${t.side.label} ${t.mode.label}",
            x = x,
            baseline = if (buy) y + a + textSize + 5f * scale else y - a - 7f * scale,
            color = color,
            priority = PRIORITY_SIGNAL,
            centered = true,
            tag = true,
        )
    }

    private fun DrawScope.drawWatch(w: SweepWatch) {
        val levelX = x(indexAt(w.levelTimeUtcMs)).coerceIn(0f, cw)
        val strong = w.stage != SweepStage.WAITING
        line(levelX, cw, y(w.level), SweepGold, if (strong) 1.6f else 1f, dots)
        val stage = when (w.stage) {
            SweepStage.WAITING -> ""
            SweepStage.SWEEPING -> " · SWEEP"
            SweepStage.CONFIRMING -> " · swept"
        }
        tag("${w.name} ${HighWinFormat.price(w.level)}$stage", w.level, SweepGold, if (strong) PRIORITY_EDGE else PRIORITY_WATCH)
        val confirm = w.confirmPrice ?: return
        val color = if (w.side == SignalSide.BUY) SlBuyColor else SlSellColor
        line(maxOf(levelX, cw * CONFIRM_LINE_START), cw, y(confirm), color, 1.2f, dash)
        val beyond = if (w.side == SignalSide.BUY) "above" else "below"
        tag("${w.side.label} if M15 closes $beyond ${HighWinFormat.price(confirm)}", confirm, color, PRIORITY_EDGE)
    }

    private fun addTags(t: SweepTrade) {
        val live = t.liveR(livePrice)
        val name = "${t.side.label} ${t.mode.label} ${HighWinFormat.price(t.entry)} ${HighWinFormat.r(live)}"
        tag(name, t.entry, if (live >= 0.0) SlBuyColor else SlSellColor, PRIORITY_OPEN_TRADE)
        tag("SL ${HighWinFormat.price(t.stop)}", t.stop, SlSellColor, PRIORITY_OPEN_TRADE)
        tag("TP ${HighWinFormat.price(t.target)}", t.target, SlBuyColor, PRIORITY_OPEN_TRADE)
    }

    private fun tag(text: String, price: Double, color: Color, priority: Int) {
        // At the chart edge an open trade comes first, then the levels.
        val rank = if (priority == PRIORITY_OPEN_TRADE) 0 else 1
        when {
            price > viewport.priceHigh -> above += EdgeItem("▲ $text", color, price - viewport.priceHigh, rank)
            price < viewport.priceLow -> below += EdgeItem("▼ $text", color, viewport.priceLow - price, rank)
            else -> labels += OverlayLabel(text, cw - 3f * scale, y(price) - 3f * scale, color, priority, alignRight = true, tag = true)
        }
    }

    private companion object {
        const val PRIORITY_WATCH = 1
        const val PRIORITY_SWEEP = 5
        const val CONFIRM_LINE_START = 0.6f
    }
}
