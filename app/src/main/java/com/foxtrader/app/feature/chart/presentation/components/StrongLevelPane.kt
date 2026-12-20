package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.foxtrader.app.domain.usecase.stronglevel.FeedState
import com.foxtrader.app.domain.usecase.stronglevel.HistoryCoverage
import com.foxtrader.app.domain.usecase.stronglevel.LevelState
import com.foxtrader.app.domain.usecase.stronglevel.LotSizeRequest
import com.foxtrader.app.domain.usecase.stronglevel.PoiType
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelConfig
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelController
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLotSize
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelPoi
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import com.foxtrader.app.domain.usecase.stronglevel.SymbolContractSpec
import com.foxtrader.app.feature.chart.presentation.ChartDimens
import com.foxtrader.app.feature.stronglevel.presentation.StrongLevelViewModel
import com.foxtrader.app.ui.theme.FoxTheme
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Chart study pane for "Strong Level Breakout + POI".
 *
 * Shows the overlay preview (levels, fresh POI zones, signals, skipped marks),
 * the signal card, the lot-size helper, the unsoftened info panel and the
 * indicator settings. Signals only: nothing here can place or change an order.
 */
@Composable
fun StrongLevelPane(
    symbol: String,
    modifier: Modifier = Modifier,
    viewModel: StrongLevelViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    LaunchedEffect(symbol) { viewModel.load(symbol) }
    LaunchedEffect(symbol) {
        while (true) {
            delay(30_000)
            viewModel.tick(symbol)
        }
    }
    val colors = FoxTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = ChartDimens.paneMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Strong Level Breakout + POI · $symbol",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
        )
        StatusBadges(state)
        if (!state.supportedSymbol) {
            Text(
                "$symbol is not supported. Strong Level is enabled only for XAUUSD and EURUSD.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.bearishText,
            )
            return@Column
        }
        if (!settings.enabled) {
            Text("Indicator is off in settings.", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            return@Column
        }
        val currentSymbol = StrongLevelSymbol.fromSymbol(state.symbol)
        if (currentSymbol != null && !state.enabled) {
            Text(
                "${state.symbol} is not enabled for Strong Level yet. Enable it to draw levels and signals on the chart and allow alerts.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.bearishText,
            )
            Button(onClick = { viewModel.toggleSymbol(currentSymbol) }) {
                Text("Enable Strong Level for ${currentSymbol.label}")
            }
        }
        if (state.insufficientData) {
            if (state.historyLoading) {
                val days = (state.coverage as? HistoryCoverage.Insufficient)?.days ?: 0.0
                Text(
                    if (days > 0.0) {
                        "Loading M1 history (up to 75 days)… ${"%.1f".format(Locale.US, days)} days so far."
                    } else {
                        "Loading M1 history (up to 75 days)…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            } else {
                Text(
                    "INSUFFICIENT_DATA · need at least 15 days of real M1 history. No signals.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.bearishText,
                )
                state.historyError?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = colors.bearishText)
                }
            }
            InfoPanel(state)
            StrongLevelSettingsSection(
                settings = settings,
                onUpdate = viewModel::updateSettings,
                onToggleSymbol = viewModel::toggleSymbol,
            )
            return@Column
        }
        StrongLevelOverlayCanvas(state = state, settings = settings)
        Text(
            "Preview overlay. Levels D1/H4 (dashed = armed), fresh POI zones, BUY/SELL arrows at entry, grey dots = skipped.",
            style = MaterialTheme.typography.labelSmall,
            color = colors.textMuted,
        )
        SignalCard(state = state, priceBasisLabel = state.priceBasis?.label)
        SkippedSignals(state.signals)
        LotSizeHelper(symbol = symbol, lastSignal = state.signals.lastOrNull { it.status == SignalStatus.OK })
        InfoPanel(state)
        StrongLevelSettingsSection(
            settings = settings,
            onUpdate = viewModel::updateSettings,
            onToggleSymbol = viewModel::toggleSymbol,
        )
    }
}

