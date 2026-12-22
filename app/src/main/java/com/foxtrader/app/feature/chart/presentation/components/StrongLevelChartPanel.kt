package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.foxtrader.app.domain.usecase.stronglevel.FeedState
import com.foxtrader.app.domain.usecase.stronglevel.HistoryCoverage
import com.foxtrader.app.domain.usecase.stronglevel.LotSizeRequest
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelConfig
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelController
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLotSize
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelStrategy
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelTradeStats
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelTrend
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelV2
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import com.foxtrader.app.domain.usecase.stronglevel.SymbolContractSpec
import com.foxtrader.app.feature.stronglevel.presentation.StrongLevelFormat
import com.foxtrader.app.ui.theme.FoxTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Strong Level Breakout + POI panel inside the main price chart.
 *
 * The levels, zones and signals are drawn on the candles by the chart
 * overlay; this small card adds the status, the current or last signal, the
 * armed levels and the alert switch. Tap it for the signal details, skipped
 * signals, lot-size helper, info and settings. Signals only: nothing here can
 * place or change an order.
 *
 * @param state the indicator state for [symbol], or null while it still holds
 *   another symbol's state.
 * @param livePrice the chart's latest price, for the open trade's live R.
 */
@Composable
fun StrongLevelChartPanel(
    symbol: String,
    state: StrongLevelViewState?,
    settings: StrongLevelSettings,
    livePrice: Double?,
    onUpdateSettings: ((StrongLevelSettings) -> StrongLevelSettings) -> Unit,
    onToggleSymbol: (StrongLevelSymbol) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FoxTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val def = StrongLevelSymbol.fromSymbol(symbol)
    val status = panelStatus(def, state, settings)
    Surface(
        shape = RoundedCornerShape(8.dp),
        // Closed, it is one line of text on the chart; only the opened details get a card.
        color = colors.surface.copy(alpha = if (expanded) 0.92f else 0.45f),
        border = if (expanded) BorderStroke(1.dp, colors.borderStrong) else null,
        modifier = modifier
            .widthIn(max = 244.dp)
            .heightIn(max = 380.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Strong Level",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.accent,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        status.first,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = status.second,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        if (expanded) "  ▾" else "  ▴",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.textSecondary,
                    )
                }
                Text(
                    "×",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = colors.textSecondary,
                    modifier = Modifier
                        .clickable(onClick = onRemove)
                        .padding(start = 10.dp, end = 2.dp),
                )
            }
            if (!expanded && state != null) {
                TrendLine(state.trends)
                StrategyScores(settings.visibleTrades(state))
            }
            if (expanded) {
                state?.let { TrendLine(it.trends) }
                Summary(def, symbol, state, settings, livePrice, onUpdateSettings, onToggleSymbol)
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (def != null && state != null) Details(symbol, state, settings, livePrice)
                    InfoText(state)
                    SettingsSection(settings, onUpdateSettings, onToggleSymbol)
                }
            }
        }
    }
}

@Composable
private fun panelStatus(
    def: StrongLevelSymbol?,
    state: StrongLevelViewState?,
    settings: StrongLevelSettings,
): Pair<String, Color> {
    val colors = FoxTheme.colors
    return when {
        def == null -> "XAUUSD · EURUSD only" to colors.textMuted
        !settings.enabled -> "OFF" to colors.textMuted
        state == null -> "loading…" to colors.textSecondary
        state.usingChartScan -> "${scanText(state)} · alerts wait for M1" to colors.textSecondary
        state.insufficientData && state.historyLoading -> {
            val days = (state.coverage as? HistoryCoverage.Insufficient)?.days ?: 0.0
            "loading history ${oneDecimal(days)} d" to colors.textSecondary
        }
        state.insufficientData -> "INSUFFICIENT DATA" to colors.bearishText
        state.feedState is FeedState.Stale -> "STALE · alerts paused" to colors.warning
        state.feedState is FeedState.UnknownBrokerOffset -> "broker offset unknown" to colors.bearishText
        else -> {
            val days = when (val c = state.coverage) {
                is HistoryCoverage.Full -> c.days
                is HistoryCoverage.Partial -> c.days
                is HistoryCoverage.Insufficient -> c.days
            }
            val partial = if (state.coverage is HistoryCoverage.Partial) " partial" else ""
            "LIVE ·$partial ${oneDecimal(days)} d" to colors.bullishText
        }
    }
}

