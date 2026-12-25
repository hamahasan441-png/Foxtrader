package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.foxtrader.app.domain.model.MarketDataStateClassifier
import com.foxtrader.app.domain.model.MarketDataState
import com.foxtrader.app.domain.usecase.deepnumerology.ConfirmationRule
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyAnalysis
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologySettings
import com.foxtrader.app.domain.usecase.deepnumerology.EngineReadiness
import com.foxtrader.app.domain.usecase.deepnumerology.ForecastStats
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyDisplayMode
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyEngine
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologySignal
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologySpec
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyStats
import com.foxtrader.app.domain.usecase.deepnumerology.PerformanceStats
import com.foxtrader.app.domain.usecase.deepnumerology.RecordKind
import com.foxtrader.app.domain.usecase.deepnumerology.SignalDirection
import com.foxtrader.app.domain.usecase.deepnumerology.SignalFilter
import com.foxtrader.app.domain.usecase.deepnumerology.SignalOutcome
import com.foxtrader.app.domain.usecase.deepnumerology.ZoneRole
import com.foxtrader.app.feature.chart.presentation.components.layers.DnAmber
import com.foxtrader.app.feature.chart.presentation.components.layers.DnViolet
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import com.foxtrader.app.feature.deepnumerology.presentation.DeepNumerologyState
import com.foxtrader.app.ui.theme.FoxTheme
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Deep Numerology panel inside the main price chart. The compact card shows what
 * is watched now, the open signal and the real win rate computed from stored
 * records. Tap the title for modes, filters, forecast calibration, the 20-engine
 * status, the research log and settings. Signals only: nothing here places an
 * order or sends an alert.
 *
 * @param state the indicator state for [symbol] and the chart timeframe, or null while it still holds another.
 */
@Composable
fun DeepNumerologyChartPanel(
    symbol: String,
    state: DeepNumerologyState?,
    settings: DeepNumerologySettings,
    livePrice: Double?,
    onUpdateSettings: ((DeepNumerologySettings) -> DeepNumerologySettings) -> Unit,
    onRunResearch: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FoxTheme.colors
    val cfg = remember(settings) { settings.sanitized() }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val analysis = state?.analysis
    val price = livePrice?.takeIf { it.isFinite() && it > 0.0 }

    var outcome by rememberSaveable { mutableStateOf(OutcomeGroup.ALL) }
    var side by rememberSaveable { mutableStateOf(SideFilter.ALL) }
    var kind by rememberSaveable { mutableStateOf(KindFilter.ALL) }
    var horizon by rememberSaveable { mutableStateOf(HorizonFilter.ALL) }
    val filter = remember(side, kind, horizon) {
        SignalFilter(direction = side.direction, recordKind = kind.kind, minHorizon = horizon.min, maxHorizon = horizon.max)
    }
    val filtered = remember(analysis, outcome, filter) {
        analysis?.signals.orEmpty().filter { matchesGroup(it, outcome) && filter.matches(it) }
    }
    val stats = remember(filtered, cfg.minSamplesForValidation, filter) {
        NumerologyStats.performance(filtered, cfg.minSamplesForValidation, filter)
    }
    val split = remember(filtered, cfg.minSamplesForValidation) {
        val bt = NumerologyStats.performance(filtered.filter { it.recordKind == RecordKind.HISTORICAL_BACKTEST }, cfg.minSamplesForValidation)
        val live = NumerologyStats.performance(filtered.filter { it.recordKind == RecordKind.LIVE }, cfg.minSamplesForValidation)
        bt to live
    }
    val forecastStats = remember(analysis, state?.barMs, cfg.minSamplesForValidation) {
        if (analysis == null) ForecastStats() else NumerologyStats.forecasts(
            forecasts = analysis.forecasts,
            signals = analysis.signals,
            barMs = state?.barMs ?: 0L,
            atr = analysis.context.atr,
            minSamples = cfg.minSamplesForValidation,
        )
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.surface.copy(alpha = if (expanded) 0.95f else 0.78f),
        border = BorderStroke(1.dp, DnViolet.copy(alpha = if (expanded) 0.6f else 0.3f)),
        modifier = modifier.widthIn(max = 268.dp).heightIn(max = 420.dp),
    ) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Header(symbol, state, cfg, expanded, onToggle = { expanded = !expanded }, onRemove = onRemove)
            if (state == null) return@Column
            val error = state.source.error
            if (error != null && analysis == null) {
                Line(error, colors.bearishText)
                if (state.source.loading) Line("retrying…", colors.textMuted)
                return@Column
            }
            if (analysis == null) {
                Line(
                    if (state.source.candles == 0) "loading closed ${state.timeframe} candles…" else "scanning ${state.source.candles} candles…",
                    colors.textSecondary,
                )
                return@Column
            }
            if (!state.actionable) {
                Line(
                    "Live signals paused: data is ${state.source.state.label}" +
                        (state.source.error?.let { " · $it" } ?: "") +
                        (if (state.source.lastUpdateMs > 0L) " · last bar ${HighWinFormat.time(state.source.lastUpdateMs)}" else ""),
                    colors.warning,
                )
            }
            Compact(analysis, cfg, state, price, stats)
            if (!expanded) return@Column
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 5.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                DisplaySection(cfg, onUpdateSettings)
                PerformanceSection(cfg, stats, split, outcome, side, kind, horizon, onOutcome = { outcome = it }, onSide = { side = it }, onKind = { kind = it }, onHorizon = { horizon = it })
                ForecastSection(analysis, forecastStats, state.barMs)
                CycleSection(analysis)
                ZonesSection(analysis)
                SignalListSection(filtered)
                EnginesSection(analysis)
                ResearchSection(cfg, state, onUpdateSettings, onRunResearch)
                SettingsSection(cfg, price, onUpdateSettings)
                InfoSection(analysis, cfg)
            }
        }
    }
}

