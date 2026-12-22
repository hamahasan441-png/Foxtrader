package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.ui.geometry.CornerRadius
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
import com.foxtrader.app.domain.usecase.stronglevel.PoiType
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelController
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLitMarks
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelStrategy
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import com.foxtrader.app.feature.chart.presentation.chartOverlayLabelBaseline
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.feature.stronglevel.presentation.StrongLevelFormat

private val SlD1Color = Color(0xFFD4A84E)
private val SlH4Color = Color(0xFF7FA6D9)
internal val SlBuyColor = Color(0xFF3FBF8F)
internal val SlSellColor = Color(0xFFE0655A)
internal val SlSkippedColor = Color(0xFF8A8F98)
internal val SlTimeColor = Color(0xFFB0B6C0)
private val SlIdmColor = Color(0xFFC792EA)
private val SlTagBackground = Color(0xD9101317)
internal const val SL_LABEL_DP = 8.5f
private const val MAX_EDGE_TAGS = 3

/** Label priorities: lower draws first and wins a collision. */
internal const val PRIORITY_OPEN_TRADE = -2
internal const val PRIORITY_EDGE = -1
private const val PRIORITY_ARMED = 1
internal const val PRIORITY_SIGNAL = 2
internal const val PRIORITY_OUTCOME = 3
private const val PRIORITY_LEVEL = 4
private const val PRIORITY_ZONE = 5
private const val PRIORITY_SKIPPED = 6

internal class OverlayLabel(
    val text: String,
    val x: Float,
    val baseline: Float,
    val color: Color,
    val priority: Int,
    /** Right-align at [x] instead of starting there. */
    val alignRight: Boolean = false,
    val centered: Boolean = false,
    val tag: Boolean = false,
)

/** Something worth knowing about that sits above or below the visible price range. */
internal class EdgeItem(val text: String, val color: Color, val distance: Double, val rank: Int)