@Composable
private fun Summary(
    def: StrongLevelSymbol?,
    symbol: String,
    state: StrongLevelViewState?,
    settings: StrongLevelSettings,
    livePrice: Double?,
    onUpdateSettings: ((StrongLevelSettings) -> StrongLevelSettings) -> Unit,
    onToggleSymbol: (StrongLevelSymbol) -> Unit,
) {
    val colors = FoxTheme.colors
    if (def == null) {
        Line("Strong Level runs on XAUUSD and EURUSD.", colors.textMuted)
        return
    }
    if (!settings.enabled) {
        ActionLine("The indicator is switched off.", "Turn on") { onUpdateSettings { it.copy(enabled = true) } }
        return
    }
    if (state == null) return
    if (!state.analysisReady) {
        if (!state.historyLoading) {
            Line("Needs 15+ days of real M1 history. No signals yet.", colors.bearishText)
            state.historyError?.let { Line(it, colors.bearishText) }
        }
    } else {
        SignalLine(symbol, state, livePrice)
        // The nearest armed level: where the next signal can come from.
        val ref = livePrice ?: state.lastPrice
        state.levels.filter { it.isArmed }
            .minByOrNull { l -> ref?.let { abs(l.price - it) } ?: 0.0 }
            ?.let { Line(StrongLevelFormat.level(symbol, it), colors.textPrimary) }
        val lastOk = state.signals.lastOrNull { it.status == SignalStatus.OK }
        state.signals.lastOrNull { it.status != SignalStatus.OK }
            ?.takeIf { lastOk == null || it.timeUtcMs > lastOk.timeUtcMs }
            ?.let { s ->
                Line("Skipped ${StrongLevelFormat.time(s.timeUtcMs)} ${s.side.label} · ${s.status.name}", colors.textMuted)
            }
    }
    state.historyError?.takeIf { state.analysisReady }?.let { Line(it, colors.bearishText) }
    if (def !in settings.symbols) {
        ActionLine("Alerts off for ${def.label}", "Turn on") { onToggleSymbol(def) }
    }
}

@Composable
private fun SignalLine(symbol: String, state: StrongLevelViewState, livePrice: Double?) {
    val colors = FoxTheme.colors
    val open = state.openSignal?.takeIf { it.exitReason == null }
    val signal = open ?: state.signals.lastOrNull { it.status == SignalStatus.OK }
    if (signal == null) {
        Line("No signal yet · waiting for a level touch.", colors.textSecondary)
        return
    }
    val sideColor = if (signal.side == SignalSide.BUY) colors.bullishText else colors.bearishText
    val p = { v: Double -> StrongLevelFormat.price(symbol, v) }
    // Short: entry, SL and TP are on the chart as tags; the details list them all.
    val text = if (open != null) {
        val r = StrongLevelController.liveResultR(open, livePrice ?: state.lastPrice)
        "${open.side.label} OPEN ${p(open.entry)}" + (r?.let { " · " + StrongLevelFormat.r(it) } ?: "")
    } else {
        val outcome = signal.exitReason?.name ?: "WAITING"
        val r = signal.rGross?.let { " " + StrongLevelFormat.r(it) } ?: ""
        "Last ${signal.side.label} ${StrongLevelFormat.time(signal.timeUtcMs)} · $outcome$r" +
            if (signal.late) " · LATE" else ""
    }
    Line(text, sideColor, bold = true)
}

@Composable
private fun Details(symbol: String, state: StrongLevelViewState, settings: StrongLevelSettings, livePrice: Double?) {
    TradeResults(symbol, settings.visibleTrades(state))
    SignalCard(symbol, state, livePrice)
    SkippedSignals(state.signals)
    StatusRows(symbol, state)
    LotSizeHelper(symbol = symbol, lastSignal = state.signals.lastOrNull { it.status == SignalStatus.OK })
}