// ---- Compact card ----

@Composable
private fun Compact(
    analysis: DeepNumerologyAnalysis,
    cfg: DeepNumerologySettings,
    state: DeepNumerologyState,
    price: Double?,
    stats: PerformanceStats,
) {
    val colors = FoxTheme.colors
    if (analysis.noSignalReason.isNotBlank()) Line("○ ${analysis.noSignalReason}", colors.textSecondary)
    analysis.watches.filter { it.role != ZoneRole.NEUTRAL }.take(2).forEach { w ->
        val color = when (w.role) {
            ZoneRole.SUPPORT -> colors.bullishText
            ZoneRole.RESISTANCE -> colors.bearishText
            ZoneRole.NEUTRAL -> colors.textSecondary
        }
        val confirm = w.confirmAbove?.let { " · BUY if close > ${HighWinFormat.price(it)}" }
            ?: w.confirmBelow?.let { " · SELL if close < ${HighWinFormat.price(it)}" }.orEmpty()
        Line(
            "● ${w.role.label} ${HighWinFormat.price(w.low)}–${HighWinFormat.price(w.high)} · ${w.phase.label} · score ${num(w.score, 0)}${confirm}",
            color,
        )
    }
    val open = analysis.signals.lastOrNull { it.isOpen }
    if (open != null && state.actionable) {
        val live = price?.let { open.liveR(it) }
        val color = if (open.direction == SignalDirection.BUY) colors.bullishText else colors.bearishText
        Line(
            "${open.direction.label} OPEN ${HighWinFormat.price(open.entry)} · SL ${HighWinFormat.price(open.stop)} · TP ${HighWinFormat.price(open.target)}" +
                live?.let { " · ${HighWinFormat.r(it)} live" }.orEmpty() + " · ${open.engines.size} eng · ${open.phaseAtCreation.label}",
            color,
            bold = true,
        )
    } else if (open != null) {
        Line("Open signal hidden: data is not LIVE.", colors.warning)
    } else {
        Line("No open signal right now.", colors.textMuted)
    }
    if (stats.total == 0) {
        Line("No confirmed signal with the active filters.", colors.textMuted)
    } else {
        val wr = stats.winRatePercent
        val ci = if (wr != null && stats.wilsonLowPercent != null && stats.wilsonHighPercent != null) {
            " (95% CI ${pct(stats.wilsonLowPercent)}–${pct(stats.wilsonHighPercent)})"
        } else ""
        Line("✓ ${stats.wins}  ✗ ${stats.losses}  ·  win rate ${pct(wr)}$ci", colors.textPrimary, bold = true)
        Line(
            "gross ${HighWinFormat.r(stats.totalGrossR)} · net ${HighWinFormat.r(stats.totalNetR)} · break-even ${pct(stats.breakEvenWinRatePercent)} · n_eff ${num(stats.effectiveSample, 1)}",
            if (stats.totalNetR >= 0.0) colors.bullishText else colors.bearishText,
        )
        val flag = if (stats.sampleSufficient) "sample ok" else "provisional ${stats.resolved}/${cfg.minSamplesForValidation}"
        Line(
            "binary ${stats.resolved} · $flag · exp +${stats.expiredProfit}/−${stats.expiredLoss}/=${stats.expiredFlat} · void ${stats.voids} · open ${stats.unresolved}",
            if (stats.sampleSufficient) colors.textSecondary else colors.warning,
        )
    }
    if (stats.total > 0 && !stats.costsCovered) {
        Line("Gross only: these records have no trading costs. Enter spread, commission and slippage in Settings.", colors.warning)
    }
}

// ---- Header ----

