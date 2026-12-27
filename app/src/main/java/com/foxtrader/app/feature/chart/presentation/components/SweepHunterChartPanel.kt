package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.highwin.HighWinRisk
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.highwin.HighWinStats
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.sweephunter.SweepHunterEngine
import com.foxtrader.app.domain.usecase.sweephunter.SweepHunterEvidence
import com.foxtrader.app.domain.usecase.sweephunter.SweepMode
import com.foxtrader.app.domain.usecase.sweephunter.SweepStage
import com.foxtrader.app.domain.usecase.sweephunter.SweepTrade
import com.foxtrader.app.domain.usecase.sweephunter.SweepWatch
import com.foxtrader.app.feature.chart.presentation.components.layers.SweepGold
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import com.foxtrader.app.feature.sweephunter.presentation.SweepHunterState
import com.foxtrader.app.ui.theme.FoxTheme
import java.util.Locale

/**
 * Sweep Hunter panel inside the main price chart: what is happening now, open
 * trades with live R, and the score of each mode. Tap it for the equity curve,
 * risk, trade list and test results. Signals only: nothing here can place an order.
 *
 * @param state the indicator state for [symbol], or null while it still holds another symbol.
 */
@Composable
fun SweepHunterChartPanel(
    symbol: String,
    state: SweepHunterState?,
    modes: Set<SweepMode>,
    account: HighWinSettings,
    livePrice: Double?,
    onSetModes: (Set<SweepMode>) -> Unit,
    onUpdateAccount: ((HighWinSettings) -> HighWinSettings) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FoxTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val analysis = state?.analysis
    val trades = remember(analysis, modes) { analysis?.trades(modes).orEmpty().sortedBy { it.timeUtcMs } }
    val price = livePrice?.takeIf { it.isFinite() && it > 0.0 }
    val cost = account.forSymbol(symbol).cost
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.surface.copy(alpha = if (expanded) 0.95f else 0.78f),
        border = BorderStroke(1.dp, SweepGold.copy(alpha = if (expanded) 0.6f else 0.3f)),
        modifier = modifier.widthIn(max = 260.dp).heightIn(max = 400.dp),
    ) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Header(state, expanded, onToggle = { expanded = !expanded }, onRemove = onRemove)
            if (state == null) return@Column
            state.analysis.watches.filter { it.mode in modes }.forEach { LiveLevel(it, price) }
            trades.filter { it.isOpen }.forEach { OpenTrade(it, price) }
            SweepMode.entries.filter { it in modes }.forEach { mode ->
                Score(mode, HighWinStats.ofResults(results(trades.filter { it.mode == mode }, cost)))
            }
            if (!expanded) return@Column
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 5.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Equity(trades, cost, account)
                PrimeChecks(state)
                RiskSettings(symbol, trades, account, onUpdateAccount)
                ClosedTrades(trades, cost)
                Tests(symbol)
                Section("Show") {
                    SweepMode.entries.forEach { mode ->
                        SettingSwitch(mode.label, mode in modes) { on -> onSetModes(if (on) modes + mode else modes - mode) }
                    }
                }
                Section("Info") { Line(SweepHunterEvidence.INFO, colors.textSecondary) }
            }
        }
    }
}

/** Results after costs in the order the trades ended. */
private fun results(trades: List<SweepTrade>, cost: Double): List<Double> =
    trades.sortedBy { it.exitTimeUtcMs }.mapNotNull { it.netR(cost) }

@Composable
private fun Header(state: SweepHunterState?, expanded: Boolean, onToggle: () -> Unit, onRemove: () -> Unit) {
    val colors = FoxTheme.colors
    val loading = state == null || (state.m15.loading && state.m15.candles == 0)
    val error = state?.m15?.error
    val (dot, status) = when {
        loading -> colors.textMuted to "loading…"
        error != null -> colors.bearish to "offline"
        state!!.m15.candles <= SweepHunterEngine.WARMUP -> colors.warning to "too few M15 candles"
        else -> colors.bullish to "${state.m15.candles} M15"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f, fill = false).clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).background(dot, CircleShape))
            Text("Sweep Hunter", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = SweepGold)
            Line(status, colors.textSecondary)
            Text(if (expanded) "▾" else "▴", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
        }
        Text(
            "×",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = colors.textSecondary,
            modifier = Modifier.clickable(onClick = onRemove).padding(start = 10.dp, end = 2.dp),
        )
    }
}