@Composable
private fun SignalCard(symbol: String, state: StrongLevelViewState, livePrice: Double?) {
    val colors = FoxTheme.colors
    val signal = state.openSignal ?: state.signals.lastOrNull { it.status == SignalStatus.OK } ?: return
    val p = { v: Double -> StrongLevelFormat.price(symbol, v) }
    val tz = ZoneId.systemDefault()
    val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(tz).format(Instant.ofEpochMilli(signal.timeUtcMs))
    val liveR = StrongLevelController.liveResultR(signal, livePrice ?: state.lastPrice)
    Section("Signal") {
        Line(
            "${signal.symbol} · ${signal.side.name} · " +
                if (state.openSignal != null && signal.exitReason == null) "OPEN" else signal.exitReason?.name ?: "WAITING",
            if (signal.side == SignalSide.BUY) colors.bullishText else colors.bearishText,
            bold = true,
        )
        Line("Time: $time (${tz.id})", colors.textSecondary)
        Line(
            "Entry ${p(signal.entry)} · SL ${p(signal.sl)} · TP ${p(signal.tp)} · " +
                "R:R ${String.format(Locale.US, "%.2f", signal.rewardRisk)}",
            colors.textSecondary,
        )
        Line(
            "ATR ${p(signal.atr)} · level ${signal.source.label} ${p(signal.level)} · POI distance " +
                (signal.poiDistanceAtr?.let { String.format(Locale.US, "%.2f ATR", it) } ?: "none"),
            colors.textSecondary,
        )
        Line(
            "Status ${signal.status.name}" + (if (signal.late) " · LATE" else "") + " · result " +
                (signal.rGross?.let { StrongLevelFormat.r(it) } ?: liveR?.let { StrongLevelFormat.r(it) } ?: "—"),
            colors.textSecondary,
        )
        state.priceBasis?.let { Line("Price basis: ${it.label}", colors.textMuted) }
    }
}

@Composable
private fun SkippedSignals(signals: List<StrongLevelSignal>) {
    val colors = FoxTheme.colors
    val skipped = signals.filter { it.status != SignalStatus.OK }.takeLast(6)
    if (skipped.isEmpty()) return
    Section("Skipped signals (grey dots on the chart)") {
        skipped.forEach { s ->
            Line(
                "${StrongLevelFormat.time(s.timeUtcMs)} ${s.side.name} ${StrongLevelFormat.price(s.symbol, s.entry)} · " +
                    StrongLevelFormat.skipReason(s),
                colors.textMuted,
            )
        }
    }
}

@Composable
private fun StatusRows(symbol: String, state: StrongLevelViewState) {
    val colors = FoxTheme.colors
    val rows = buildList {
        add(state.symbol + if (state.weakerEvidence) " · weaker evidence" else "")
        when (val c = state.coverage) {
            is HistoryCoverage.Partial -> add("Partial history: older levels missing (${oneDecimal(c.days)} days)")
            is HistoryCoverage.Full -> add("History ${oneDecimal(c.days)} days of M1")
            is HistoryCoverage.Insufficient -> add("INSUFFICIENT_DATA (${oneDecimal(c.days)} days)")
        }
        if (state.scanCandles > 0) add("Chart analysis: ${scanText(state)}")
        when (state.feedState) {
            is FeedState.Stale -> add("STALE · feed older than 3 minutes · new alerts stopped")
            is FeedState.UnknownBrokerOffset -> add("Unknown broker time offset · signals blocked")
            is FeedState.Live -> add("Feed live")
        }
        state.priceBasis?.let { add(it.label) }
        if (state.currentAtr.isFinite()) add("M15 ATR ${StrongLevelFormat.price(symbol, state.currentAtr)}")
    }
    Section("Status") { rows.forEach { Line(it, colors.textSecondary) } }
}