@Composable
private fun StatusBadges(state: StrongLevelViewState) {
    val colors = FoxTheme.colors
    val rows = buildList {
        add(state.symbol + if (state.weakerEvidence) " · weaker evidence" else "")
        when (val c = state.coverage) {
            is HistoryCoverage.Partial -> add("partial history: older levels missing (${"%.1f".format(c.days)} days)")
            is HistoryCoverage.Full -> add("history ${"%.1f".format(c.days)} days")
            is HistoryCoverage.Insufficient -> add("INSUFFICIENT_DATA (${"%.1f".format(c.days)} days)")
        }
        when (state.feedState) {
            is FeedState.Stale -> add("STALE · feed older than 3 minutes · new alerts stopped")
            is FeedState.UnknownBrokerOffset -> add("Unknown broker time offset · signals blocked · set the offset")
            is FeedState.Live -> add("feed live")
        }
        state.priceBasis?.let { add(it.label) }
        if (state.historyLoading) add("loading M1 history (up to 75 days)…")
        if (state.currentAtr.isFinite()) add("M15 ATR ${"%.2f".format(state.currentAtr)}")
        state.historyError?.let { add(it) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEach { line ->
            Text(line, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
        }
    }
}

@Composable
private fun StrongLevelOverlayCanvas(state: StrongLevelViewState, settings: StrongLevelSettings) {
    val colors = FoxTheme.colors
    val activeLevels = if (settings.overlayLevels) {
        state.levels.filter { it.state == LevelState.ACTIVE || it.isArmed }
    } else {
        emptyList()
    }
    val zones = if (settings.overlayPois) state.pois.filter { it.freshAtEnd }.takeLast(20) else emptyList()
    val signals = if (settings.overlaySignals) state.signals.takeLast(40) else emptyList()
    val refPrice = signals.lastOrNull { it.status == SignalStatus.OK }?.entry
        ?: zones.lastOrNull()?.let { (it.low + it.high) / 2.0 }
        ?: state.lastPrice?.takeIf { it.isFinite() }
        ?: activeLevels.lastOrNull()?.price
    val atr = state.currentAtr.takeIf { it.isFinite() && it > 0.0 }
    val levels = if (refPrice != null && atr != null) {
        activeLevels.filter { abs(it.price - refPrice) <= 12.0 * atr }.ifEmpty { activeLevels.takeLast(12) }
    } else {
        activeLevels.takeLast(20)
    }
    val allPrices = buildList {
        levels.forEach { add(it.price) }
        zones.forEach {
            add(it.low)
            add(it.high)
        }
        signals.forEach {
            add(it.entry)
            add(it.sl)
            add(it.tp)
        }
    }
    var selectedSkip by remember { mutableStateOf<StrongLevelSignal?>(null) }
    if (allPrices.isEmpty()) {
        Text("No levels yet. Waiting for confirmed pivots.", style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        return
    }
    val minP = allPrices.min()
    val maxP = allPrices.max()
    val span = (maxP - minP).takeIf { it > 0.0 } ?: 1.0
    val times = buildList {
        levels.forEach { add(it.activeFromUtcMs) }
        zones.forEach { add(it.activeFromUtcMs) }
        signals.forEach { add(it.timeUtcMs) }
    }
    val rawMinT = times.minOrNull() ?: 0L
    val maxT = (times.maxOrNull() ?: 1L).coerceAtLeast(rawMinT + 60_000L)
    // Focus the preview on the recent two weeks so old levels do not squeeze signals.
    val minT = maxOf(rawMinT, maxT - 14L * 24L * 60L * 60L * 1000L)
    val spanT = (maxT - minT).toFloat().coerceAtLeast(1f)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp)
            .background(colors.surfaceStrong, RoundedCornerShape(8.dp))
            .border(1.dp, colors.borderStrong, RoundedCornerShape(8.dp))
            .pointerInput(signals, minP, maxP, minT, maxT) {
                detectTapGestures { tap ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)

                    fun yOf(price: Double): Float =
                        h * (1f - ((price - minP) / span).toFloat().coerceIn(0f, 1f))

                    fun xOf(t: Long): Float =
                        w * (((t - minT).toFloat() / spanT).coerceIn(0f, 1f))
                    val hit = signals.filter { it.status != SignalStatus.OK }
                        .map { s ->
                            s to kotlin.math.hypot(
                                (xOf(s.timeUtcMs) - tap.x).toDouble(),
                                (yOf(s.entry) - tap.y).toDouble(),
                            )
                        }
                        .filter { it.second <= 24.dp.toPx() }
                        .minByOrNull { it.second }
                        ?.first
                    selectedSkip = hit ?: selectedSkip
                }
            },
    ) {
        fun y(price: Double): Float = size.height * (1f - ((price - minP) / span).toFloat().coerceIn(0f, 1f))

        fun x(timeMs: Long): Float = size.width * (((timeMs - minT).toFloat() / spanT).coerceIn(0f, 1f))
        // POI zones
        for (z in zones) {
            val left = x(z.activeFromUtcMs).coerceAtMost(size.width * 0.05f)
            val right = size.width
            val top = y(z.high)
            val bottom = y(z.low)
            val color = if (z.type == PoiType.DEMAND) colors.bullish else colors.bearish
            drawRect(color = color.copy(alpha = 0.12f), topLeft = Offset(left, top), size = Size((right - left).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)))
            drawRect(color = color.copy(alpha = 0.55f), topLeft = Offset(left, top), size = Size((right - left).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)), style = Stroke(width = 1f))
        }
        // Levels D1/H4
        for (l in levels) {
            val yy = y(l.price)
            val color = if (l.source.name == "D1") colors.accent else colors.textSecondary
            val armed = l.isArmed
            if (armed) {
                var xx = 0f
                while (xx < size.width) {
                    drawLine(color = color, start = Offset(xx, yy), end = Offset((xx + 12f).coerceAtMost(size.width), yy), strokeWidth = 3f)
                    xx += 22f
                }
            } else {
                drawLine(color = color.copy(alpha = 0.8f), start = Offset(0f, yy), end = Offset(size.width, yy), strokeWidth = 1.5f)
            }
        }
        // Signal markers: arrow at entry, entry/SL/TP lines + outcome mark
        for (s in signals) {
            val cx = x(s.timeUtcMs)
            val cy = y(s.entry)
            val color = if (s.side == SignalSide.BUY) colors.bullish else colors.bearish
            if (s.status != SignalStatus.OK) {
                drawCircle(color = Color.Gray, radius = 3f, center = Offset(cx, cy))
                continue
            }
            val path = Path()
            if (s.side == SignalSide.BUY) {
                path.moveTo(cx, cy - 10f)
                path.lineTo(cx - 6f, cy + 4f)
                path.lineTo(cx + 6f, cy + 4f)
            } else {
                path.moveTo(cx, cy + 10f)
                path.lineTo(cx - 6f, cy - 4f)
                path.lineTo(cx + 6f, cy - 4f)
            }
            path.close()
            drawPath(path, color)
            // A closed trade's lines stop at its exit; only an open trade runs to the edge.
            val endX = s.exitTimeUtcMs?.let { x(it).coerceAtLeast(cx) } ?: size.width
            drawLine(color.copy(alpha = 0.7f), Offset(cx, cy), Offset(endX, cy), 1f)
            drawLine(colors.bearish.copy(alpha = 0.45f), Offset(cx, y(s.sl)), Offset(endX, y(s.sl)), 1f)
            drawLine(colors.bullish.copy(alpha = 0.45f), Offset(cx, y(s.tp)), Offset(endX, y(s.tp)), 1f)
            val outcome = s.exitReason?.name
            if (outcome != null) {
                val ox = endX
                val oy = y(s.exitPrice ?: s.entry)
                val oc = if (outcome == "TP") {
                    colors.bullish
                } else if (outcome == "SL") {
                    colors.bearish
                } else {
                    colors.textSecondary
                }
                drawCircle(color = oc, radius = 4f, center = Offset(ox, oy))
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        levels.filter { it.isArmed }.takeLast(3).forEach { l ->
            Text("ARMED ${l.label} ${"%.2f".format(Locale.US, l.price)}", style = MaterialTheme.typography.labelSmall, color = colors.accent)
        }
        zones.takeLast(2).forEach { z ->
            Text("${z.timeframe.label} ${z.type.name}", style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
        }
    }
    selectedSkip?.let { s ->
        Text(
            "Tap: ${fmtTime(s.timeUtcMs)} ${s.side.name} ${fmt(s.entry)} · ${skipReason(s)}",
            style = MaterialTheme.typography.labelSmall,
            color = colors.textPrimary,
        )
    }
    Text(
        "Tap a grey dot to see why that signal was skipped.",
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
    )
}

@Composable
private fun SignalCard(state: StrongLevelViewState, priceBasisLabel: String?) {
    val colors = FoxTheme.colors
    val signal = state.openSignal ?: state.signals.lastOrNull { it.status == SignalStatus.OK }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceStrong, RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("Signal card", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
        if (signal == null) {
            Text("No signals yet. Only OK signals trigger alerts.", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        } else {
            val tz = ZoneId.systemDefault()
            val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(tz).format(Instant.ofEpochMilli(signal.timeUtcMs))
            val liveR = StrongLevelController.liveResultR(signal, state.lastPrice)
            Text(
                "${signal.symbol} · ${signal.side.name} · ${if (state.openSignal != null) "OPEN" else signal.exitReason?.name ?: "WAITING"}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = if (signal.side == SignalSide.BUY) colors.bullishText else colors.bearishText,
            )
            Text("Time: $time (${tz.id})", style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
            Text(
                "Entry ${fmt(signal.entry)} · SL ${fmt(signal.sl)} · TP ${fmt(signal.tp)} · R:R ${"%.2f".format(signal.rewardRisk)}",
                style = MaterialTheme.typography.labelSmall, color = colors.textSecondary,
            )
            Text(
                "ATR ${fmt(signal.atr)} · level ${signal.source.label} ${fmt(signal.level)} · POI distance ${signal.poiDistanceAtr?.let { "%.2f ATR".format(it) } ?: "none"}",
                style = MaterialTheme.typography.labelSmall, color = colors.textSecondary,
            )
            Text(
                "Status ${signal.status.name}" + (if (signal.late) " · LATE" else "") +
                    " · result ${signal.rGross?.let { String.format(Locale.US, "%+.2fR", it) } ?: liveR?.let { String.format(Locale.US, "%+.2fR", it) } ?: "—"}",
                style = MaterialTheme.typography.labelSmall, color = colors.textSecondary,
            )
            priceBasisLabel?.let { Text("Price basis: $it", style = MaterialTheme.typography.labelSmall, color = colors.textMuted) }
        }
    }
}

@Composable
private fun SkippedSignals(signals: List<StrongLevelSignal>) {
    val colors = FoxTheme.colors
    val skipped = signals.filter { it.status != SignalStatus.OK }.takeLast(6)
    if (skipped.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Skipped signals (tap a grey marker / row for the reason)", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
        skipped.forEach { s ->
            Text(
                "${fmtTime(s.timeUtcMs)} ${s.side.name} ${fmt(s.entry)} · ${skipReason(s)}",
                style = MaterialTheme.typography.labelSmall,
                color = colors.textMuted,
            )
        }
    }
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
            entry = fmtPlain(lastSignal.entry)
            stop = fmtPlain(lastSignal.sl)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceStrong, RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Lot-size helper · $symbol (risk default 0.5%, maximum 1%)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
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
                )
            )
            resultText = if (r.lots <= 0.0) {
                "Enter a balance, entry and stop."
            } else {
                "Lot ${fmtPlain(r.lots)} · risk ${"%.2f".format(r.actualRiskAmount)} (${"%.2f".format(r.actualRiskPercent)}%)" +
                    (r.warning?.let { "\nWARNING: $it" } ?: "")
            }
        }) { Text("Calculate lot size") }
        resultText?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = if (it.contains("WARNING")) colors.bearishText else colors.textSecondary) }
    }
}