/**
 * The whole Strong Level Breakout + POI analysis on the main price chart.
 *
 * - D1 / H4 level lines: thin solid when active, thick dashed when armed, with
 *   a price tag at the right edge.
 * - Fresh POI zones: translucent boxes from their activation bar.
 * - OK signals, old and new: BUY/SELL arrow at entry (hollow when found on
 *   chart candles), risk and reward boxes, entry/SL/TP lines to the exit (or the
 *   right edge while open) and the outcome with its gross R. The open trade
 *   gets right-edge tags with its prices and live R.
 * - Skipped signals: grey dot with the reason (POI, BLACKOUT, OPEN TRADE).
 * - Levels, zones and open-trade prices outside the visible range: edge tags
 *   at the top or bottom, nearest first, so nothing is hidden off screen.
 *
 * The overlay draws for any supported symbol while the study is on; the
 * per-symbol switch only controls alerts. Nothing is drawn before a level,
 * zone or signal was confirmed: every shape starts at its activation / signal
 * bar. No look-ahead.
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
    if (candles.isEmpty() || !state.supportedSymbol || !settings.enabled) return
    if (!cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return
    // Levels and zones come from the M1 study, or from the chart-candle scan until
    // that is ready. The recorded signal history is always drawn.
    val studyReady = state.analysisReady
    val hi = viewport.priceHigh
    val lo = viewport.priceLow
    val range = hi - lo
    if (!hi.isFinite() || !lo.isFinite() || range <= 0.0) return

    val scale = density
    labelPaint.textSize = SL_LABEL_DP * scale
    labelPaint.textAlign = Paint.Align.LEFT
    val symbol = state.symbol
    fun px(v: Double) = StrongLevelFormat.price(symbol, v)
    // Only what was known by the end of the last chart bar. In replay, or while the
    // chart is behind the indicator, later levels, signals and exits stay hidden.
    val horizon = candles.last().timestamp + barSpanMs(candles)
    val livePrice = candles.last().close
    val labels = ArrayList<OverlayLabel>()
    val above = ArrayList<EdgeItem>()
    val below = ArrayList<EdgeItem>()
    fun inView(price: Double) = price in lo..hi
    fun offScreen(text: String, price: Double, color: Color, rank: Int) {
        if (price > hi) above += EdgeItem("▲ $text", color, price - hi, rank)
        if (price < lo) below += EdgeItem("▼ $text", color, lo - price, rank)
    }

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

    val tagRight = cw - 3f * scale

    // ---- Fresh POI zones ----
    if (studyReady && settings.overlayPois) {
        for (z in state.pois) {
            if (!z.freshAtEnd || z.activeFromUtcMs >= horizon) continue
            val color = if (z.type == PoiType.DEMAND) SlBuyColor else SlSellColor
            if (z.low > hi || z.high < lo) {
                // The edge nearest the visible range is where price meets the zone first.
                val edge = if (z.low > hi) z.low else z.high
                offScreen("${z.timeframe.label} ${z.type.name} ${px(edge)}", edge, color, rank = 3)
                continue
            }
            val left = xAtOrClamp(z.activeFromUtcMs)
            if (left >= cw - 2f) continue
            val topC = viewport.yForPrice(z.high, ch).coerceIn(0f, ch)
            val bottomC = viewport.yForPrice(z.low, ch).coerceIn(0f, ch)
            if (!topC.isFinite() || !bottomC.isFinite() || bottomC - topC < 1f) continue
            val size = Size(cw - left, bottomC - topC)
            drawRect(color = color.copy(alpha = 0.12f), topLeft = Offset(left, topC), size = size)
            drawRect(color = color.copy(alpha = 0.55f), topLeft = Offset(left, topC), size = size, style = Stroke(width = 1f))
            labels += OverlayLabel(
                text = "${z.timeframe.label} ${z.type.name}",
                x = left + 3f * scale,
                baseline = topC + labelPaint.textSize + 2f * scale,
                color = color,
                priority = PRIORITY_ZONE,
            )
        }
    }

    // ---- Level lines labelled D1 / H4; armed levels get a distinct dashed style ----
    if (studyReady && settings.overlayLevels) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f * scale, 5f * scale))
        for (l in state.levels) {
            if (l.state != LevelState.ACTIVE && !l.isArmed) continue
            if (l.activeFromUtcMs >= horizon) continue
            val color = if (l.source == LevelSource.D1) SlD1Color else SlH4Color
            val text = StrongLevelFormat.level(symbol, l)
            if (!inView(l.price)) {
                offScreen(text, l.price, if (l.isArmed) Color.White else color, rank = if (l.isArmed) 1 else 2)
                continue
            }
            val y = viewport.yForPrice(l.price, ch)
            if (!y.isFinite()) continue
            val left = xAtOrClamp(l.activeFromUtcMs)
            if (cw - left < 2f) continue
            if (l.isArmed) {
                drawLine(color, Offset(left, y), Offset(cw, y), strokeWidth = 2.2f * scale, pathEffect = dash)
            } else {
                drawLine(color.copy(alpha = 0.65f), Offset(left, y), Offset(cw, y), strokeWidth = 1.0f * scale)
            }
            labels += OverlayLabel(
                text = text,
                x = tagRight,
                baseline = y - 3f * scale,
                color = if (l.isArmed) Color.White else color,
                priority = if (l.isArmed) PRIORITY_ARMED else PRIORITY_LEVEL,
                alignRight = true,
                tag = l.isArmed,
            )
        }
    }

    // ---- Signals: arrows, entry/SL/TP lines, outcome, skipped grey dots ----
    val v2 = settings.visibleV2(state)
    val v1 = if (settings.overlaySignals) state.signals else emptyList()
    if (settings.overlayV2) drawSweeps(state, horizon, viewport, cw, ch, scale, ::indexAtOrBefore, labels)
    if (v1.isNotEmpty() || v2.isNotEmpty()) {
        // A V1 trade that V2 also takes is the same trade: draw it once, labelled V2.
        val shared = v2.filter { it.strategy == StrongLevelStrategy.V2_TREND }.mapTo(HashSet()) { it.timeUtcMs to it.side }
        val drawn = v1.filter { (it.timeUtcMs to it.side) !in shared } + v2
        // Several strategies often enter on the same touch: one arrow and one label then name them all.
        val sameEntry = drawn.filter { it.status == SignalStatus.OK }.groupBy { Triple(it.timeUtcMs, it.side, it.entry) }
        val v1Open = state.openSignal?.takeIf { it.exitReason == null }?.dedupeKey
        for (open in drawn) {
            val isOpen = if (open.strategy == StrongLevelStrategy.V1) open.dedupeKey == v1Open else open.isOpen
            if (!isOpen || open.timeUtcMs >= horizon) continue
            addOpenTradeTags(open, livePrice, ::px, ::offScreen, ::inView, viewport, ch, tagRight, scale, labels)
        }
        for (s in drawn) {
            if (s.timeUtcMs >= horizon) continue
            val idx = indexAtOrBefore(s.timeUtcMs)
            if (idx < 0) continue
            val x = viewport.xForIndex(idx.toFloat(), cw)
            val yEntry = viewport.yForPrice(s.entry, ch)
            if (!x.isFinite() || x > cw || !yEntry.isFinite()) continue
            val entryInView = x >= -1f && yEntry in 0f..ch
            if (s.status != SignalStatus.OK) {
                if (!entryInView) continue
                drawCircle(color = SlSkippedColor.copy(alpha = 0.9f), radius = 2.6f * scale, center = Offset(x, yEntry))
                labels += OverlayLabel(
                    text = StrongLevelFormat.skipTag(s.status),
                    x = x + 4f * scale,
                    baseline = yEntry + labelPaint.textSize * 0.35f,
                    color = SlSkippedColor,
                    priority = PRIORITY_SKIPPED,
                )
                continue
            }
            val color = if (s.side == SignalSide.BUY) SlBuyColor else SlSellColor
            val ySl = viewport.yForPrice(s.sl, ch)
            val yTp = viewport.yForPrice(s.tp, ch)
            if (!ySl.isFinite() || !yTp.isFinite()) continue
            // A trade stays drawn while any part of it is on screen, even when its
            // entry bar or entry price has scrolled out of view. It runs to the exit
            // when closed and to the right edge while open.
            val exitTime = s.exitTimeUtcMs?.takeIf { it < horizon }
            val xExit = exitTime?.let { viewport.xForIndex(indexAtOrBefore(it).toFloat(), cw) } ?: cw
            if (!xExit.isFinite() || xExit < 0f) continue
            val xStart = x.coerceAtLeast(0f)
            val xEnd = maxOf(xExit, x + 2f * scale).coerceIn(xStart, cw)

            fun tradeBox(yFar: Float, boxColor: Color) {
                val top = minOf(yEntry, yFar).coerceIn(0f, ch)
                val bottom = maxOf(yEntry, yFar).coerceIn(0f, ch)
                if (bottom - top < 1f || xEnd - xStart < 1f) return
                drawRect(boxColor.copy(alpha = 0.10f), Offset(xStart, top), Size(xEnd - xStart, bottom - top))
            }
            tradeBox(yTp, SlBuyColor)
            tradeBox(ySl, SlSellColor)
            if (yTp in 0f..ch) {
                drawLine(SlBuyColor.copy(alpha = 0.5f), Offset(xStart, yTp), Offset(xEnd, yTp), strokeWidth = 1f * scale)
            }
            if (ySl in 0f..ch) {
                drawLine(SlSellColor.copy(alpha = 0.5f), Offset(xStart, ySl), Offset(xEnd, ySl), strokeWidth = 1f * scale)
            }
            if (yEntry in 0f..ch) {
                drawLine(color.copy(alpha = 0.8f), Offset(xStart, yEntry), Offset(xEnd, yEntry), strokeWidth = 1.2f * scale)
                // The broken level, from its pivot to the touch that opened the trade.
                val xPivot = xAtOrClamp(s.pivotTimeUtcMs)
                if (s.lit == null && xStart - xPivot > 2f) {
                    val levelColor = if (s.source == LevelSource.D1) SlD1Color else SlH4Color
                    drawLine(levelColor.copy(alpha = 0.45f), Offset(xPivot, yEntry), Offset(xStart, yEntry), strokeWidth = 1f * scale)
                }
            }
            s.lit?.let { drawLitSteps(s, it, viewport, cw, ch, scale, ::indexAtOrBefore, labels) }
            val together = sameEntry.getValue(Triple(s.timeUtcMs, s.side, s.entry)).sortedBy { it.strategy }
            val outcomeName = if (together.size > 1) "${s.strategy.label} " else ""
            if (exitTime != null) drawOutcome(s, viewport, cw, ch, scale, ::indexAtOrBefore, outcomeName)?.let { labels += it }
            if (!entryInView || together.first() !== s) continue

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
            // Hollow arrow: found on chart candles, not confirmed on M1.
            if (s.barMinutes > 1) drawPath(path, color, style = Stroke(width = 1.5f * scale)) else drawPath(path, color)
            labels += OverlayLabel(
                text = s.side.label +
                    (if (together.size > 1) together.joinToString(" + ", " ") { it.strategy.label } else strategySuffix(s)) +
                    if (s.late) " LATE" else "",
                x = x,
                baseline = if (s.side == SignalSide.BUY) {
                    yEntry + a + labelPaint.textSize + 1f * scale
                } else {
                    yEntry - a - 3f * scale
                },
                color = color,
                priority = PRIORITY_SIGNAL,
                centered = true,
            )
        }
    }

    drawEdgeTags(above, top = true, cw = cw, ch = ch, scale = scale, paint = labelPaint, labels = labels)
    drawEdgeTags(below, top = false, cw = cw, ch = ch, scale = scale, paint = labelPaint, labels = labels)
    drawLabels(labels, cw, ch, scale, labelPaint)
}

private fun strategySuffix(s: StrongLevelSignal): String =
    if (s.strategy == StrongLevelStrategy.V1) "" else " ${s.strategy.label}"

/** BOS on the broken level and the swept IDM low or high that led to a LiT entry. */
private fun DrawScope.drawLitSteps(
    s: StrongLevelSignal,
    lit: StrongLevelLitMarks,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    scale: Float,
    indexAtOrBefore: (Long) -> Int,
    labels: MutableList<OverlayLabel>,
) {
    val buy = s.side == SignalSide.BUY

    fun step(fromMs: Long, toMs: Long, price: Double, text: String, color: Color, labelAtEnd: Boolean) {
        val from = indexAtOrBefore(fromMs)
        val to = indexAtOrBefore(toMs)
        if (to < 0) return
        val x0 = (if (from < 0) 0f else viewport.xForIndex(from.toFloat(), cw)).coerceAtLeast(0f)
        val x1 = viewport.xForIndex(to.toFloat(), cw).coerceAtMost(cw)
        val y = viewport.yForPrice(price, ch)
        if (!x0.isFinite() || !x1.isFinite() || !y.isFinite() || y !in 0f..ch || x1 < 0f || x0 > cw || x1 < x0) return
        val dash = PathEffect.dashPathEffect(floatArrayOf(4f * scale, 3f * scale))
        drawLine(color.copy(alpha = 0.7f), Offset(x0, y), Offset(x1, y), strokeWidth = 1f * scale, pathEffect = dash)
        labels += OverlayLabel(
            text = text,
            x = if (labelAtEnd) x1 else x0,
            // On the break's side of the line; the entry arrow's label is on the other.
            baseline = if (buy) y - 3f * scale else y + 10f * scale,
            color = color,
            priority = PRIORITY_SIGNAL,
            alignRight = labelAtEnd,
        )
    }
    step(s.pivotTimeUtcMs, lit.breakTimeUtcMs, s.level, "BOS", if (s.source == LevelSource.D1) SlD1Color else SlH4Color, labelAtEnd = true)
    step(lit.idmTimeUtcMs, lit.sweepTimeUtcMs, lit.idmPrice, "IDM", SlIdmColor, labelAtEnd = false)
}

