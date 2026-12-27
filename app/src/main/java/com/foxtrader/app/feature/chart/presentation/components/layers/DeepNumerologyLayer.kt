package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.deepnumerology.CycleWindow
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyAnalysis
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologySettings
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyDisplayMode
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyForecast
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyPhase
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologySignal
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyViewFilter
import com.foxtrader.app.domain.usecase.deepnumerology.ResonanceZone
import com.foxtrader.app.domain.usecase.deepnumerology.SignalDirection
import com.foxtrader.app.domain.usecase.deepnumerology.SignalOutcome
import com.foxtrader.app.domain.usecase.deepnumerology.ZoneRole
import com.foxtrader.app.feature.chart.presentation.chartOverlayLabelBaseline
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Colour of Deep Numerology geometry that is neither a buy nor a sell. */
internal val DnViolet = Color(0xFF9C8CFF)
internal val DnAmber = Color(0xFFE8B84A)
private val DnFlat = Color(0xFFB0B6C0)

/**
 * Deep Numerology V3 on the main price chart. Everything is placed by candle
 * timestamp, never by a stored bar index, so the overlay stays exact even when
 * the chart holds a different number of bars than the indicator feed.
 *
 * Rendering is viewport-culled and bounded: only signals whose entry or exit
 * is inside the visible time window are visited (binary search on the sorted
 * record list), and each mode draws at most a small fixed number of signals.
 * Labels that would overlap are dropped by the shared label layout.
 *
 * - SMART (default): validated BUY/SELL arrows, open trade levels, active S/R zones.
 *   Experimental historical signals are hidden.
 * - PRO (GEOMETRY): validated and open signals with outcome marks, projections, zones, cycle windows.
 * - RESEARCH (DEEP X-RAY): historical candidates in view, forecasts, score breakdowns and cycle windows.
 *
 * When [dataActionable] is false (stale, cached or failed feed), no signal or
 * trade level is drawn; a "paused" tag explains why.
 */
internal fun DrawScope.drawDeepNumerologyOverlay(
    analysis: DeepNumerologyAnalysis,
    settings: DeepNumerologySettings,
    candles: List<Candle>,
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    labelPaint: Paint,
    dataActionable: Boolean = true,
) {
    val range = viewport.priceHigh - viewport.priceLow
    if (candles.isEmpty() || !cw.isFinite() || cw <= 0f || !ch.isFinite() || ch <= 0f) return
    if (!range.isFinite() || range <= 0.0) return
    labelPaint.textSize = SL_LABEL_DP * density
    labelPaint.textAlign = Paint.Align.LEFT
    DeepNumerologyDrawing(analysis, settings.sanitized(), candles, viewport, cw, ch, density, dataActionable).run { draw(labelPaint) }
}