/** What the indicator waits for at one level, with the distance from the live price. */
@Composable
private fun LiveLevel(watch: SweepWatch, price: Double?) {
    val colors = FoxTheme.colors
    val buy = watch.side == SignalSide.BUY
    val level = HighWinFormat.price(watch.level)
    val beyond = price != null && if (buy) price < watch.level else price > watch.level
    val confirm = watch.confirmPrice
    when {
        watch.stage == SweepStage.CONFIRMING && confirm != null -> Line(
            "● ${watch.name} swept → ${watch.side.label} if M15 closes ${if (buy) "above" else "below"} " +
                "${HighWinFormat.price(confirm)} (${watch.candlesLeft} left)",
            if (buy) colors.bullishText else colors.bearishText,
            bold = true,
        )
        watch.stage == SweepStage.SWEEPING ->
            Line("◉ ${watch.name} $level sweep running, ${watch.candlesLeft} candles to close back", SweepGold, bold = true)
        beyond -> Line("◉ ${watch.name} $level is being swept now", SweepGold, bold = true)
        else -> {
            val away = price?.let { String.format(Locale.US, " · %.2f%% away", 100.0 * kotlin.math.abs(it - watch.level) / it) }.orEmpty()
            Line("○ ${watch.name} $level$away", colors.textSecondary)
        }
    }
}

/** Entry, live R and how far price is between stop and target. */
@Composable
private fun OpenTrade(trade: SweepTrade, price: Double?) {
    val colors = FoxTheme.colors
    val live = price?.let { trade.liveR(it) }
    val color = if ((live ?: 0.0) >= 0.0) colors.bullishText else colors.bearishText
    Line(
        "${trade.side.label} ${trade.mode.label} OPEN ${HighWinFormat.price(trade.entry)}" + live?.let { "  ${HighWinFormat.r(it)}" }.orEmpty(),
        color,
        bold = true,
    )
    if (live == null) return
    Canvas(Modifier.fillMaxWidth().height(6.dp)) {
        val middle = size.width / 2f
        val y = size.height / 2f
        drawLine(colors.border, Offset(0f, y), Offset(size.width, y), size.height / 2f)
        val end = middle + middle * live.coerceIn(-1.0, 1.0).toFloat()
        drawLine(if (live >= 0.0) colors.bullish else colors.bearish, Offset(middle, y), Offset(end, y), size.height / 2f)
        // A very narrow panel made `coerceIn(y, width - y)` an inverted range.
        drawCircle(colors.textPrimary, size.height / 2f, Offset(end.coerceIn(y, (size.width - y).coerceAtLeast(y)), y))
    }
}

/** Won, lost, win rate and total R, over a bar that shows won against lost. */
@Composable
private fun Score(mode: SweepMode, stats: HighWinStats) {
    val colors = FoxTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(mode.label, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, modifier = Modifier.width(36.dp))
        if (stats.closed == 0) {
            Line("no closed trade yet", colors.textMuted)
            return@Row
        }
        Column(Modifier.width(ScoreWidth), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Line("✓ ${stats.wins}", colors.bullishText)
                Line("✗ ${stats.losses}", colors.bearishText)
                Line(String.format(Locale.US, "%.0f%% · ", stats.winPercent) + HighWinFormat.r(stats.netR), colors.textPrimary)
            }
            Row(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape)) {
                if (stats.wins > 0) Box(Modifier.weight(stats.wins.toFloat()).height(3.dp).background(colors.bullish))
                if (stats.losses > 0) Box(Modifier.weight(stats.losses.toFloat()).height(3.dp).background(colors.bearish))
            }
        }
    }
}

private val ScoreWidth = 170.dp

/** Total R after each closed trade. */
@Composable
private fun Equity(trades: List<SweepTrade>, cost: Double, account: HighWinSettings) {
    val colors = FoxTheme.colors
    val results = results(trades, cost)
    if (results.size < 2) return
    val stats = HighWinStats.ofResults(results)
    val curve = results.runningFold(0.0) { sum, r -> sum + r }
    val color = if (stats.netR > 0.0) colors.bullish else colors.bearish
    Section("Result of ${stats.closed} trades: ${HighWinFormat.r(stats.netR)}") {
        Canvas(Modifier.fillMaxWidth().height(54.dp)) {
            val high = curve.max()
            val low = curve.min()
            val span = (high - low).coerceAtLeast(1e-9)
            fun y(v: Double) = (size.height * (0.05 + 0.9 * (high - v) / span)).toFloat()
            fun x(i: Int) = size.width * i / (curve.size - 1)
            drawLine(
                colors.borderStrong,
                Offset(0f, y(0.0)),
                Offset(size.width, y(0.0)),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
            )
            val line = Path()
            curve.forEachIndexed { i, v -> if (i == 0) line.moveTo(0f, y(v)) else line.lineTo(x(i), y(v)) }
            val area = Path().apply {
                addPath(line)
                lineTo(size.width, y(0.0))
                lineTo(0f, y(0.0))
                close()
            }
            drawPath(area, color.copy(alpha = 0.15f))
            drawPath(line, color, style = Stroke(1.6.dp.toPx()))
        }
        val money = HighWinFormat.signedMoney(stats.netR * account.riskMoney, account.accountCurrency)
        Line("At your risk: $money", if (stats.netR > 0.0) colors.bullishText else colors.bearishText)
        Line(
            "Worst fall ${HighWinFormat.r(-stats.maxDrawdownR)} · longest losing run ${stats.longestLosingRun}",
            colors.textSecondary,
        )
        if (cost == 0.0) Line("Before the spread. Enter it below to see the real result.", colors.warning)
    }
}