@Composable
private fun LotSizeHelper(symbol: String, lastSignal: StrongLevelSignal?) {
    val colors = FoxTheme.colors
    var balance by remember { mutableStateOf("10000") }
    var riskPercent by remember { mutableStateOf("0.5") }
    var entry by remember { mutableStateOf("") }
    var stop by remember { mutableStateOf("") }
    var resultText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lastSignal) {
        if (lastSignal != null) {
            // Full precision: a rounded EURUSD stop (1.08 / 1.08) would leave no stop distance.
            entry = StrongLevelFormat.price(symbol, lastSignal.entry)
            stop = StrongLevelFormat.price(symbol, lastSignal.sl)
        }
    }
    Section("Lot size · risk default 0.5%, maximum 1%") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(balance, { balance = it }, label = { Text("Balance") }, modifier = Modifier.weight(1f), singleLine = true)
            OutlinedTextField(riskPercent, { riskPercent = it }, label = { Text("Risk %") }, modifier = Modifier.weight(1f), singleLine = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(entry, { entry = it }, label = { Text("Entry") }, modifier = Modifier.weight(1f), singleLine = true)
            OutlinedTextField(stop, { stop = it }, label = { Text("Stop") }, modifier = Modifier.weight(1f), singleLine = true)
        }
        Button(onClick = {
            val spec = if (symbol.equals("EURUSD", true)) SymbolContractSpec.EURUSD else SymbolContractSpec.XAUUSD
            val r = StrongLevelLotSize.calculate(
                LotSizeRequest(
                    accountBalance = balance.toDoubleOrNull() ?: 0.0,
                    riskPercent = riskPercent.toDoubleOrNull() ?: StrongLevelLotSize.DEFAULT_RISK_PERCENT,
                    entryPrice = entry.toDoubleOrNull() ?: 0.0,
                    stopLossPrice = stop.toDoubleOrNull() ?: 0.0,
                    spec = spec,
                ),
            )
            resultText = if (r.lots <= 0.0) {
                "Enter a balance, entry and stop."
            } else {
                "Lot ${String.format(Locale.US, "%.2f", r.lots)} · risk ${String.format(Locale.US, "%.2f", r.actualRiskAmount)} " +
                    "(${String.format(Locale.US, "%.2f", r.actualRiskPercent)}%)" +
                    (r.warning?.let { "\nWARNING: $it" } ?: "")
            }
        }) { Text("Calculate lot size") }
        resultText?.let { Line(it, if (it.contains("WARNING")) colors.bearishText else colors.textSecondary) }
    }
}