private class DeepNumerologyDrawing(
    private val analysis: DeepNumerologyAnalysis,
    private val cfg: DeepNumerologySettings,
    private val candles: List<Candle>,
    private val viewport: ChartViewport,
    private val cw: Float,
    private val ch: Float,
    private val scale: Float,
    private val dataActionable: Boolean,
) {
    /** End of the last chart candle. Nothing newer may be drawn (replay safe). */
    private val horizonMs = candles.last().timestamp + barSpanMs(candles)
    private val chartBarMs = barSpanMs(candles).coerceAtLeast(1L)
    private val labels = ArrayList<OverlayLabel>()
    private val above = ArrayList<EdgeItem>()
    private val below = ArrayList<EdgeItem>()
    private val dash = PathEffect.dashPathEffect(floatArrayOf(4f * scale, 3f * scale))
    private val dots = PathEffect.dashPathEffect(floatArrayOf(1.5f * scale, 3f * scale))

    /** Visible candle index range, clamped to the chart. */
    private val firstVisibleIndex: Int = floor(viewport.startIndex.toDouble()).toInt().coerceIn(0, candles.lastIndex)
    private val lastVisibleIndex: Int = ceil((viewport.startIndex + viewport.visibleBars).toDouble()).toInt().coerceIn(0, candles.lastIndex)
    private val visibleStartMs: Long = candles[firstVisibleIndex].timestamp
    private val visibleEndMs: Long = candles[lastVisibleIndex].timestamp + chartBarMs
    private val maxHorizonMs: Long = (analysis.signals.maxOfOrNull { it.horizonBars } ?: 0) * chartBarMs

    fun DrawScope.draw(paint: Paint) {
        val mode = cfg.displayMode
        if (cfg.showZones) zones(mode)
        if (!dataActionable) {
            labels += OverlayLabel(
                "DN paused · data is not LIVE",
                x = 6f * scale,
                baseline = 14f * scale,
                color = DnAmber,
                priority = PRIORITY_EDGE + 1,
                tag = true,
            )
            drawEdgeTags(above, top = true, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
            drawEdgeTags(below, top = false, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
            drawLabels(labels, cw, ch, scale, paint)
            return
        }
        when (mode) {
            NumerologyDisplayMode.SMART -> {
                if (cfg.showSignals) signals(mode, withBoxes = false, detail = false)
            }
            NumerologyDisplayMode.GEOMETRY -> {
                projections()
                cycleWindows()
                if (cfg.showSignals) signals(mode, withBoxes = true, detail = false)
            }
            NumerologyDisplayMode.DEEP_X_RAY -> {
                projections()
                cycleWindows()
                if (cfg.showSignals) signals(mode, withBoxes = true, detail = true)
                if (cfg.showHistory) forecasts()
            }
        }
        drawEdgeTags(above, top = true, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawEdgeTags(below, top = false, cw = cw, ch = ch, scale = scale, paint = paint, labels = labels)
        drawLabels(labels, cw, ch, scale, paint)
    }

    /** Chart candle index whose open time is the latest at or before [timeMs]; -1 before the first. */
    private fun indexAt(timeMs: Long): Int {
        val i = candles.binarySearchBy(timeMs) { it.timestamp }
        return if (i >= 0) i else -i - 2
    }

    private fun x(index: Float): Float = viewport.xForIndex(index, cw)

    private fun xAt(timeMs: Long): Float {
        val i = indexAt(timeMs)
        return if (i < 0) -1f else x(i.toFloat())
    }

    private fun y(price: Double): Float = viewport.yForPrice(price, ch)

    /**
     * Label baseline kept inside the chart. Stacked panes can shrink the chart
     * below one label line; `coerceIn(10f * scale, ch - 2f * scale)` then had an
     * inverted range and threw on the render thread. Here it degrades instead.
     */
    private fun labelY(requested: Float): Float =
        chartOverlayLabelBaseline(requested, 10f * scale, ch, 2f * scale) ?: (10f * scale)

    private fun inChart(price: Double): Boolean = price in viewport.priceLow..viewport.priceHigh

    private fun roleColor(role: ZoneRole): Color = when (role) {
        ZoneRole.SUPPORT -> SlBuyColor
        ZoneRole.RESISTANCE -> SlSellColor
        ZoneRole.NEUTRAL -> DnViolet
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

    /** First signal index with confirmationTimeMs >= [timeMs]. */
    private fun firstSignalFrom(timeMs: Long): Int {
        var lo = 0
        var hi = analysis.signals.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (analysis.signals[mid].confirmationTimeMs < timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** First signal index with confirmationTimeMs > [timeMs]. */
    private fun firstSignalAfter(timeMs: Long): Int {
        var lo = 0
        var hi = analysis.signals.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (analysis.signals[mid].confirmationTimeMs <= timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Signals whose entry or exit can touch the visible window, in chronological order. */
    private fun visibleSignals(): List<NumerologySignal> {
        val from = firstSignalFrom(visibleStartMs - maxHorizonMs)
        val to = firstSignalAfter(visibleEndMs)
        if (to <= from) return emptyList()
        return NumerologyViewFilter.visible(analysis.signals.subList(from, to), visibleStartMs, visibleEndMs, horizonMs)
    }

    // ---- Resonance zones ----

    private fun DrawScope.zones(mode: NumerologyDisplayMode) {
        val live = horizonMs >= analysis.toTimeMs - chartBarMs / 2
        val active = analysis.zones
            .filter { it.active && (mode != NumerologyDisplayMode.SMART || it.role != ZoneRole.NEUTRAL) }
            .take(if (mode == NumerologyDisplayMode.SMART) 3 else MAX_ZONES)
        active.forEach { zone ->
            val anchor = zone.projections.minOfOrNull { it.anchorTimeUtcMs } ?: return@forEach
            val startIdx = indexAt(anchor).coerceAtLeast(0)
            val x0 = x(startIdx.toFloat()).coerceIn(0f, cw)
            val x1 = cw
            val yHigh = y(zone.high)
            val yLow = y(zone.low)
            if (!yHigh.isFinite() || !yLow.isFinite()) return@forEach
            if (maxOf(yHigh, yLow) < 0f || minOf(yHigh, yLow) > ch) return@forEach
            val color = roleColor(zone.role)
            val alpha = if (zone.active && live) 1f else 0.5f
            val top = minOf(yHigh, yLow).coerceIn(0f, ch)
            val bottom = maxOf(yHigh, yLow).coerceIn(0f, ch)
            if (bottom - top >= 1f && x1 - x0 >= 1f) {
                drawRoundRect(
                    color = color.copy(alpha = 0.09f * alpha),
                    topLeft = Offset(x0, top),
                    size = Size(x1 - x0, bottom - top),
                    cornerRadius = CornerRadius(2f * scale, 2f * scale),
                )
                drawRoundRect(
                    color = color.copy(alpha = 0.45f * alpha),
                    topLeft = Offset(x0, top),
                    size = Size(x1 - x0, bottom - top),
                    cornerRadius = CornerRadius(2f * scale, 2f * scale),
                    style = Stroke(0.8f * scale, pathEffect = dash),
                )
            }
            val text = when (mode) {
                NumerologyDisplayMode.SMART -> "${zone.role.label.take(1)} ${fmt(zone.score)} · ${zone.independentFamilies} fam · t${zone.touches}"
                NumerologyDisplayMode.GEOMETRY -> "${zone.role.label.take(1)} ${HighWinFormat.price(zone.center)} · ${fmt(zone.score)}"
                NumerologyDisplayMode.DEEP_X_RAY ->
                    "S ${fmt(zone.score)} = ${String.format(Locale.US, "%.2f+%.2f+%.2f+%.2f", zone.convergence, zone.reliability, zone.phaseAlignment, zone.stability)}"
            }
            labels += OverlayLabel(text, cw - 4f * scale, (top - 3f * scale).let(::labelY), color, PRIORITY_SIGNAL + 3, alignRight = true)
        }
    }

    // ---- Projections (GEOMETRY and DEEP X-RAY) ----

    private fun DrawScope.projections() {
        val lines = ArrayList<Triple<Double, Long, String>>()
        analysis.zones.filter { it.active }.forEach { zone ->
            zone.projections.sortedBy { kotlin.math.abs(it.price - zone.center) }.take(3).forEach { p ->
                lines += Triple(p.price, p.anchorTimeUtcMs, "${HighWinFormat.price(p.price)} ${p.engine.id}")
            }
        }
        lines.distinctBy { "${it.first}|${it.third}" }.take(MAX_PROJECTIONS).forEach { (price, anchor, text) ->
            val yy = y(price)
            if (!yy.isFinite() || yy !in 0f..ch) return@forEach
            val x0 = xAt(anchor).coerceIn(0f, cw)
            drawLine(DnViolet.copy(alpha = 0.35f), Offset(x0, yy), Offset(cw, yy), 0.8f * scale, pathEffect = dots)
            labels += OverlayLabel(text, cw - 4f * scale, (yy - 3f * scale).let(::labelY), DnViolet, PRIORITY_SIGNAL + 2, alignRight = true)
        }
    }

    // ---- Cycle windows: future time bands after the last analysed bar ----

    private fun DrawScope.cycleWindows() {
        if (analysis.barsAnalysed < 2 || analysis.cycleWindows.isEmpty()) return
        // Future windows belong to "now": hide them while replay shows an older chart moment.
        if (horizonMs < analysis.toTimeMs - chartBarMs / 2) return
        val analysisBarMs = ((analysis.toTimeMs - analysis.fromTimeMs) / (analysis.barsAnalysed - 1)).coerceAtLeast(1L)
        val lastBar = analysis.barsAnalysed - 1
        analysis.cycleWindows.take(4).forEach { w: CycleWindow ->
            val startOffset = (w.earliestBar - lastBar).coerceAtLeast(1)
            val endOffset = (w.latestBar - lastBar).coerceAtLeast(startOffset)
            val startTime = analysis.toTimeMs + (startOffset - 1) * analysisBarMs
            val endTime = analysis.toTimeMs + endOffset * analysisBarMs
            val startBars = 1f + (startTime - horizonMs).toFloat() / chartBarMs
            val endBars = 1f + (endTime - horizonMs).toFloat() / chartBarMs
            val x0 = x(candles.lastIndex + startBars).coerceIn(0f, cw)
            val x1 = x(candles.lastIndex + endBars).coerceIn(0f, cw)
            if (!x0.isFinite() || !x1.isFinite() || x1 - x0 < 1f) return@forEach
            drawRect(DnAmber.copy(alpha = 0.10f), Offset(x0, 0f), Size(x1 - x0, ch))
            drawLine(DnAmber.copy(alpha = 0.55f), Offset(x0, 0f), Offset(x0, ch), 1f * scale, pathEffect = dash)
            labels += OverlayLabel(w.label, x0 + 2f * scale, 11f * scale, DnAmber, PRIORITY_OUTCOME, tag = true)
        }
    }

    // ---- Confirmed signals ----

    private fun DrawScope.signals(mode: NumerologyDisplayMode, withBoxes: Boolean, detail: Boolean) {
        val candidates = visibleSignals()
        val shown: List<NumerologySignal> = when (mode) {
            NumerologyDisplayMode.SMART -> NumerologyViewFilter.smartSignals(candidates, cfg.showHistory, MAX_SMART_SIGNALS)
            NumerologyDisplayMode.GEOMETRY -> NumerologyViewFilter.proSignals(candidates, cfg.showHistory, MAX_PRO_SIGNALS)
            NumerologyDisplayMode.DEEP_X_RAY -> candidates.takeLast(MAX_RESEARCH_SIGNALS)
        }
        shown.forEach { s ->
            val boxes = withBoxes && (mode != NumerologyDisplayMode.SMART || s.isOpen)
            drawSignal(s, boxes, detail, outcomeLabel = mode != NumerologyDisplayMode.SMART)
        }
        // Live levels of the newest open signal go to the edges when off screen.
        val open = candidates.lastOrNull { it.isOpen }
        if (open != null) edgeTags(open)
    }

    private fun DrawScope.edgeTags(s: NumerologySignal) {
        val side = if (s.direction == SignalDirection.BUY) "BUY" else "SELL"
        fun tag(price: Double, name: String, color: Color, rank: Int) {
            if (inChart(price)) return
            val distance = if (price > viewport.priceHigh) price - viewport.priceHigh else viewport.priceLow - price
            val item = EdgeItem("DN $side $name ${HighWinFormat.price(price)}", color, distance, rank)
            if (price > viewport.priceHigh) above += item else below += item
        }
        tag(s.entry, "entry", if (s.direction == SignalDirection.BUY) SlBuyColor else SlSellColor, 0)
        tag(s.stop, "SL", SlSellColor, 1)
        tag(s.target, "TP", SlBuyColor, 2)
    }

    private fun DrawScope.drawSignal(s: NumerologySignal, withBoxes: Boolean, detail: Boolean, outcomeLabel: Boolean) {
        val entryX = xAt(s.confirmationTimeMs - 1)
        if (!entryX.isFinite() || entryX < 0f || entryX > cw) return
        val resolved = s.outcome.isResolved
        val exitX = if (resolved && s.resolvedAtMs != null) {
            xAt(s.resolvedAtMs - 1).let { if (it < 0f) entryX else it.coerceIn(entryX, cw) }
        } else cw
        val x0 = entryX.coerceIn(0f, cw)
        val x1 = exitX.coerceIn(x0, cw)
        val live = !resolved
        val entryColor = if (s.direction == SignalDirection.BUY) SlBuyColor else SlSellColor

        if (withBoxes) {
            box(x0, x1, y(s.entry), y(s.target), SlBuyColor, live)
            box(x0, x1, y(s.entry), y(s.stop), SlSellColor, live)
            line(x0, x1, y(s.target), SlBuyColor, if (live) 1.3f else 1f)
            line(x0, x1, y(s.stop), SlSellColor, if (live) 1.3f else 1f)
            line(x0, x1, y(s.entry), SlTimeColor, 1f, dash)
        }
        val entryY = y(s.entry)
        if (entryY.isFinite() && entryY in 0f..ch) arrow(x0, entryY, s.direction)

        // Latest open signal: exact levels as text.
        if (live && entryX <= cw) {
            if (detail) {
                labels += OverlayLabel(
                    "${s.direction.label} ${HighWinFormat.price(s.entry)} SL ${HighWinFormat.price(s.stop)} TP ${HighWinFormat.price(s.target)} · " +
                        "score ${fmt(s.zoneScore)} · ${s.engines.size} eng/${s.zoneScore.let { _ -> s.featureSnapshot["families"]?.toInt() ?: 0 }} fam · ${s.phaseAtCreation.label}",
                    x0 + 6f * scale, (entryY + 13f * scale).let(::labelY), entryColor, PRIORITY_OPEN_TRADE, tag = true,
                )
            } else {
                labels += OverlayLabel(
                    "${s.direction.label} ${HighWinFormat.price(s.entry)} · SL ${HighWinFormat.price(s.stop)} · TP ${HighWinFormat.price(s.target)}",
                    x0 + 6f * scale, (entryY + 13f * scale).let(::labelY), entryColor, PRIORITY_OPEN_TRADE, tag = true,
                )
            }
            labels += OverlayLabel("○ open", x0 + 7f * scale, (entryY - 8f * scale).let(::labelY), DnFlat, PRIORITY_SIGNAL)
            return
        }
        if (resolved) drawOutcome(s, x1, outcomeLabel)
    }

    /** Distinct outcome mark: ✓ win, ✗ loss, ◇ expired, — void. */
    private fun DrawScope.drawOutcome(s: NumerologySignal, x: Float, withLabel: Boolean) {
        val exitPrice = s.exitPrice ?: return
        val yy = y(exitPrice)
        if (!yy.isFinite() || yy !in 0f..ch || x !in 0f..cw) return
        val r = s.rNet ?: s.rGross
        val rText = r?.let { HighWinFormat.r(it) }.orEmpty()
        val (mark, color, text) = when (s.outcome) {
            SignalOutcome.WIN -> Triple("✓", SlBuyColor, "✓ $rText")
            SignalOutcome.LOSS -> Triple("✗", SlSellColor, "✗ $rText")
            SignalOutcome.EXPIRED_PROFIT -> Triple("◇", DnAmber, "◇ exp $rText")
            SignalOutcome.EXPIRED_LOSS -> Triple("◇", DnAmber, "◇ exp $rText")
            SignalOutcome.EXPIRED_FLAT -> Triple("◇", DnAmber, "◇ exp flat")
            SignalOutcome.VOID -> Triple("—", DnFlat, "— void")
            SignalOutcome.UNRESOLVED -> return
        }
        if (mark == "◇") {
            // Hollow diamond: distinct from a closed win or loss.
            val h = 4f * scale
            val path = Path().apply {
                moveTo(x, yy - h); lineTo(x + h, yy); lineTo(x, yy + h); lineTo(x - h, yy); close()
            }
            drawPath(path, color, style = Stroke(1.4f * scale))
        } else if (mark == "—") {
            drawLine(color, Offset(x - 4f * scale, yy), Offset(x + 4f * scale, yy), 1.4f * scale)
        } else {
            drawCircle(color.copy(alpha = 0.25f), 6f * scale, Offset(x, yy))
            drawCircle(color, 2.6f * scale, Offset(x, yy))
        }
        if (withLabel) {
            labels += OverlayLabel(text, x + 7f * scale, (yy + 3f * scale).let(::labelY), color, PRIORITY_OUTCOME, tag = true)
        }
    }

    private fun DrawScope.arrow(x: Float, yEntry: Float, direction: SignalDirection) {
        if (x !in 0f..cw || !yEntry.isFinite()) return
        val buy = direction == SignalDirection.BUY
        val color = if (buy) SlBuyColor else SlSellColor
        val a = 6f * scale
        val y = if (buy) yEntry + 14f * scale else yEntry - 14f * scale
        if (y !in a..(ch - a)) return
        val path = Path().apply {
            if (buy) {
                moveTo(x, y - a); lineTo(x + a * 0.85f, y + a * 0.7f); lineTo(x - a * 0.85f, y + a * 0.7f)
            } else {
                moveTo(x, y + a); lineTo(x + a * 0.85f, y - a * 0.7f); lineTo(x - a * 0.85f, y - a * 0.7f)
            }
            close()
        }
        drawPath(path, color)
    }

    private fun DrawScope.box(x0: Float, x1: Float, yA: Float, yB: Float, color: Color, live: Boolean) {
        if (!yA.isFinite() || !yB.isFinite()) return
        val top = minOf(yA, yB).coerceIn(0f, ch)
        val bottom = maxOf(yA, yB).coerceIn(0f, ch)
        if (bottom - top < 1f || x1 - x0 < 1f) return
        drawRoundRect(
            color = color.copy(alpha = if (live) 0.20f else 0.10f),
            topLeft = Offset(x0, top),
            size = Size(x1 - x0, bottom - top),
            cornerRadius = CornerRadius(2f * scale, 2f * scale),
        )
    }

    private fun DrawScope.line(x0: Float, x1: Float, y: Float, color: Color, width: Float, effect: PathEffect? = null) {
        if (!y.isFinite() || y !in 0f..ch || x1 <= x0) return
        drawLine(color.copy(alpha = 0.75f), Offset(x0, y), Offset(x1, y), width * scale, pathEffect = effect)
    }

    // ---- Forecasts (DEEP X-RAY) ----

    private fun DrawScope.forecasts() {
        val shown = analysis.forecasts.filter {
            it.createdAtMs <= horizonMs && it.createdAtMs in (visibleStartMs - maxHorizonMs)..visibleEndMs
        }
        val open = shown.filter { !it.resolved }
        val closed = shown.filter { it.resolved }.takeLast(6)
        (open + closed).takeLast(10).forEach { f -> drawForecast(f) }
    }

    private fun DrawScope.drawForecast(f: NumerologyForecast) {
        val startX = xAt(f.createdAtMs - 1).coerceAtLeast(0f).coerceAtMost(cw)
        val endIndex = indexAt(f.interactionTimeMs?.takeIf { f.interacted == true } ?: f.latestInteractionMs)
        val endX = if (endIndex < 0) cw else x(endIndex.toFloat()).coerceIn(startX, cw)
        val yHigh = y(f.intervalHigh)
        val yLow = y(f.intervalLow)
        if (!yHigh.isFinite() || !yLow.isFinite()) return
        val top = minOf(yHigh, yLow).coerceIn(0f, ch)
        val bottom = maxOf(yHigh, yLow).coerceIn(0f, ch)
        val color = if (f.interacted == false) DnFlat else DnViolet
        if (bottom - top >= 1f && endX - startX >= 1f) {
            drawRoundRect(
                color = color.copy(alpha = 0.10f),
                topLeft = Offset(startX, top),
                size = Size(endX - startX, bottom - top),
                cornerRadius = CornerRadius(2f * scale, 2f * scale),
            )
            drawRoundRect(
                color = color.copy(alpha = 0.55f),
                topLeft = Offset(startX, top),
                size = Size(endX - startX, bottom - top),
                cornerRadius = CornerRadius(2f * scale, 2f * scale),
                style = Stroke(0.9f * scale, pathEffect = dash),
            )
        }
        val prob = f.interactionProbability
        val head = if (prob != null) "▭ ${(prob * 100).roundToInt()}%" else "▭ n=${f.supportingSample}"
        val tail = when {
            f.resolved && f.interacted == true -> " ✓"
            f.resolved -> " ✗"
            else -> ""
        }
        labels += OverlayLabel(head + tail, startX + 3f * scale, (top - 3f * scale).let(::labelY), color, PRIORITY_SIGNAL + 1, tag = true)
    }

    private companion object {
        const val MAX_ZONES = 6
        const val MAX_PROJECTIONS = 10
        const val MAX_SMART_SIGNALS = 12
        const val MAX_PRO_SIGNALS = 40
        const val MAX_RESEARCH_SIGNALS = 60
    }
}