@Composable
private fun Header(symbol: String, state: DeepNumerologyState?, cfg: DeepNumerologySettings, expanded: Boolean, onToggle: () -> Unit, onRemove: () -> Unit) {
    val colors = FoxTheme.colors
    val analysis = state?.analysis
    val error = state?.source?.error
    val dataState = state?.source?.state
    val ageText = if ((state?.source?.lastUpdateMs ?: 0L) > 0L) " · age ${MarketDataStateClassifier.ageLabel(state?.source?.ageMs ?: 0L)}" else ""
    val dot: Color = when (dataState) {
        MarketDataState.LIVE -> colors.bullish
        MarketDataState.DELAYED -> colors.warning
        MarketDataState.STALE, MarketDataState.ERROR, MarketDataState.OFFLINE -> colors.bearish
        else -> colors.textMuted
    }
    val status: String = when {
        state == null || dataState == null -> "loading…"
        dataState == MarketDataState.CONNECTING -> "connecting…"
        error != null && analysis == null -> "${dataState.label} · no data"
        dataState == MarketDataState.ERROR -> "ERROR$ageText"
        dataState == MarketDataState.LIVE -> "LIVE$ageText · ${analysis?.barsAnalysed ?: state.source.candles} ${state.timeframe} · ${cfg.displayMode.label}"
        dataState == MarketDataState.DELAYED -> "DELAYED$ageText · ${analysis?.barsAnalysed ?: state.source.candles} ${state.timeframe} · ${cfg.displayMode.label}"
        dataState == MarketDataState.CACHED -> "CACHED · not live · ${analysis?.barsAnalysed ?: state.source.candles} ${state.timeframe}"
        dataState == MarketDataState.STALE -> "STALE$ageText · paused"
        else -> "${dataState.label}$ageText"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f, fill = false).clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).background(dot, CircleShape))
            Text("Deep Numerology", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = DnViolet)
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

// ---- Sections ----