/** Levels that were poked through and closed back. Marks only, never an entry. */
private fun DrawScope.drawSweeps(
    state: StrongLevelViewState,
    horizon: Long,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    scale: Float,
    indexAtOrBefore: (Long) -> Int,
    labels: MutableList<OverlayLabel>,
) {
    for (sweep in state.sweeps) {
        if (sweep.confirmedUtcMs > horizon) continue
        val idx = indexAtOrBefore(sweep.timeUtcMs)
        if (idx < 0) continue
        val x = viewport.xForIndex(idx.toFloat(), cw)
        val y = viewport.yForPrice(sweep.extreme, ch)
        if (!x.isFinite() || !y.isFinite() || x !in 0f..cw || y !in 0f..ch) continue
        val r = 3f * scale
        drawLine(SlIdmColor, Offset(x - r, y - r), Offset(x + r, y + r), strokeWidth = 1.2f * scale)
        drawLine(SlIdmColor, Offset(x - r, y + r), Offset(x + r, y - r), strokeWidth = 1.2f * scale)
        labels += OverlayLabel(
            text = "SWEEP",
            x = x,
            baseline = if (sweep.side == SignalSide.BUY) y - 5f * scale else y + 13f * scale,
            color = SlIdmColor,
            priority = PRIORITY_SKIPPED,
            centered = true,
        )
    }
}

