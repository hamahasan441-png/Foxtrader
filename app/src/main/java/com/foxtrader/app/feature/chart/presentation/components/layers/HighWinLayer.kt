package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.highwin.HighWinExit
import com.foxtrader.app.domain.usecase.highwin.HighWinTrade
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat

private const val MINUTE_MS = 60_000L

/**
 * High Win trades on the main price chart, on every timeframe: arrow at the
 * entry, boxes and lines for stop, half target and target until the exit, and
 * the result in R. Open trades also get price tags at the right edge.
 *
 * Trades are found on fixed timeframes, so on a finer chart the marker is put
 * on the first candle that really reached the price.
 */
internal fun DrawScope.drawHighWinOverlay(
    trades: List<HighWinTrade>,
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
) {
    val range = viewport.priceHigh - viewport.priceLow
    if (trades.isEmpty() || candles.isEmpty() || !cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return
    if (!range.isFinite() || range <= 0.0) return
    labelPaint.textSize = SL_LABEL_DP * density
    labelPaint.textAlign = Paint.Align.LEFT
    HighWinDrawing(candles, viewport, cw, ch, density).run { draw(trades, labelPaint) }
}

private class HighWinDrawing(
    private val candles: List<Candle>,
    private val viewport: ChartViewport,
    private val cw: Float,
    private val ch: Float,
    private val scale: Float,
) {
    private val barMs = barSpanMs(candles)

    /** End of the last chart candle. In replay nothing after it may be shown. */
    private val horizon = candles.last().timestamp + barMs
    private val livePrice = candles.last().close
    private val labels = ArrayList<OverlayLabel>()
    private val above = ArrayList<EdgeItem>()
    private val below = ArrayList<EdgeItem>()

    fun DrawScope.draw(trades: List<HighWinTrade>, paint: Paint) {
        // Half and Wide often share an entry: one arrow then names both.
        val together = trades.groupBy { it.timeUtcMs to it.entry }
        for (group in together.values) {
            val entry = indexOfPrice(group[0].timeUtcMs, group[0].entry, group[0].entrySpanMinutes) ?: continue
            for (t in group) drawTrade(t, entry, namesNeeded = group.size > 1)
            drawArrow(group, entry, paint.textSize)
        }
        drawEdgeTags(above, top = true, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawEdgeTags(below, top = false, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawLabels(labels, cw, ch, scale, paint)
    }

    private fun indexAtOrBefore(timeMs: Long): Int {
        val i = candles.binarySearchBy(timeMs) { it.timestamp }
        return if (i >= 0) i else -i - 2
    }

    /** Chart candle on which [price] was reached within [minutes] after [timeMs], or null while that is not known yet. */
    private fun indexOfPrice(timeMs: Long, price: Double, minutes: Int): Int? {
        if (timeMs >= horizon) return null
        val end = timeMs + minutes * MINUTE_MS
        val from = indexAtOrBefore(timeMs)
        if (from < 0) return if (candles.first().timestamp < end) 0 else -1
        if (barMs >= minutes * MINUTE_MS) return from
        var i = from
        while (i < candles.size && candles[i].timestamp < end) {
            if (price in candles[i].low..candles[i].high) return i
            i++
        }
        return if (end <= horizon) from else null
    }

    private fun x(index: Int): Float = viewport.xForIndex(index.toFloat(), cw)

    private fun y(price: Double): Float = viewport.yForPrice(price, ch)

    private fun DrawScope.drawTrade(t: HighWinTrade, entry: Int, namesNeeded: Boolean) {
        val exitTime = t.exitTimeUtcMs
        val exitPrice = t.exitPrice
        val exit = if (exitTime != null && exitPrice != null) indexOfPrice(exitTime, exitPrice, t.exitSpanMinutes) else null
        if (exit != null && exit < 0) return
        val open = exit == null && (exitTime != null || t.isRunning(horizon))
        val left = if (entry < 0) 0f else x(entry)
        val right = when {
            exit != null -> maxOf(x(exit), left + 2f * scale)
            open -> cw
            else -> left + 2f * scale
        }
        if (!left.isFinite() || !right.isFinite() || right < 0f || left > cw) return
        val x0 = left.coerceIn(0f, cw)
        val x1 = right.coerceIn(x0, cw)
        val yEntry = y(t.entry)
        t.target?.let { box(x0, x1, yEntry, y(it), SlBuyColor) }
        box(x0, x1, yEntry, y(t.stop), SlSellColor)
        val dash = PathEffect.dashPathEffect(floatArrayOf(4f * scale, 3f * scale))
        line(x0, x1, y(t.stop), SlSellColor)
        t.target?.let { line(x0, x1, y(it), SlBuyColor) }
        t.halfTarget?.let { line(x0, x1, y(it), SlBuyColor, dash) }
        line(x0, x1, yEntry, if (t.side == SignalSide.BUY) SlBuyColor else SlSellColor)
        if (exit != null && exitPrice != null) drawOutcome(t, x(exit), y(exitPrice), namesNeeded)
        if (open) addTags(t)
    }

    private fun DrawScope.box(x0: Float, x1: Float, a: Float, b: Float, color: Color) {
        val top = minOf(a, b).coerceIn(0f, ch)
        val bottom = maxOf(a, b).coerceIn(0f, ch)
        if (bottom - top < 1f || x1 - x0 < 1f) return
        drawRect(color.copy(alpha = 0.08f), Offset(x0, top), Size(x1 - x0, bottom - top))
    }

    private fun DrawScope.line(x0: Float, x1: Float, y: Float, color: Color, dash: PathEffect? = null) {
        if (y.isFinite() && y in 0f..ch) drawLine(color.copy(alpha = 0.6f), Offset(x0, y), Offset(x1, y), 1f * scale, pathEffect = dash)
    }

    private fun DrawScope.drawOutcome(t: HighWinTrade, x: Float, y: Float, nameNeeded: Boolean) {
        val reason = t.exit ?: return
        if (x !in 0f..cw || !y.isFinite() || y !in 0f..ch) return
        val r = t.r ?: return
        val color = if (reason == HighWinExit.TIME) SlTimeColor else if (r > 0.0) SlBuyColor else SlSellColor
        drawCircle(color, 3.4f * scale, Offset(x, y), style = Stroke(1.6f * scale))
        val name = if (nameNeeded) "${t.mode.label} " else ""
        labels += OverlayLabel("$name${reason.label} ${HighWinFormat.r(r)}", x + 5f * scale, y + 3f * scale, color, PRIORITY_OUTCOME)
    }

    private fun DrawScope.drawArrow(group: List<HighWinTrade>, entry: Int, textSize: Float) {
        if (entry < 0) return
        val buy = group[0].side == SignalSide.BUY
        val x = x(entry)
        val y = y(group[0].entry)
        if (!x.isFinite() || x !in -1f..cw || !y.isFinite() || y !in 0f..ch) return
        val color = if (buy) SlBuyColor else SlSellColor
        val a = 6.5f * scale
        val down = if (buy) 1f else -1f
        val path = Path().apply {
            moveTo(x, y - down * a)
            lineTo(x - a, y + down * a * 0.75f)
            lineTo(x + a, y + down * a * 0.75f)
            close()
        }
        drawPath(path, color)
        labels += OverlayLabel(
            text = "${group[0].side.label} ${group.joinToString(" + ") { it.mode.label }}",
            x = x,
            baseline = if (buy) y + a + textSize + 1f * scale else y - a - 3f * scale,
            color = color,
            priority = PRIORITY_SIGNAL,
            centered = true,
        )
    }

    /** Right-edge tags of an open trade: live R at the entry, the stop in force and the targets. */
    private fun addTags(t: HighWinTrade) {
        // Half may have been closed after the last visible candle.
        val halfDone = t.halfTimeUtcMs?.let { it < horizon } ?: false
        val shown = if (halfDone) t else t.copy(halfTimeUtcMs = null)
        val name = t.mode.label
        tag("${t.side.label} $name ${price(t.entry)} ${HighWinFormat.r(shown.liveR(livePrice))}", t.entry, SlTimeColor)
        if (halfDone) return tag("$name SL = entry", t.entry, SlSellColor)
        tag("$name SL ${price(t.stop)}", t.stop, SlSellColor)
        t.halfTarget?.let { tag("$name ½ ${price(it)}", it, SlBuyColor) }
        t.target?.let { tag("$name TP ${price(it)}", it, SlBuyColor) }
    }

    private fun price(value: Double) = HighWinFormat.price(value)

    private fun tag(text: String, price: Double, color: Color) {
        when {
            price > viewport.priceHigh -> above += EdgeItem("▲ $text", color, price - viewport.priceHigh, 0)
            price < viewport.priceLow -> below += EdgeItem("▼ $text", color, viewport.priceLow - price, 0)
            else -> labels += OverlayLabel(
                text,
                cw - 3f * scale,
                y(price) - 3f * scale,
                color,
                PRIORITY_OPEN_TRADE,
                alignRight = true,
                tag = true,
            )
        }
    }
}