/** Whether Prime may trade now, and what is missing. */
@Composable
private fun PrimeChecks(state: SweepHunterState) {
    val colors = FoxTheme.colors
    @Composable
    fun check(done: Boolean, text: String) = Line("${if (done) "✓" else "·"} $text", if (done) colors.bullishText else colors.textSecondary)
    Section("Prime now") {
        val day = state.analysis.day
        if (day == null) {
            Line(
                if (state.d1.loading) "loading D1 candles…" else "Needs more than ${HighWinEngine.DIP_WARMUP} daily candles.",
                colors.textSecondary,
            )
        } else {
            check(day.upTrend, "D1 above its 200-day average")
            check(day.rsi < HighWinEngine.DIP_RSI, String.format(Locale.US, "D1 RSI(2) %.0f, needs under %.0f", day.rsi, HighWinEngine.DIP_RSI))
            check(
                state.analysis.watches.any { it.mode == SweepMode.PRIME },
                "Asian low waiting, ${SweepHunterEngine.ASIA_END_HOUR}:00–${SweepHunterEngine.PRIME_END_HOUR}:00 UTC",
            )
        }
        listOfNotNull(state.m15.error, state.d1.error).distinct().forEach { Line(it, colors.bearishText) }
    }
}

@Composable
private fun RiskSettings(
    symbol: String,
    trades: List<SweepTrade>,
    account: HighWinSettings,
    onUpdate: ((HighWinSettings) -> HighWinSettings) -> Unit,
) {
    val colors = FoxTheme.colors
    Section("Risk · ${HighWinFormat.input(account.riskPercent)}% = ${HighWinFormat.money(account.riskMoney, account.accountCurrency)}") {
        val newest = trades.lastOrNull()
        AccountFields(symbol, newest?.entry, account, onUpdate)
        if (newest != null) {
            PositionSize(
                name = "${newest.mode.label} ${newest.side.label} ${HighWinFormat.time(newest.timeUtcMs)}",
                stop = newest.stop,
                size = HighWinRisk.lotSize(symbol, newest.entry, newest.stop, account),
                currency = account.accountCurrency,
            )
        }
        Line("Shared with High Win.", colors.textMuted)
    }
}

private enum class SweepFilter(val label: String) { ALL("All"), WON("Won"), LOST("Lost") }

@Composable
private fun ClosedTrades(trades: List<SweepTrade>, cost: Double) {
    val colors = FoxTheme.colors
    var filter by rememberSaveable { mutableStateOf(SweepFilter.ALL) }
    val closed = trades.mapNotNull { t -> t.netR(cost)?.let { t to it } }.asReversed()
    if (closed.isEmpty()) return
    val shown = closed.filter { (_, r) -> filter == SweepFilter.ALL || (r > 0.0) == (filter == SweepFilter.WON) }
    Section("Won and lost trades") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SweepFilter.entries.forEach { f ->
                FilterChip(
                    selected = f == filter,
                    onClick = { filter = f },
                    label = { Text(f.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        shown.take(MAX_ROWS).forEach { (t, r) -> TradeRow(t, r, if (r > 0.0) colors.bullishText else colors.bearishText) }
        if (shown.size > MAX_ROWS) Line("Newest $MAX_ROWS of ${shown.size}", colors.textMuted)
        Line(if (cost > 0.0) "After the spread you entered." else "Before spread and costs.", colors.textMuted)
    }
}

@Composable
private fun TradeRow(trade: SweepTrade, r: Double, color: Color) {
    val how = if (trade.sweepCandles == 1) "candle" else "${trade.sweepCandles} candles"
    Line(
        "${if (r > 0.0) "✓" else "✗"} ${HighWinFormat.time(trade.timeUtcMs)} ${trade.side.label} ${trade.levelName} ($how) " +
            "${trade.exit?.label} ${HighWinFormat.r(r)}",
        color,
    )
}

/** What the tests said about this symbol, good or bad. */
@Composable
private fun Tests(symbol: String) {
    val colors = FoxTheme.colors
    Section("Tested on $symbol, after costs") {
        val tests = SweepHunterEvidence.of(symbol)
        if (tests.isEmpty()) Line("Not tested on this symbol.", colors.warning)
        tests.forEach { (mode, periods) ->
            val bad = periods.last().averageR <= 0.0
            Line("${mode.label}: ${if (bad) "lost money lately" else "earned lately"}", if (bad) colors.bearishText else colors.bullishText)
            periods.forEach { Line("   $it", colors.textSecondary) }
        }
    }
}

private const val MAX_ROWS = 30