/** Length of one chart bar: the smallest gap between the newest candles (weekend gaps are longer). */
internal fun barSpanMs(candles: List<Candle>): Long {
    var span = Long.MAX_VALUE
    for (i in (candles.size - 1) downTo maxOf(1, candles.size - 6)) {
        val d = candles[i].timestamp - candles[i - 1].timestamp
        if (d in 1 until span) span = d
    }
    return if (span == Long.MAX_VALUE) 60_000L else span
}

/** Right-edge tags for the open trade: side + entry + live R, SL and TP. */
@Suppress("LongParameterList")
private fun addOpenTradeTags(
    s: StrongLevelSignal,
    livePrice: Double,
    px: (Double) -> String,
    offScreen: (String, Double, Color, Int) -> Unit,
    inView: (Double) -> Boolean,
    viewport: ChartViewport,
    ch: Float,
    tagRight: Float,
    scale: Float,
    labels: MutableList<OverlayLabel>,
) {
    val color = if (s.side == SignalSide.BUY) SlBuyColor else SlSellColor
    val liveR = StrongLevelController.liveResultR(s, livePrice.takeIf { it.isFinite() })
    val entryText = "${s.side.label}${strategySuffix(s)} ${px(s.entry)}" + (liveR?.let { " " + StrongLevelFormat.r(it) } ?: "")
    val rows = listOf(
        Triple(entryText, s.entry, color),
        Triple("SL ${px(s.sl)}", s.sl, SlSellColor),
        Triple("TP ${px(s.tp)}", s.tp, SlBuyColor),
    )
    for ((text, price, c) in rows) {
        if (!inView(price)) {
            offScreen(text, price, c, 0)
            continue
        }
        val y = viewport.yForPrice(price, ch)
        if (!y.isFinite()) continue
        labels += OverlayLabel(text, tagRight, y - 3f * scale, c, PRIORITY_OPEN_TRADE, alignRight = true, tag = true)
    }
}