@Composable
private fun DisplaySection(cfg: DeepNumerologySettings, onUpdate: ((DeepNumerologySettings) -> DeepNumerologySettings) -> Unit) {
    val colors = FoxTheme.colors
    Section("Display · ${cfg.displayMode.label}") {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            NumerologyDisplayMode.entries.forEach { mode ->
                FilterChip(
                    selected = mode == cfg.displayMode,
                    onClick = { onUpdate { it.copy(displayMode = mode) } },
                    label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
        SettingSwitch("Show signals (arrows, results)", cfg.showSignals) { on -> onUpdate { it.copy(showSignals = on) } }
        SettingSwitch("Show signal history", cfg.showHistory) { on -> onUpdate { it.copy(showHistory = on) } }
        SettingSwitch("Show resonance zones", cfg.showZones) { on -> onUpdate { it.copy(showZones = on) } }
        Line("SMART: validated arrows, active zones and the open trade. PRO: validated history, zones, outcomes and levels. RESEARCH: all candidates, rejected records, score parts, forecasts and cycles.", colors.textMuted)
    }
}

@Composable
private fun PerformanceSection(
    cfg: DeepNumerologySettings,
    stats: com.foxtrader.app.domain.usecase.deepnumerology.PerformanceStats,
    split: Pair<PerformanceStats, PerformanceStats>,
    outcome: OutcomeGroup,
    side: SideFilter,
    kind: KindFilter,
    horizon: HorizonFilter,
    onOutcome: (OutcomeGroup) -> Unit,
    onSide: (SideFilter) -> Unit,
    onKind: (KindFilter) -> Unit,
    onHorizon: (HorizonFilter) -> Unit,
) {
    val colors = FoxTheme.colors
    Section("Real results · win rate = wins / (wins + losses)") {
        FilterRow("Outcome", OutcomeGroup.entries, outcome, { it.label }, onOutcome)
        FilterRow("Side", SideFilter.entries, side, { it.label }, onSide)
        FilterRow("Records", KindFilter.entries, kind, { it.label }, onKind)
        FilterRow("Horizon", HorizonFilter.entries, horizon, { it.label }, onHorizon)
        if (stats.total == 0) {
            Line("No records with these filters.", colors.textMuted)
        } else {
            Line("Win rate ${pct(stats.winRatePercent)} · 95% Wilson ${pct(stats.wilsonLowPercent)}–${pct(stats.wilsonHighPercent)} (${stats.wins}W / ${stats.losses}L)", colors.textPrimary, bold = true)
            Line(
                if (stats.sampleSufficient) "Sample sufficient: ${stats.resolved} binary results (≥ ${cfg.minSamplesForValidation})."
                else "Provisional: ${stats.resolved} of ${cfg.minSamplesForValidation} binary results needed for validation.",
                if (stats.sampleSufficient) colors.bullishText else colors.warning,
            )
            Line(
                "Expectancy ${num(stats.expectancyR, 3)}R (CI ${num(stats.expectancyCiLowR, 3)} to ${num(stats.expectancyCiHighR, 3)}) · profit factor ${num(stats.profitFactor)} · net ${HighWinFormat.r(stats.totalNetR)}",
                if (stats.totalNetR >= 0.0) colors.bullishText else colors.bearishText,
            )
            Line(
                "Gross ${HighWinFormat.r(stats.totalGrossR)} · net ${HighWinFormat.r(stats.totalNetR)} · break-even win rate ${pct(stats.breakEvenWinRatePercent)} · effective n ${num(stats.effectiveSample, 1)} · costs recorded: ${if (stats.costsCovered) "yes" else "no"}",
                colors.textSecondary,
            )
            Line("Worst fall ${HighWinFormat.r(-stats.maxDrawdownR)} · longest losing run ${stats.longestLosingRun} · avg win ${num(stats.averageWinR, 2)}R · avg loss ${num(stats.averageLossR, 2)}R", colors.textSecondary)
            Line("Shown separately and not in win rate: expired +${stats.expiredProfit} / −${stats.expiredLoss} / =${stats.expiredFlat} · void ${stats.voids} · unresolved ${stats.unresolved}", colors.textSecondary)
            val (bt, live) = split
            Line("Backtest: ${bt.total} (win ${pct(bt.winRatePercent)}, n=${bt.resolved}) · Live / demo: ${live.total} (win ${pct(live.winRatePercent)}, n=${live.resolved})", colors.textSecondary)
            Line(stats.denominatorNote, colors.textMuted)
        }
    }
}

@Composable
private fun <T> FilterRow(title: String, values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    val colors = FoxTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            values.forEach { v ->
                FilterChip(
                    selected = v == selected,
                    onClick = { onSelect(v) },
                    label = { Text(label(v), style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
    }
}

@Composable
private fun ForecastSection(analysis: DeepNumerologyAnalysis, fs: ForecastStats, barMs: Long) {
    val colors = FoxTheme.colors
    Section("Forecast accuracy and calibration") {
        if (fs.total == 0) {
            Line("No forecast recorded yet.", colors.textMuted)
        } else {
            Line("${fs.total} recorded · ${fs.resolved} resolved · hit ${fs.interacted} · missed ${fs.missed} · interaction ${pct(fs.interactionRatePercent)}", colors.textPrimary)
            Line("Direction ${pct(fs.directionalAccuracyPercent)} (${fs.directionalCorrect}/${fs.directionalTotal}) · Brier ${num(fs.brierScore, 3)} · calibration error ${num(fs.calibrationError, 3)}", colors.textSecondary)
            Line("Timing error ${num(fs.averageTimingErrorBars)} bars · zone error ${num(fs.averageProjectionErrorAtr)} ATR · non-profit ${pct(fs.falsePositiveRatePercent)}", colors.textSecondary)
            fs.calibrationBins.filter { it.count > 0 }.forEach { b ->
                Line(
                    "${(b.lowPredicted * 100).roundToInt()}–${(b.highPredicted * 100).roundToInt()}%: n=${b.count} · predicted ${pct(b.meanPredicted?.times(100))} · observed ${pct(b.observedRate?.times(100))}",
                    colors.textSecondary,
                )
            }
        }
        val open = analysis.forecasts.filter { !it.resolved }.takeLast(2)
        open.forEach { f ->
            val from = if (barMs > 0) "+${((f.earliestInteractionMs - analysis.toTimeMs) / barMs).coerceAtLeast(1)}" else "?"
            val to = if (barMs > 0) "+${((f.latestInteractionMs - analysis.toTimeMs) / barMs).coerceAtLeast(1)}" else "?"
            val p = f.interactionProbability?.let { "P(hit) ${pct(it * 100)}" } ?: "P not shown (n=${f.supportingSample})"
            Line("▭ ${HighWinFormat.price(f.intervalLow)}–${HighWinFormat.price(f.intervalHigh)} · $p · bars $from…$to · ${f.engines.size} eng", DnViolet)
        }
        Line("A probability is shown only after enough forecasts have resolved; the supporting sample is always named.", colors.textMuted)
    }
}

@Composable
private fun CycleSection(analysis: DeepNumerologyAnalysis) {
    val colors = FoxTheme.colors
    val ctx = analysis.context
    Section("Cycle and phase context") {
        val lines = ArrayList<String>()
        ctx.harmonicPeriodBars?.let { lines += "Harmonic: period ${num(it, 1)} bars · coherence ${num(ctx.harmonicCoherence)} · stability ${num(ctx.harmonicStability)}" }
        ctx.dominantFourierPeriod?.let { lines += "Fourier: dominant ${num(it, 1)} bars · entropy ${num(ctx.spectralEntropy)}" }
        lines += "Wavelet: cross-scale ${num(ctx.waveletCrossScale)}" + if (ctx.waveletTransient) " · transient" else ""
        ctx.hurst?.let { h ->
            lines += "Fractal: Hurst ${num(h)} [${num(ctx.hurstCiLow)}–${num(ctx.hurstCiHigh)}] · R/S ${num(ctx.rsHurst)} · D ${num(ctx.fractalDimension)}"
            if (ctx.multifractalWidth != null || ctx.recurrenceRate != null) {
                lines += "   multifractal width ${num(ctx.multifractalWidth)} · recurrence ${num(ctx.recurrenceRate)}"
            }
        }
        lines += "Phase: cycle lock ${num(ctx.cycleLocking)} · scale lock ${num(ctx.scaleLocking)} · ${if (ctx.phaseAligned) "aligned" else "not aligned"}"
        lines += "ATR(14): ${HighWinFormat.price(ctx.atr)}"
        lines.forEach { Line(it, colors.textSecondary) }
        if (ctx.harmonicPeriodBars == null && ctx.dominantFourierPeriod == null && ctx.hurst == null) {
            Line("No cycle context at this bar.", colors.textMuted)
        }
        val lastBar = analysis.barsAnalysed - 1
        analysis.cycleWindows.forEach { w ->
            Line("◷ ${w.engine.id} ${w.label}: bars +${w.earliestBar - lastBar}…+${w.latestBar - lastBar}", DnAmber)
        }
    }
}

@Composable
private fun ZonesSection(analysis: DeepNumerologyAnalysis) {
    val colors = FoxTheme.colors
    val active = analysis.zones.filter { it.role != ZoneRole.NEUTRAL }.take(3)
    Section("Active resonance zones (score 0–100, not a probability)") {
        if (active.isEmpty()) Line("No resonance zone above the threshold at the last bar.", colors.textMuted)
        active.forEach { z ->
            val color = when (z.role) {
                ZoneRole.SUPPORT -> colors.bullishText
                ZoneRole.RESISTANCE -> colors.bearishText
                ZoneRole.NEUTRAL -> colors.textSecondary
            }
            Line("${z.role.label} ${HighWinFormat.price(z.low)}–${HighWinFormat.price(z.high)} · score ${num(z.score, 1)}", color, bold = true)
            Line("   ${num(z.score, 1)} = 45·conv ${num(z.convergence)} + 25·rel ${num(z.reliability)} + 15·phase ${num(z.phaseAlignment)} + 15·stab ${num(z.stability)}", colors.textSecondary)
            Line("   engines: ${z.engines.joinToString(", ") { "${it.id} ${it.label}" }}", colors.textMuted)
        }
    }
}

@Composable
private fun SignalListSection(signals: List<NumerologySignal>) {
    val colors = FoxTheme.colors
    Section("Confirmed signals · all shown, wins and losses") {
        if (signals.isEmpty()) {
            Line("No signal with these filters yet.", colors.textMuted)
            return@Section
        }
        val sorted = remember(signals) { signals.sortedByDescending { it.confirmationTimeMs } }
        var rows by remember(signals) { mutableStateOf(MAX_ROWS) }
        sorted.take(rows).forEach { s ->
            val r = s.rNet ?: s.rGross
            val rText = when {
                s.rNet != null -> " net ${HighWinFormat.r(s.rNet)}"
                s.rGross != null -> " gross ${HighWinFormat.r(s.rGross)}"
                else -> ""
            }
            val color = when (s.outcome) {
                SignalOutcome.WIN -> colors.bullishText
                SignalOutcome.LOSS -> colors.bearishText
                SignalOutcome.EXPIRED_PROFIT, SignalOutcome.EXPIRED_LOSS, SignalOutcome.EXPIRED_FLAT -> DnAmber
                SignalOutcome.VOID -> colors.textMuted
                SignalOutcome.UNRESOLVED -> colors.textSecondary
            }
            val phase = if (s.isOpen) " · open" else ""
            Line(
                "${mark(s.outcome)} ${s.direction.label} ${HighWinFormat.time(s.confirmationTimeMs)} · ${s.outcome.label}$rText · " +
                    "${s.engines.size} eng · ${s.recordKind.label}$phase",
                color,
            )
        }
        if (sorted.size > rows) {
            ActionLine(
                "Newest $rows of ${sorted.size}",
                "Show more",
                onClick = { rows = (rows + MAX_ROWS).coerceAtMost(sorted.size) },
            )
        }
    }
}

@Composable
private fun EnginesSection(analysis: DeepNumerologyAnalysis) {
    val colors = FoxTheme.colors
    Section("The 20 engines · status") {
        analysis.contributions.forEach { c ->
            val color = when (c.readiness) {
                EngineReadiness.VALIDATED -> colors.bullishText
                EngineReadiness.EXPERIMENTAL -> colors.textSecondary
                EngineReadiness.DISABLED -> colors.textMuted
            }
            val base = "${c.engine.id} ${c.engine.label} · ${c.readiness.label} · ${c.projectionCount} levels"
            Line(base + if (c.note.isNotBlank()) " · ${c.note}" else "", color)
        }
        val ablation = analysis.ablation.sortedByDescending { it.delta }.take(5)
        if (ablation.isNotEmpty()) {
            Line("Ablation (score drop without one engine): " + ablation.joinToString(" · ") { "${it.engine.id} −${num(it.delta, 1)}" }, colors.textSecondary)
        }
    }
}

@Composable
private fun ResearchSection(
    cfg: DeepNumerologySettings,
    state: DeepNumerologyState,
    onUpdate: ((DeepNumerologySettings) -> DeepNumerologySettings) -> Unit,
    onRun: () -> Unit,
) {
    val colors = FoxTheme.colors
    val report = state.research
    val budget = cfg.budget
    Section("Research · symbolic regression and evolution (19–20)") {
        SettingSwitch("Enable research (off by default)", cfg.researchEnabled) { on -> onUpdate { it.copy(researchEnabled = on) } }
        Line("Runs on closed bars only, on the IO thread, inside the budget. Never used for live signals.", colors.textMuted)
        if (!cfg.researchEnabled) {
            if (report != null) Line("Last saved experiment: ${report.formula.ifBlank { "no champion" }} · seed ${report.seed}", colors.textMuted)
            return@Section
        }
        Line("Runs this session ${state.researchRuns}/${budget.maxRunsPerSession} · seed ${budget.seed} · dataset ≤ ${budget.maxDatasetBars} bars", colors.textSecondary)
        val canRun = state.researchRuns < budget.maxRunsPerSession
        ActionLine(
            if (canRun) "Experiment log and reproducibility" else "Session budget used (${budget.maxRunsPerSession} runs)",
            if (canRun) "Run now" else "raise budget",
            onClick = { if (canRun) onRun() else onUpdate { it.copy(budget = budget.copy(maxRunsPerSession = (budget.maxRunsPerSession + 1).coerceAtMost(20))) } },
        )
        if (report == null) {
            Line("No experiment yet.", colors.textMuted)
            return@Section
        }
        if (report.datasetHash.isNotBlank()) Line("Dataset ${report.datasetHash.take(16)} · seed ${report.seed}", colors.textMuted)
        Line("Formula: ${report.formula.ifBlank { "no champion (baseline kept)" }}", colors.textPrimary, bold = true)
        if (report.evaluations > 0) {
            Line(
                "Train R² ${num(report.trainScore, 4)} · validation R² ${num(report.validationScore, 4)} · baseline ${num(report.baselineScore, 4)} · holdout R² ${num(report.holdoutScore, 4)}",
                colors.textSecondary,
            )
            Line("${report.evaluations} evaluations · ${report.generations} generations · stopped by ${report.stoppedBy} · promoted: ${if (report.promoted) "yes" else "no"}", colors.textSecondary)
        }
        Line(report.note, colors.warning)
        report.records.takeLast(3).reversed().forEach { e ->
            Line("   g${e.generation} ${if (e.accepted) "accepted" else "rejected"} · val ${num(e.validationScore, 4)} · ${e.formula.take(44)} · ${e.reason}", colors.textMuted)
        }
    }
}

@Composable
private fun SettingsSection(cfg: DeepNumerologySettings, livePrice: Double?, onUpdate: ((DeepNumerologySettings) -> DeepNumerologySettings) -> Unit) {
    val colors = FoxTheme.colors
    val costStep = costStep(livePrice)
    Section("Settings") {
        Step("Horizon (bars)", "${cfg.horizonBars}", { onUpdate { it.copy(horizonBars = (it.horizonBars - 4).coerceIn(4, 500)) } }, { onUpdate { it.copy(horizonBars = (it.horizonBars + 4).coerceIn(4, 500)) } })
        Step("Target (R)", HighWinFormat.input(cfg.targetR), { onUpdate { it.copy(targetR = (it.targetR - 0.25).coerceIn(0.25, 10.0)) } }, { onUpdate { it.copy(targetR = (it.targetR + 0.25).coerceIn(0.25, 10.0)) } })
        Step("Stop buffer (ATR)", HighWinFormat.input(cfg.stopBufferAtr), { onUpdate { it.copy(stopBufferAtr = (it.stopBufferAtr - 0.05).coerceIn(0.0, 3.0)) } }, { onUpdate { it.copy(stopBufferAtr = (it.stopBufferAtr + 0.05).coerceIn(0.0, 3.0)) } })
        Step("Zone width (ATR half)", HighWinFormat.input(cfg.zoneToleranceAtr), { onUpdate { it.copy(zoneToleranceAtr = (it.zoneToleranceAtr - 0.02).coerceIn(0.02, 2.0)) } }, { onUpdate { it.copy(zoneToleranceAtr = (it.zoneToleranceAtr + 0.02).coerceIn(0.02, 2.0)) } })
        Step("Minimum zone score", num(cfg.minResonanceScore, 0), { onUpdate { it.copy(minResonanceScore = (it.minResonanceScore - 2.0).coerceIn(0.0, 100.0)) } }, { onUpdate { it.copy(minResonanceScore = (it.minResonanceScore + 2.0).coerceIn(0.0, 100.0)) } })
        FilterRow("Confirmation rule (closed candle)", ConfirmationRule.entries, cfg.confirmationRule, { it.label }, onSelect = { rule -> onUpdate { it.copy(confirmationRule = rule) } })
        Step("Cooldown after resolution (bars, 0 = horizon)", "${cfg.cooldownBars}", { onUpdate { it.copy(cooldownBars = (it.cooldownBars - 2).coerceIn(0, 500)) } }, { onUpdate { it.copy(cooldownBars = (it.cooldownBars + 2).coerceIn(0, 500)) } })
        Step("Max open signals", "${cfg.maxOpenSignals}", { onUpdate { it.copy(maxOpenSignals = (it.maxOpenSignals - 1).coerceIn(1, 20)) } }, { onUpdate { it.copy(maxOpenSignals = (it.maxOpenSignals + 1).coerceIn(1, 20)) } })
        Step("Min independent evidence families", "${cfg.minFamiliesPerZone}", { onUpdate { it.copy(minFamiliesPerZone = (it.minFamiliesPerZone - 1).coerceIn(1, 4)) } }, { onUpdate { it.copy(minFamiliesPerZone = (it.minFamiliesPerZone + 1).coerceIn(1, 4)) } })
        Step("Spread (price units, round trip)", HighWinFormat.input(cfg.spread), { onUpdate { it.copy(spread = (it.spread - costStep).coerceAtLeast(0.0)) } }, { onUpdate { it.copy(spread = (it.spread + costStep).coerceAtMost(1e6)) } })
        Step("Commission (price units, round trip)", HighWinFormat.input(cfg.commission), { onUpdate { it.copy(commission = (it.commission - costStep).coerceAtLeast(0.0)) } }, { onUpdate { it.copy(commission = (it.commission + costStep).coerceAtMost(1e6)) } })
        Step("Slippage (price units, round trip)", HighWinFormat.input(cfg.slippage), { onUpdate { it.copy(slippage = (it.slippage - costStep).coerceAtLeast(0.0)) } }, { onUpdate { it.copy(slippage = (it.slippage + costStep).coerceAtMost(1e6)) } })
        Line("Tick grid: ${if (cfg.tickSize > 0.0) HighWinFormat.input(cfg.tickSize) else "auto (ATR(14) / 144)"} · swing ${cfg.swingLookback} bars/side · anchors ${cfg.maxAnchors} · context every ${cfg.contextStride} bars", colors.textMuted)
        Step("Research: max evaluations", "${cfg.budget.maxEvaluations}", { onUpdate { it.copy(budget = it.budget.copy(maxEvaluations = (it.budget.maxEvaluations - 40).coerceIn(16, 2000))) } }, { onUpdate { it.copy(budget = it.budget.copy(maxEvaluations = (it.budget.maxEvaluations + 40).coerceIn(16, 2000))) } })
        Step("Research: time budget (ms)", "${cfg.budget.maxTimeMs}", { onUpdate { it.copy(budget = it.budget.copy(maxTimeMs = (it.budget.maxTimeMs - 100).coerceIn(50, 10_000))) } }, { onUpdate { it.copy(budget = it.budget.copy(maxTimeMs = (it.budget.maxTimeMs + 100).coerceIn(50, 10_000))) } })
        Step("Research: runs per session", "${cfg.budget.maxRunsPerSession}", { onUpdate { it.copy(budget = it.budget.copy(maxRunsPerSession = (it.budget.maxRunsPerSession - 1).coerceIn(0, 20))) } }, { onUpdate { it.copy(budget = it.budget.copy(maxRunsPerSession = (it.budget.maxRunsPerSession + 1).coerceIn(0, 20))) } })
        Step("Research: seed", "${cfg.budget.seed}", { onUpdate { it.copy(budget = it.budget.copy(seed = it.budget.seed - 1)) } }, { onUpdate { it.copy(budget = it.budget.copy(seed = it.budget.seed + 1)) } })
        FilterRow("Max spread (ATR, 0 = off)", listOf(0.0, 0.05, 0.1, 0.15, 0.25), cfg.maxSpreadAtr, { num(it, 2) }, onSelect = { v -> onUpdate { it.copy(maxSpreadAtr = v) } })
        SettingSwitch("Require recorded costs for validation", cfg.requireCosts) { on -> onUpdate { it.copy(requireCosts = on) } }
        Line("Validation gate: at least ${cfg.minSamplesForValidation} resolved trades per engine · 95% Wilson lower bound ≥ payoff/cost break-even (and ≥ ${pct(cfg.minWinRateLowerBound * 100)} if set) · mean net R ≥ ${num(cfg.minExpectancyR, 2)} · block-bootstrap net R CI low > 0 · costs recorded. Only then does an engine move from experimental to validated.", colors.textSecondary)
    }
}

@Composable
private fun InfoSection(analysis: DeepNumerologyAnalysis, cfg: DeepNumerologySettings) {
    val colors = FoxTheme.colors
    Section("Info") {
        Line("Experimental research study. Signals only: no orders, no alerts. Profitability is not promised.", colors.warning)
        Line("All confirmed signals stay visible, including losses. First-shown projection fields never change; later runs only add records or fill an open record once.", colors.textMuted)
        Line("✓ win / ✗ loss count in win rate. ◇ expired, — void and ○ open are shown separately and excluded from win rate.", colors.textMuted)
        Line("Resonance score is a 0–100 blend of family convergence, reliability, phase and stability. It is not a probability.", colors.textMuted)
        Line("Convergence counts independent evidence families, not correlated formulas. A zone needs ${cfg.minFamiliesPerZone} family/families before it may signal.", colors.textMuted)
        Line("Governor (this scan): ${analysis.governor.candidates} candidates · ${analysis.governor.emitted} emitted · blocked ${analysis.governor.blocked.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifBlank { "none" }}", colors.textSecondary)
        Line("Lifecycle: discovered → watching → touched → confirmed → validated/triggered → resolved; invalidated, expired, rejected and conflicted are terminal or try-again states. One open signal per zone, opposing signals blocked, re-entry only after a zone reset.", colors.textMuted)
        Line("Formula ${analysis.formulaVersion} · params ${analysis.parametersHash} · ${analysis.barsAnalysed} bars · gaps ${analysis.dataGaps} · ${HighWinFormat.time(analysis.fromTimeMs)} to ${HighWinFormat.time(analysis.toTimeMs)}", colors.textMuted)
        Line("Records: backtest = historical scan of the closed series; live/demo = first seen on the newest closed bar. Counted separately.", colors.textMuted)
    }
}

// ---- Small parts ----

@Composable
private fun Step(title: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    val colors = FoxTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, modifier = Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("−", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = colors.accent, modifier = Modifier.clickable(onClick = onMinus).padding(horizontal = 4.dp, vertical = 2.dp))
            Text(value, style = MaterialTheme.typography.labelSmall, color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
            Text("+", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = colors.accent, modifier = Modifier.clickable(onClick = onPlus).padding(horizontal = 4.dp, vertical = 2.dp))
        }
    }
}

private fun costStep(livePrice: Double?): Double {
    val p = livePrice?.takeIf { it.isFinite() && it > 0.0 } ?: return 0.01
    return when {
        p >= 1_000.0 -> 0.1
        p >= 10.0 -> 0.01
        p >= 1.0 -> 0.0001
        p >= 0.01 -> 0.00001
        else -> 0.000001
    }
}

private fun mark(outcome: SignalOutcome): String = when (outcome) {
    SignalOutcome.WIN -> "✓"
    SignalOutcome.LOSS -> "✗"
    SignalOutcome.EXPIRED_PROFIT, SignalOutcome.EXPIRED_LOSS, SignalOutcome.EXPIRED_FLAT -> "◇"
    SignalOutcome.VOID -> "—"
    SignalOutcome.UNRESOLVED -> "○"
}

private fun pct(v: Double?): String = if (v == null || !v.isFinite()) "n/a" else String.format(Locale.US, "%.1f%%", v)

private fun num(v: Double?, digits: Int = 2): String =
    if (v == null || !v.isFinite()) "n/a" else String.format(Locale.US, "%.${digits}f", v)

private fun matchesGroup(s: NumerologySignal, g: OutcomeGroup): Boolean = when (g) {
    OutcomeGroup.ALL -> true
    OutcomeGroup.WON -> s.outcome == SignalOutcome.WIN
    OutcomeGroup.LOST -> s.outcome == SignalOutcome.LOSS
    OutcomeGroup.EXPIRED -> s.outcome == SignalOutcome.EXPIRED_PROFIT || s.outcome == SignalOutcome.EXPIRED_LOSS || s.outcome == SignalOutcome.EXPIRED_FLAT
    OutcomeGroup.OPEN -> s.outcome == SignalOutcome.UNRESOLVED
    OutcomeGroup.VOID -> s.outcome == SignalOutcome.VOID
}

private enum class OutcomeGroup(val label: String) { ALL("All"), WON("✓ Win"), LOST("✗ Loss"), EXPIRED("◇ Expired"), OPEN("○ Open"), VOID("Void") }

private enum class SideFilter(val label: String, val direction: SignalDirection?) {
    ALL("Both", null), BUY("Buy", SignalDirection.BUY), SELL("Sell", SignalDirection.SELL)
}

private enum class KindFilter(val label: String, val kind: RecordKind?) {
    ALL("All", null), BACKTEST("Backtest", RecordKind.HISTORICAL_BACKTEST), LIVE("Live/demo", RecordKind.LIVE)
}

private enum class HorizonFilter(val label: String, val min: Int?, val max: Int?) {
    ALL("Any", null, null), SHORT("≤12", null, 12), LONG(">12", 13, null)
}

private const val MAX_ROWS = 30