@Composable
private fun InfoText(state: StrongLevelViewState?) {
    val colors = FoxTheme.colors
    Section("Info") {
        Text(
            state?.infoText ?: com.foxtrader.app.domain.usecase.stronglevel.StrongLevelInfo.TEXT,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
        )
        Text(StrongLevelV2.INFO, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        if (state?.weakerEvidence == true) {
            Line("EURUSD is offered with weaker evidence than XAUUSD. V2, LiT, Scalp and M1 were not tested on EURUSD.", colors.bearishText)
        }
    }
}

@Composable
private fun SettingsSection(
    settings: StrongLevelSettings,
    onUpdate: ((StrongLevelSettings) -> StrongLevelSettings) -> Unit,
    onToggleSymbol: (StrongLevelSymbol) -> Unit,
) {
    val colors = FoxTheme.colors
    val cfg = StrongLevelConfig.STRATEGY_DEFAULTS
    Section("Settings") {
        SettingSwitch("Indicator on", settings.enabled) { onUpdate { s -> s.copy(enabled = it) } }
        Line("Alerts for", colors.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StrongLevelSymbol.entries.forEach { sym ->
                FilterChip(
                    selected = sym in settings.symbols,
                    onClick = { onToggleSymbol(sym) },
                    label = { Text(sym.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        SettingSwitch("Prepare notification", settings.prepareNotifications) { onUpdate { s -> s.copy(prepareNotifications = it) } }
        SettingSwitch("Signal notification", settings.signalNotifications) { onUpdate { s -> s.copy(signalNotifications = it) } }
        SettingSwitch("Closed notification", settings.closedNotifications) { onUpdate { s -> s.copy(closedNotifications = it) } }
        SettingSwitch("Show levels", settings.overlayLevels) { onUpdate { s -> s.copy(overlayLevels = it) } }
        SettingSwitch("Show fresh POI zones", settings.overlayPois) { onUpdate { s -> s.copy(overlayPois = it) } }
        SettingSwitch("Show V2 and LiT trades (no alerts)", settings.overlayV2) { onUpdate { s -> s.copy(overlayV2 = it) } }
        SettingSwitch("Show Scalp trades (no alerts)", settings.overlayScalp) { onUpdate { s -> s.copy(overlayScalp = it) } }
        SettingSwitch("Show M1 trades (no alerts)", settings.overlayM1) { onUpdate { s -> s.copy(overlayM1 = it) } }
        SettingSwitch("Show V1 signals", settings.overlaySignals) { onUpdate { s -> s.copy(overlaySignals = it) } }
        Line("Strategy parameters (read-only)", colors.textSecondary)
        Text(
            "ATR ${cfg.atrPeriod} (Wilder, M15) · daily pivot ${cfg.dailyPivotBars} bars/side · H4 pivot ${cfg.h4PivotBars} bars/side · " +
                "level life D1 ${cfg.dailyExpiryMinutes / 1440} days / H4 ${cfg.h4ExpiryMinutes / 1440} days · arming ${cfg.armAtr} ATR · " +
                "SL ${cfg.slAtr} ATR · TP ${cfg.slAtr * cfg.rr} ATR (R:R ${cfg.rr}) · max hold ${cfg.maxHoldMinutes / 60} h · " +
                "clear distance ${cfg.clearAtr} ATR · no new entries 20:30–23:29 UTC · min day bars ${cfg.minDayBars}",
            style = MaterialTheme.typography.labelSmall,
            color = colors.textMuted,
        )
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = FoxTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
        content()
    }
}

@Composable
internal fun Line(text: String, color: Color, bold: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        color = color,
    )
}

@Composable
internal fun ActionLine(text: String, action: String, onClick: () -> Unit) {
    val colors = FoxTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = colors.textSecondary,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            action,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = colors.accent,
            modifier = Modifier
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
internal fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun scanText(state: StrongLevelViewState): String {
    val tf = if (state.scanBarMinutes == 60) "H1" else "M${state.scanBarMinutes}"
    return "${state.scanCandles} $tf candles"
}

/** "M15 ▲ · H1 ▲ · H4 ▼": the trend each strategy filters on. */
@Composable
private fun TrendLine(trends: List<StrongLevelTrend>) {
    if (trends.isEmpty()) return
    val colors = FoxTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        trends.forEach { t ->
            val (arrow, color) = when {
                t.direction > 0 -> "▲" to colors.bullishText
                t.direction < 0 -> "▼" to colors.bearishText
                else -> "–" to colors.textMuted
            }
            Line("${t.timeframe.name} $arrow", color)
        }
    }
}

/** Won, lost, win rate and total R of each strategy that has a closed trade. */
@Composable
private fun StrategyScores(trades: List<StrongLevelSignal>) {
    val colors = FoxTheme.colors
    StrongLevelStrategy.entries.forEach { strategy ->
        val stats = StrongLevelTradeStats.of(trades.filter { it.strategy == strategy })
        if (stats.closed == 0) return@forEach
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                strategy.label,
                style = MaterialTheme.typography.labelSmall,
                color = colors.textSecondary,
                modifier = Modifier.width(36.dp),
            )
            Line("✓ ${stats.wins}", colors.bullishText)
            Line("✗ ${stats.closed - stats.wins}", colors.bearishText)
            Line(String.format(Locale.US, "%.0f%% · ", stats.winPercent) + StrongLevelFormat.r(stats.netR), colors.textSecondary)
        }
    }
}

private enum class ResultFilter(val label: String) { ALL("All"), WON("Won"), LOST("Lost") }

/** The score of each strategy and the newest closed trades, won and lost. */
@Composable
private fun TradeResults(symbol: String, trades: List<StrongLevelSignal>) {
    val colors = FoxTheme.colors
    var filter by rememberSaveable { mutableStateOf(ResultFilter.ALL) }
    val closed = trades.filter { it.rGross != null }.sortedByDescending { it.timeUtcMs }
    if (closed.isEmpty()) return
    val shown = closed.filter {
        when (filter) {
            ResultFilter.ALL -> true
            ResultFilter.WON -> it.isWin
            ResultFilter.LOST -> !it.isWin
        }
    }
    Section("Trade results") {
        StrategyScores(trades)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ResultFilter.entries.forEach { f ->
                FilterChip(
                    selected = f == filter,
                    onClick = { filter = f },
                    label = { Text(f.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        shown.take(MAX_RESULT_ROWS).forEach { t ->
            Line(
                "${if (t.isWin) "✓" else "✗"} ${StrongLevelFormat.time(t.timeUtcMs)} ${t.strategy.label} ${t.side.label} " +
                    "${StrongLevelFormat.price(symbol, t.entry)} ${StrongLevelFormat.r(t.rGross ?: 0.0)}",
                if (t.isWin) colors.bullishText else colors.bearishText,
            )
        }
        if (shown.size > MAX_RESULT_ROWS) Line("Newest $MAX_RESULT_ROWS of ${shown.size}", colors.textMuted)
        Line("Gross result, before spread and costs. Hollow arrows were found on chart candles, not on M1.", colors.textMuted)
    }
}

private const val MAX_RESULT_ROWS = 30

private fun oneDecimal(v: Double): String = String.format(Locale.US, "%.1f", v)