/** Draws the exit circle of a closed trade and returns its "TP +3.00R" label. */
private fun DrawScope.drawOutcome(
    signal: StrongLevelSignal,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    scale: Float,
    indexAtOrBefore: (Long) -> Int,
    namePrefix: String,
): OverlayLabel? {
    val exitTime = signal.exitTimeUtcMs ?: return null
    val exitPrice = signal.exitPrice ?: return null
    val reason = signal.exitReason ?: return null
    val idx = indexAtOrBefore(exitTime)
    if (idx < 0) return null
    val x = viewport.xForIndex(idx.toFloat(), cw)
    if (!x.isFinite() || x < 0f || x > cw) return null
    val y = viewport.yForPrice(exitPrice, ch)
    if (!y.isFinite() || y < 0f || y > ch) return null
    val color = outcomeColor(reason)
    drawCircle(color = color, radius = 3.4f * scale, center = Offset(x, y), style = Stroke(width = 1.6f * scale))
    val r = signal.rGross?.let { " " + StrongLevelFormat.r(it) } ?: ""
    return OverlayLabel(
        text = "$namePrefix${reason.name}$r",
        x = x + 5f * scale,
        baseline = y + 3f * scale,
        color = color,
        priority = PRIORITY_OUTCOME,
    )
}

private fun outcomeColor(reason: ExitReason): Color = when (reason) {
    ExitReason.TP -> SlBuyColor
    ExitReason.SL -> SlSellColor
    ExitReason.TIME -> SlTimeColor
}

