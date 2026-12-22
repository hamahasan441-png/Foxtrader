package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.highwin.HighWinEvidence
import com.foxtrader.app.domain.usecase.highwin.HighWinMode
import com.foxtrader.app.domain.usecase.highwin.HighWinRisk
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.highwin.HighWinStats
import com.foxtrader.app.domain.usecase.highwin.HighWinTrade
import com.foxtrader.app.domain.usecase.stronglevel.LotSizeResult
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import com.foxtrader.app.feature.highwin.presentation.HighWinState
import com.foxtrader.app.ui.theme.FoxTheme
import java.util.Locale

/**
 * High Win panel inside the main price chart: trends, won and lost trades of
 * each mode, the running trades and the risk. Tap it for the trade list, the
 * risk settings and the test results. Signals only: nothing here can place an order.
 *
 * @param state the indicator state for [symbol], or null while it still holds another symbol.
 */
@Composable
fun HighWinChartPanel(
    symbol: String,
    state: HighWinState?,
    settings: HighWinSettings,
    livePrice: Double?,
    onUpdateSettings: ((HighWinSettings) -> HighWinSettings) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FoxTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val trades = state?.trades(settings.modes).orEmpty()
    val now = System.currentTimeMillis()
    val running = trades.filter { it.isRunning(now) }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.surface.copy(alpha = if (expanded) 0.95f else 0.75f),
        border = if (expanded) BorderStroke(1.dp, colors.borderStrong) else null,
        modifier = modifier.widthIn(max = 260.dp).heightIn(max = 380.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Header(status(state), expanded, onToggle = { expanded = !expanded }, onRemove = onRemove)
            if (state == null) return@Column
            Trends(state)
            Scores(trades, settings, symbol)
            running.forEach { RunningTrade(it, livePrice) }
            RiskSummary(running, settings)
            if (!expanded) return@Column
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Risk(symbol, trades, settings, onUpdateSettings)
                Results(trades, settings.forSymbol(symbol).cost)
                Evidence(symbol)
                Status(state, trades, now)
                Modes(settings, onUpdateSettings)
                Section("Info") { Line(HighWinEvidence.INFO, colors.textSecondary) }
            }
        }
    }
}

private fun status(state: HighWinState?): String = when {
    state == null || (state.m5.loading && state.m5.candles == 0) -> "loading…"
    state.m5.candles == 0 && state.d1.candles == 0 -> "no candles"
    else -> "${state.m5.candles} M5 · ${state.d1.candles} D1"
}