@Composable
private fun InfoPanel(state: StrongLevelViewState) {
    val colors = FoxTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.borderStrong, RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("Info", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
        Text(state.infoText, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        if (state.weakerEvidence) {
            Text("EURUSD is offered with weaker evidence than XAUUSD.", style = MaterialTheme.typography.labelSmall, color = colors.bearishText)
        }
    }
}

@Composable
private fun StrongLevelSettingsSection(
    settings: StrongLevelSettings,
    onUpdate: ((StrongLevelSettings) -> StrongLevelSettings) -> Unit,
    onToggleSymbol: (StrongLevelSymbol) -> Unit,
) {
    val colors = FoxTheme.colors
    val cfg = StrongLevelConfig.STRATEGY_DEFAULTS
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Strong Level settings", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
        SettingSwitch("Indicator on", settings.enabled) { onUpdate { s -> s.copy(enabled = it) } }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StrongLevelSymbol.entries.forEach { sym ->
                FilterChip(
                    selected = sym in settings.symbols,
                    onClick = { onToggleSymbol(sym) },
                    label = { Text(sym.label + (sym.evidenceNote?.let { " · $it" } ?: "")) },
                )
            }
        }
        SettingSwitch("Prepare notification", settings.prepareNotifications) { onUpdate { s -> s.copy(prepareNotifications = it) } }
        SettingSwitch("Signal notification", settings.signalNotifications) { onUpdate { s -> s.copy(signalNotifications = it) } }
        SettingSwitch("Closed notification", settings.closedNotifications) { onUpdate { s -> s.copy(closedNotifications = it) } }
        SettingSwitch("Overlay: levels", settings.overlayLevels) { onUpdate { s -> s.copy(overlayLevels = it) } }
        SettingSwitch("Overlay: fresh POI zones", settings.overlayPois) { onUpdate { s -> s.copy(overlayPois = it) } }
        SettingSwitch("Overlay: signals", settings.overlaySignals) { onUpdate { s -> s.copy(overlaySignals = it) } }
        Text("Strategy parameters (read-only)", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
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
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun skipReason(s: StrongLevelSignal): String = when (s.status) {
    SignalStatus.BLACKOUT -> "BLACKOUT · no new entries 20:30–23:29 UTC"
    SignalStatus.OPPOSING_POI -> "OPPOSING_POI · opposing fresh POI " + (s.poiDistanceAtr?.let { "%.2f ATR".format(it) } ?: "") + " ahead (≤ 3 ATR)"
    SignalStatus.CONCURRENT -> "CONCURRENT · an earlier accepted signal was still open"
    SignalStatus.OK -> "OK"
}

private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)

private fun fmtPlain(v: Double): String = String.format(Locale.US, "%.2f", v)

private fun fmtTime(ms: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

@Suppress("unused")
private fun poiLabel(z: StrongLevelPoi): String = "${z.timeframe.label} ${z.type.name}"