internal fun DrawScope.drawEdgeTags(
    items: List<EdgeItem>,
    top: Boolean,
    cw: Float,
    ch: Float,
    scale: Float,
    paint: Paint,
    labels: MutableList<OverlayLabel>,
) {
    if (items.isEmpty()) return
    // Keep the most important (open trade, armed, then nearest); stack them in price
    // order, so the farthest sits at the chart edge and the nearest next to the range.
    val chosen = items.sortedWith(compareBy<EdgeItem> { it.rank }.thenBy { it.distance }).take(MAX_EDGE_TAGS)
        .sortedByDescending { it.distance }
    val step = paint.textSize + 6f * scale
    chosen.forEachIndexed { i, item ->
        val baseline = if (top) {
            paint.textSize + 4f * scale + i * step
        } else {
            ch - 4f * scale - i * step
        }
        labels += OverlayLabel(
            text = item.text,
            x = cw - 3f * scale,
            baseline = baseline,
            color = item.color,
            priority = PRIORITY_EDGE,
            alignRight = true,
            tag = true,
        )
    }
    if (items.size > chosen.size) {
        val extra = items.size - chosen.size
        val baseline = if (top) paint.textSize + 4f * scale + chosen.size * step else ch - 4f * scale - chosen.size * step
        labels += OverlayLabel("+$extra more", cw - 3f * scale, baseline, SlSkippedColor, PRIORITY_EDGE, alignRight = true)
    }
}

/** Draws labels by priority; a label that would overlap one already drawn is skipped. */
internal fun DrawScope.drawLabels(labels: List<OverlayLabel>, cw: Float, ch: Float, scale: Float, paint: Paint) {
    val taken = ArrayList<RectF>()
    val fm = paint.fontMetrics
    val padX = 3f * scale
    val padY = 1.5f * scale
    for (l in labels.sortedBy { it.priority }) {
        if (l.text.isEmpty()) continue
        val width = paint.measureText(l.text)
        if (!width.isFinite()) continue
        // A chart squeezed by indicator panes or multi-chart panels can be
        // thinner than one text line. Skip a label that cannot fit instead of
        // building an inverted coerceIn range, which throws on the draw pass
        // and closes the app.
        val baseline = chartOverlayLabelBaseline(
            requested = l.baseline,
            textSize = paint.textSize,
            chartHeight = ch,
            bottomPadding = fm.descent + padY,
        ) ?: continue
        var left = when {
            l.alignRight -> l.x - width
            l.centered -> l.x - width / 2f
            else -> l.x
        }
        if (!left.isFinite()) continue
        left = left.coerceIn(padX, (cw - width - padX).coerceAtLeast(padX))
        val rect = RectF(left - padX, baseline + fm.ascent - padY, left + width + padX, baseline + fm.descent + padY)
        if (taken.any { RectF.intersects(it, rect) }) continue
        taken += rect
        if (l.tag) {
            drawRoundRect(
                color = SlTagBackground,
                topLeft = Offset(rect.left, rect.top),
                size = Size(rect.width(), rect.height()),
                cornerRadius = CornerRadius(3f * scale, 3f * scale),
            )
            drawRoundRect(
                color = l.color.copy(alpha = 0.6f),
                topLeft = Offset(rect.left, rect.top),
                size = Size(rect.width(), rect.height()),
                cornerRadius = CornerRadius(3f * scale, 3f * scale),
                style = Stroke(width = 1f),
            )
        }
        paint.color = l.color.copy(alpha = 0.95f).toArgb()
        drawContext.canvas.nativeCanvas.drawText(l.text, left, baseline, paint)
    }
}