@Composable
private fun Header(status: String, expanded: Boolean, onToggle: () -> Unit, onRemove: () -> Unit) {
    val colors = FoxTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f, fill = false).clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
            Text("High Win", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colors.accent)
            Spacer(Modifier.width(6.dp))
            Text(
                status,
                style = MaterialTheme.typography.labelSmall,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(if (expanded) "  ▾" else "  ▴", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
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

@Composable
private fun Trends(state: HighWinState) {
    val colors = FoxTheme.colors
    if (state.trends.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        state.trends.forEach { t ->
            when {
                t.direction > 0 -> Line("${t.timeframe} ▲", colors.bullishText)
                t.direction < 0 -> Line("${t.timeframe} ▼", colors.bearishText)
                else -> Line("${t.timeframe} –", colors.textMuted)
            }
        }
    }
}

/** Won, lost, win rate and total R of each mode that is on. */
@Composable
private fun Scores(trades: List<HighWinTrade>, settings: HighWinSettings, symbol: String) {
    val colors = FoxTheme.colors
    val cost = settings.forSymbol(symbol).cost
    HighWinMode.entries.filter { it in settings.modes }.forEach { mode ->
        val stats = HighWinStats.of(trades.filter { it.mode == mode }, cost)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(mode.label, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, modifier = Modifier.width(34.dp))
            if (stats.closed == 0) {
                Line("no closed trade yet", colors.textMuted)
            } else {
                Line("✓ ${stats.wins}", colors.bullishText)
                Line("✗ ${stats.losses}", colors.bearishText)
                Line(String.format(Locale.US, "%.0f%% · ", stats.winPercent) + HighWinFormat.r(stats.netR), colors.textSecondary)
            }
        }
    }
}

@Composable
private fun RunningTrade(trade: HighWinTrade, livePrice: Double?) {
    val colors = FoxTheme.colors
    val live = livePrice?.takeIf { it.isFinite() }?.let { " · " + HighWinFormat.r(trade.liveR(it)) }.orEmpty()
    Line(
        "${trade.side.label} ${trade.mode.label} OPEN ${HighWinFormat.price(trade.entry)}$live",
        if (trade.side == SignalSide.BUY) colors.bullishText else colors.bearishText,
        bold = true,
    )
}

@Composable
private fun RiskSummary(running: List<HighWinTrade>, settings: HighWinSettings) {
    val colors = FoxTheme.colors
    val open = running.sumOf { it.openRisk }
    val each = "Risk ${percent(settings.riskPercent)} = ${HighWinFormat.money(settings.riskMoney, settings.accountCurrency)}"
    if (open > 0.0) {
        val total = "open ${percent(open * settings.riskPercent)}"
        Line("$each · $total", if (open > 1.0) colors.warning else colors.textSecondary)
    } else {
        Line(each, colors.textSecondary)
    }
}

@Composable
private fun Risk(
    symbol: String,
    trades: List<HighWinTrade>,
    settings: HighWinSettings,
    onUpdate: ((HighWinSettings) -> HighWinSettings) -> Unit,
) {
    val colors = FoxTheme.colors
    val own = settings.forSymbol(symbol)
    val currency = settings.accountCurrency
    Section("Risk · maximum ${percent(HighWinSettings.MAX_RISK_PERCENT)} per trade") {
        val trade = trades.maxByOrNull { it.timeUtcMs }
        AccountFields(symbol, trade?.entry, settings, onUpdate)
        if (trade != null) {
            PositionSize(
                name = "${trade.mode.label} ${trade.side.label} ${HighWinFormat.time(trade.timeUtcMs)}",
                stop = trade.stop,
                size = HighWinRisk.lotSize(symbol, trade, settings),
                currency = currency,
            )
        }
        val stats = HighWinStats.of(trades, own.cost)
        if (stats.closed > 0) {
            Line(
                "All closed trades at this risk: ${HighWinFormat.signedMoney(stats.netR * settings.riskMoney, currency)}",
                if (stats.netR > 0.0) colors.bullishText else colors.bearishText,
            )
            Line(
                "Worst fall ${HighWinFormat.r(-stats.maxDrawdownR)} = " +
                    HighWinFormat.money(stats.maxDrawdownR * settings.riskMoney, currency) +
                    " · longest losing run ${stats.longestLosingRun}",
                colors.textSecondary,
            )
        }
        if (own.cost == 0.0) Line("Enter your spread to see results after costs.", colors.warning)
        Line("Half, Wide and Dip can be open together; each one adds its own risk.", colors.textMuted)
    }
}

/** Balance, risk, spread and contract size of [symbol]. [entry] is a recent price, used to see whether an exchange rate is needed. */
@Composable
internal fun AccountFields(
    symbol: String,
    entry: Double?,
    settings: HighWinSettings,
    onUpdate: ((HighWinSettings) -> HighWinSettings) -> Unit,
) {
    val own = settings.forSymbol(symbol)
    val currency = settings.accountCurrency
    val quote = HighWinRisk.quoteCurrency(symbol)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        HighWinSettings.ACCOUNT_CURRENCIES.forEach { c ->
            FilterChip(
                selected = c == currency,
                onClick = { onUpdate { it.copy(accountCurrency = c) } },
                label = { Text(c, style = MaterialTheme.typography.labelSmall) },
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumberField("Balance", settings.balance, "balance") { v -> onUpdate { it.copy(balance = v ?: 0.0) } }
        NumberField("Risk %", settings.riskPercent, "risk") { v ->
            onUpdate { it.copy(riskPercent = (v ?: 0.0).coerceAtMost(HighWinSettings.MAX_RISK_PERCENT)) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumberField("Spread (price)", own.cost, symbol) { v -> onUpdate { s -> s.withSymbol(symbol) { it.copy(cost = v ?: 0.0) } } }
        NumberField("1 lot = units", own.contractSize ?: HighWinRisk.defaultContractSize(symbol), symbol) { v ->
            onUpdate { s -> s.withSymbol(symbol) { it.copy(contractSize = v?.takeIf { x -> x > 0.0 }) } }
        }
    }
    if (own.quoteRate != null || (entry != null && HighWinRisk.quoteRate(symbol, entry, settings) == null)) {
        Row { NumberField("1 ${quote ?: "price unit"} in $currency", own.quoteRate, symbol + currency) { v ->
            onUpdate { s -> s.withSymbol(symbol) { it.copy(quoteRate = v?.takeIf { x -> x > 0.0 }) } }
        } }
    }
}

@Composable
internal fun PositionSize(name: String, stop: Double, size: LotSizeResult?, currency: String) {
    val colors = FoxTheme.colors
    when {
        size == null -> Line("Enter the exchange rate to get a lot size.", colors.warning)
        size.lots <= 0.0 -> Line("Enter a balance to get a lot size.", colors.warning)
        else -> Line(
            "Newest trade ($name): ${String.format(Locale.US, "%.2f", size.lots)} lot · loses " +
                "${HighWinFormat.money(size.actualRiskAmount, currency)} at SL ${HighWinFormat.price(stop)}",
            colors.textPrimary,
        )
    }
    size?.warning?.let { Line(it, colors.bearishText) }
    Line("Check the lot size against your broker's contract.", colors.textMuted)
}

/** A number that is applied while typing. [key] resets the text when it belongs to something else. */
@Composable
private fun RowScope.NumberField(label: String, value: Double?, key: String, onChange: (Double?) -> Unit) {
    var text by remember(key) { mutableStateOf(value?.let { HighWinFormat.input(it) }.orEmpty()) }
    OutlinedTextField(
        value = text,
        onValueChange = { typed ->
            text = typed
            onChange(typed.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 })
        },
        label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.weight(1f),
    )
}

private enum class HighWinFilter(val label: String) { ALL("All"), WON("Won"), LOST("Lost") }

/** The newest closed trades, won and lost. */
@Composable
private fun Results(trades: List<HighWinTrade>, cost: Double) {
    val colors = FoxTheme.colors
    var filter by rememberSaveable { mutableStateOf(HighWinFilter.ALL) }
    val closed = trades.mapNotNull { t -> t.netR(cost)?.let { t to it } }.sortedByDescending { it.first.timeUtcMs }
    if (closed.isEmpty()) return
    val shown = closed.filter { (_, r) ->
        when (filter) {
            HighWinFilter.ALL -> true
            HighWinFilter.WON -> r > 0.0
            HighWinFilter.LOST -> r <= 0.0
        }
    }
    Section("Won and lost trades") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HighWinFilter.entries.forEach { f ->
                FilterChip(
                    selected = f == filter,
                    onClick = { filter = f },
                    label = { Text(f.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        shown.take(MAX_ROWS).forEach { (t, r) ->
            Line(
                "${if (r > 0.0) "✓" else "✗"} ${HighWinFormat.time(t.timeUtcMs)} ${t.mode.label} ${t.side.label} " +
                    "${HighWinFormat.price(t.entry)} ${t.exit?.label} ${HighWinFormat.r(r)}",
                if (r > 0.0) colors.bullishText else colors.bearishText,
            )
        }
        if (shown.size > MAX_ROWS) Line("Newest $MAX_ROWS of ${shown.size}", colors.textMuted)
        Line(if (cost > 0.0) "After the spread you entered." else "Before spread and costs.", colors.textMuted)
    }
}

/** What the tests said about this symbol, good or bad. */
@Composable
private fun Evidence(symbol: String) {
    val colors = FoxTheme.colors
    Section("Tested on $symbol, after costs") {
        val tests = HighWinEvidence.of(symbol)
        HighWinMode.entries.forEach { mode ->
            val periods = tests[mode].orEmpty()
            if (periods.isEmpty()) {
                Line("${mode.label}: not tested on this symbol", colors.warning)
                return@forEach
            }
            val bad = periods.last().averageR <= 0.0
            Line("${mode.label}: ${if (bad) "lost money lately" else "earned lately"}", if (bad) colors.bearishText else colors.bullishText)
            periods.forEach { Line("   $it", colors.textSecondary) }
        }
    }
}

@Composable
private fun Status(state: HighWinState, trades: List<HighWinTrade>, now: Long) {
    val colors = FoxTheme.colors
    Section("Status") {
        Line("${state.m5.candles} M5 candles for Half and Wide, ${state.d1.candles} D1 candles for Dip", colors.textSecondary)
        if (state.breakouts.half == null && !state.m5.loading) Line("Half and Wide need about 20 trading days of M5 candles.", colors.warning)
        if (state.dip.trend == null && !state.d1.loading) {
            Line("Dip needs more than ${HighWinEngine.DIP_WARMUP} daily candles.", colors.warning)
        }
        state.dip.rsi?.let { rsi ->
            val ready = if ((state.dip.trend?.direction ?: 0) > 0) "buys under ${HighWinEngine.DIP_RSI.toInt()}" else "waits for a D1 up trend"
            Line("Dip: RSI(2) ${String.format(Locale.US, "%.0f", rsi)}, $ready", colors.textSecondary)
        }
        val waiting = trades.count { it.isOpen && !it.isRunning(now) }
        if (waiting > 0) Line("$waiting older trades wait for M1 candles.", colors.textSecondary)
        listOfNotNull(state.m5.error, state.d1.error).distinct().forEach { Line(it, colors.bearishText) }
    }
}

@Composable
private fun Modes(settings: HighWinSettings, onUpdate: ((HighWinSettings) -> HighWinSettings) -> Unit) {
    Section("Show") {
        HighWinMode.entries.forEach { mode ->
            SettingSwitch(mode.label, mode in settings.modes) { on ->
                onUpdate { it.copy(modes = if (on) it.modes + mode else it.modes - mode) }
            }
        }
    }
}

private fun percent(value: Double): String = "${HighWinFormat.input(value)}%"

private const val MAX_ROWS = 30
