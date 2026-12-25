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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.foxtrader.app.R
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.SignalProfile
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.usecase.snromega.SnrBreakoutEntry
import com.foxtrader.app.domain.usecase.snromega.SnrExplanation
import com.foxtrader.app.domain.usecase.snromega.SnrLadder
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrReadiness
import com.foxtrader.app.domain.usecase.snromega.SnrValidation
import com.foxtrader.app.domain.usecase.snromega.SnrVisualMode
import com.foxtrader.app.domain.usecase.snromega.SnrzRulebook
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import com.foxtrader.app.feature.highwin.presentation.HighWinFormat
import com.foxtrader.app.feature.snromega.presentation.SnrFrameStatus
import com.foxtrader.app.feature.snromega.presentation.SnrOmegaFrame
import com.foxtrader.app.feature.snromega.presentation.SnrOmegaView
import com.foxtrader.app.ui.theme.FoxTheme
import java.util.Locale

/**
 * SNR OMEGA panel inside the price chart. The compact card answers three
 * questions: is there a setup, if not why not, and how far is this proven. Tap a
 * zone on the chart to see the evidence behind it; tap the title for results and
 * settings. Nothing here can place an order.
 *
 * @param frame null while the chart still computes its first frame.
 * @param timeBars false on Renko and similar charts, where the engine does not run.
 */
@Suppress("LongParameterList")
@Composable
fun SnrOmegaChartPanel(
    frame: SnrOmegaFrame?,
    config: SnrOmegaConfig,
    selectedZoneId: String?,
    reports: List<SnrReport>,
    onSelectZone: (String?) -> Unit,
    onUpdateConfig: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit,
    onLoadReports: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    timeBars: Boolean = true,
) {
    val colors = FoxTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val analysis = frame?.analysis
    val selected = remember(analysis, selectedZoneId) {
        if (selectedZoneId == null || analysis == null) null
        else (analysis.zones + analysis.archivedZones).firstOrNull { it.id == selectedZoneId }
    }
    LaunchedEffect(expanded, config.visualMode) {
        if (expanded && config.visualMode == SnrVisualMode.RESEARCH) onLoadReports()
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.surface.copy(alpha = if (expanded || selected != null) 0.95f else 0.78f),
        border = BorderStroke(1.dp, colors.accent.copy(alpha = if (expanded) 0.6f else 0.3f)),
        modifier = modifier.widthIn(max = 268.dp).heightIn(max = 420.dp),
    ) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Header(frame, timeBars, expanded, onToggle = { expanded = !expanded }, onRemove = onRemove)
            if (timeBars) Compact(frame, config) else Line(stringResource(R.string.snr_time_bars_note), colors.warning)
            if (!expanded && selected == null) return@Column
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 5.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (selected != null && analysis != null) ZoneSection(selected, analysis, onClose = { onSelectZone(null) })
                if (!expanded) return@Column
                ViewSection(config, onUpdateConfig)
                if (analysis != null) ResultsSection(frame, analysis)
                if (analysis != null && config.visualMode == SnrVisualMode.RESEARCH) ResearchSection(analysis, reports)
                SettingsSection(config, frame?.key?.timeframe, onUpdateConfig)
                InfoSection(frame)
            }
        }
    }
}

@Composable
private fun Header(frame: SnrOmegaFrame?, timeBars: Boolean, expanded: Boolean, onToggle: () -> Unit, onRemove: () -> Unit) {
    val colors = FoxTheme.colors
    val (dot, status) = when (frame?.status) {
        null, SnrFrameStatus.LOADING ->
            colors.textMuted to stringResource(if (timeBars) R.string.snr_loading else R.string.snr_paused)
        SnrFrameStatus.READY -> colors.bullish to stringResource(R.string.snr_bars, frame.historyBars)
        SnrFrameStatus.SHORT_HISTORY -> colors.warning to stringResource(R.string.snr_short)
        SnrFrameStatus.SAMPLE_DATA -> colors.bearish to stringResource(R.string.snr_sample)
        SnrFrameStatus.REPLAY -> colors.accent to stringResource(R.string.snr_replay)
    }
    val remove = stringResource(R.string.snr_remove)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f, fill = false).clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).background(dot, CircleShape))
            Text(
                stringResource(R.string.snr_title),
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colors.accent,
            )
            Line(status, colors.textSecondary)
            Text(if (expanded) "▾" else "▴", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
        }
        Text(
            "×",
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = colors.textSecondary,
            modifier = Modifier.clickable(onClick = onRemove).semantics { contentDescription = remove }
                .padding(start = 10.dp, end = 2.dp),
        )
    }
}

@Composable
private fun Compact(frame: SnrOmegaFrame?, config: SnrOmegaConfig) {
    val colors = FoxTheme.colors
    if (frame == null) return
    if (frame.status == SnrFrameStatus.SAMPLE_DATA) {
        Line(stringResource(R.string.snr_sample_note), colors.warning)
        return
    }
    if (frame.status == SnrFrameStatus.SHORT_HISTORY) {
        Line(stringResource(R.string.snr_short_note, frame.message.orEmpty()), colors.warning)
    }
    val analysis = frame.analysis ?: return
    val verdict = frame.verdict ?: return
    analysis.note?.let { Line(it, colors.warning) }

    val signal = verdict.signal
    val reasons = verdict.reasons.take(3).joinToString(" · ") { it.label }
    if (signal != null) {
        val buy = signal.direction == Direction.BULLISH
        Line(
            stringResource(
                R.string.snr_setup, verdict.readiness.label,
                stringResource(if (buy) R.string.snr_side_buy else R.string.snr_side_sell), signal.setup.label, signal.evidence,
            ),
            if (buy) colors.bullishText else colors.bearishText, bold = true,
        )
        Line(
            stringResource(
                R.string.snr_levels, SnrExplanation.price(signal.entry), SnrExplanation.price(signal.stopLoss),
                SnrExplanation.price(signal.takeProfit), String.format(Locale.US, "%.1f", signal.rewardRisk),
            ),
            colors.textPrimary,
        )
        if (reasons.isNotEmpty()) Line(stringResource(R.string.snr_not_ready, reasons), colors.textSecondary)
    } else {
        val color = if (verdict.readiness == SnrReadiness.EARLY_WARNING) colors.warning else colors.textSecondary
        Line(if (reasons.isEmpty()) verdict.readiness.label else "${verdict.readiness.label} · $reasons", color, bold = true)
        if (verdict.readiness == SnrReadiness.EARLY_WARNING) Line(stringResource(R.string.snr_watch_note), colors.textMuted)
    }
    Nearest(analysis)
    frame.card?.let { card ->
        val color = if (card.validation == SnrValidation.EDGE_CONFIRMED) colors.bullishText else colors.warning
        Line(card.validation.label, color, bold = true)
        if (config.version() != analysis.configVersion) Line(stringResource(R.string.snr_recomputing), colors.textMuted)
    }
}

@Composable
private fun Nearest(analysis: SnrOmegaAnalysis) {
    val colors = FoxTheme.colors
    val close = analysis.lastClose ?: return
    val atr = analysis.atr?.takeIf { it > 0.0 } ?: return
    listOf(SnrRole.RESISTANCE to colors.bearishText, SnrRole.SUPPORT to colors.bullishText).forEach { (role, color) ->
        val zone = analysis.zones.firstOrNull { it.role == role && it.lifecycle.isTradable } ?: return@forEach
        Line(
            "${zone.pattern.shortTag} ${zone.originTimeframe.label} ${SnrExplanation.band(zone)} · " +
                SnrExplanation.distance(zone, close, atr),
            color,
        )
    }
}

/** Why this zone exists and what its history says. */
@Composable
private fun ZoneSection(zone: SnrZone, analysis: SnrOmegaAnalysis, onClose: () -> Unit) {
    val colors = FoxTheme.colors
    Section("${zone.pattern.label} · ${zone.originTimeframe.label}") {
        ActionLine(SnrExplanation.band(zone), stringResource(R.string.snr_close), onClose)
        Line(
            stringResource(R.string.snr_zone_state, zone.lifecycle.name.lowercase().replace('_', ' '), zone.strength),
            colors.textPrimary, bold = true,
        )
        zone.confirmedTimestamp?.let { Line(stringResource(R.string.snr_zone_known, HighWinFormat.time(it)), colors.textSecondary) }
        Line(stringResource(R.string.snr_zone_tests, zone.encounterCount, zone.touchCount), colors.textSecondary)
        if (zone.reactionsAtr.isNotEmpty()) {
            Line(
                stringResource(
                    R.string.snr_zone_reactions,
                    zone.reactionsAtr.takeLast(5).joinToString(", ") { String.format(Locale.US, "%.1f", it) },
                ),
                colors.textSecondary,
            )
        }
        if (zone.confluentTimeframes.size > 1) {
            Line(stringResource(R.string.snr_zone_confluence, zone.confluentTimeframes.joinToString(" ") { it.label }), colors.textSecondary)
        }
        zone.invalidation?.let { Line(it.label, colors.warning) }

        val snapshot = analysis.snapshots.lastOrNull { it.zoneId == zone.id }
        if (snapshot == null) {
            Line(stringResource(R.string.snr_zone_no_prediction), colors.textMuted)
        } else {
            Line(
                stringResource(
                    R.string.snr_zone_prediction, snapshot.stage.name.lowercase().replace('_', ' '),
                    HighWinFormat.time(snapshot.timestamp),
                ),
                colors.textMuted,
            )
            Line(SnrExplanation.prediction(snapshot.prediction), colors.textPrimary)
            analysis.outcomes.lastOrNull { it.snapshotId == snapshot.id }?.let { outcome ->
                val what = outcome.outcome?.name?.lowercase() ?: stringResource(R.string.snr_never_reached)
                Line(stringResource(R.string.snr_zone_outcome, what), colors.textSecondary)
            }
        }
        zone.factors.sortedByDescending { kotlin.math.abs(it.push * it.weight) }.take(6).forEach { factor ->
            val color = if (factor.push >= 0) colors.bullishText else colors.bearishText
            val side = stringResource(if (factor.push >= 0) R.string.snr_factor_hold else R.string.snr_factor_break)
            Line("${factor.name} · $side ${String.format(Locale.US, "%.0f", kotlin.math.abs(factor.push) * 100)}", color)
        }
        if (zone.transitions.isNotEmpty()) {
            Line(
                zone.transitions.takeLast(5).joinToString(" → ") { it.to.name.lowercase().replace('_', ' ') },
                colors.textMuted,
            )
        }
    }
}

@Composable
private fun ViewSection(config: SnrOmegaConfig, onUpdate: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit) {
    val colors = FoxTheme.colors
    Section(stringResource(R.string.snr_view)) {
        Choices(SnrVisualMode.entries, config.visualMode, { it.name }) { mode -> onUpdate { it.copy(visualMode = mode) } }
        Line(
            stringResource(
                when (config.visualMode) {
                    SnrVisualMode.SMART -> R.string.snr_view_smart
                    SnrVisualMode.PRO -> R.string.snr_view_pro
                    SnrVisualMode.RESEARCH -> R.string.snr_view_research
                },
            ),
            colors.textMuted,
        )
        SettingSwitch(stringResource(R.string.snr_show_support), config.showSupport) { on -> onUpdate { it.copy(showSupport = on) } }
        SettingSwitch(stringResource(R.string.snr_show_resistance), config.showResistance) { on ->
            onUpdate { it.copy(showResistance = on) }
        }
        SettingSwitch(stringResource(R.string.snr_show_flips), config.showFlips) { on -> onUpdate { it.copy(showFlips = on) } }
        SettingSwitch(stringResource(R.string.snr_show_signals), config.showSignals) { on -> onUpdate { it.copy(showSignals = on) } }
        Step(stringResource(R.string.snr_max_zones), config.maxVisibleZones, 1, onUpdate) { c, v -> c.copy(maxVisibleZones = v) }
        SettingSwitch(stringResource(R.string.snr_alerts), config.alertsEnabled) { on -> onUpdate { it.copy(alertsEnabled = on) } }
        Line(stringResource(R.string.snr_alerts_note), colors.textMuted)
    }
}

@Composable
private fun ResultsSection(frame: SnrOmegaFrame, analysis: SnrOmegaAnalysis) {
    val colors = FoxTheme.colors
    val tally = remember(analysis) { SnrOmegaView.tally(analysis) }
    Section(stringResource(R.string.snr_results)) {
        frame.historyStart?.let { Line(stringResource(R.string.snr_results_since, HighWinFormat.time(it)), colors.textMuted) }
        if (analysis.signals.isEmpty()) {
            Line(stringResource(R.string.snr_results_none), colors.textSecondary)
        } else {
            Line(
                stringResource(R.string.snr_results_tally, tally.targets, tally.stops, tally.timeouts, tally.open),
                colors.textPrimary, bold = true,
            )
            Line(
                stringResource(R.string.snr_results_gross, HighWinFormat.r(tally.grossR)),
                if (tally.grossR >= 0.0) colors.bullishText else colors.bearishText,
            )
            Line(stringResource(R.string.snr_results_note), colors.textMuted)
        }
        if (frame.announced.isNotEmpty()) {
            Line(stringResource(R.string.snr_announced, frame.announced.size), colors.textSecondary)
            frame.announced.take(5).forEach { record ->
                val side = stringResource(if (record.direction == Direction.BULLISH) R.string.snr_side_buy else R.string.snr_side_sell)
                val result = record.result?.let { r -> "${r.exit.name.lowercase()} ${r.grossR?.let(HighWinFormat::r).orEmpty()}" }
                    ?: stringResource(R.string.snr_open)
                Line("${HighWinFormat.time(record.timestamp)} · $side ${SnrExplanation.price(record.entry)} · $result", colors.textSecondary)
            }
        }
    }
}

@Composable
private fun ResearchSection(analysis: SnrOmegaAnalysis, reports: List<SnrReport>) {
    val colors = FoxTheme.colors
    val stats = analysis.stats
    val health = analysis.calibration
    Section(stringResource(R.string.snr_research)) {
        Line(
            stringResource(
                R.string.snr_research_counts, stats.zonesConfirmed, stats.encounters, stats.reversals, stats.breakouts, stats.unresolved,
            ),
            colors.textSecondary,
        )
        val brier = health.brier
        val chance = health.baselineBrier
        if (brier == null || chance == null) {
            Line(stringResource(R.string.snr_calibration_none), colors.textMuted)
        } else {
            Line(stringResource(R.string.snr_calibration, brier, chance, health.resolved), colors.textSecondary)
        }
        analysis.rejections.entries.sortedByDescending { it.value }.take(6).takeIf { it.isNotEmpty() }?.let { top ->
            Line(stringResource(R.string.snr_rejections, top.joinToString(" · ") { "${it.key.label} ${it.value}" }), colors.textMuted)
        }
        Line(stringResource(R.string.snr_reports, reports.size), colors.textPrimary, bold = true)
        reports.take(8).forEach { report ->
            val netR = report.metrics["netR"]?.let { " · ${HighWinFormat.r(it)}" }.orEmpty()
            val trades = report.metrics["trades"]?.let { " · n=${it.toInt()}" }.orEmpty()
            Line("${HighWinFormat.time(report.createdAt)} · ${report.dataset} · ${report.verdict}$trades$netR", colors.textSecondary)
        }
    }
}

@Composable
private fun SettingsSection(
    config: SnrOmegaConfig,
    chart: Timeframe?,
    onUpdate: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit,
) {
    val colors = FoxTheme.colors
    var advanced by rememberSaveable { mutableStateOf(false) }
    Section(stringResource(R.string.snr_settings)) {
        Line(stringResource(R.string.snr_settings_note), colors.warning)
        Choices(SignalProfile.entries, config.profile, { it.name }) { profile ->
            onUpdate { SnrOmegaConfig.presetKeepingView(profile, it) }
        }
        Line(stringResource(R.string.snr_ladder), colors.textSecondary)
        Choices(SnrLadder.entries, config.ladder.takeIf { config.higherTimeframes.isEmpty() }, { it.name }) { ladder ->
            onUpdate { it.copy(ladder = ladder, higherTimeframes = emptyList()) }
        }
        val higher = remember(chart) { Timeframe.entries.filter { it.minutes > (chart?.minutes ?: 0) } }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            higher.forEach { timeframe ->
                Chip(timeframe.label, timeframe in config.higherTimeframes) {
                    onUpdate {
                        val chosen = it.higherTimeframes
                        it.copy(higherTimeframes = if (timeframe in chosen) chosen - timeframe else chosen + timeframe)
                    }
                }
            }
        }
        if (chart != null) {
            Line(stringResource(R.string.snr_ladder_used, config.ladderFor(chart).joinToString(" ") { it.label }), colors.textMuted)
        }
        SettingSwitch(stringResource(R.string.snr_reversals), config.reversalSignals) { on -> onUpdate { it.copy(reversalSignals = on) } }
        SettingSwitch(stringResource(R.string.snr_breakouts), config.breakoutSignals) { on -> onUpdate { it.copy(breakoutSignals = on) } }
        Step(stringResource(R.string.snr_min_evidence), config.minEvidence, 5, onUpdate) { c, v -> c.copy(minEvidence = v) }
        Step(stringResource(R.string.snr_target_r), config.targetRewardRisk, 0.25, onUpdate) { c, v -> c.copy(targetRewardRisk = v) }
        Step(stringResource(R.string.snr_min_r), config.minRewardRisk, 0.1, onUpdate) { c, v -> c.copy(minRewardRisk = v) }
        Step(stringResource(R.string.snr_stop_buffer), config.stopBufferAtr, 0.05, onUpdate) { c, v -> c.copy(stopBufferAtr = v) }
        Step(stringResource(R.string.snr_max_stop), config.maxStopAtr, 0.5, onUpdate) { c, v -> c.copy(maxStopAtr = v) }
        ActionLine(
            if (config.engineKey() == SnrOmegaConfig().engineKey()) stringResource(R.string.snr_defaults_active)
            else stringResource(R.string.snr_defaults_changed),
            stringResource(R.string.snr_restore),
        ) { onUpdate { SnrOmegaConfig(enabled = it.enabled) } }
        ActionLine(stringResource(R.string.snr_advanced), if (advanced) "▾" else "▸") { advanced = !advanced }
        if (advanced) Advanced(config, onUpdate)
    }
}

@Composable
private fun Advanced(config: SnrOmegaConfig, onUpdate: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit) {
    val colors = FoxTheme.colors
    Step(stringResource(R.string.snr_atr_period), config.atrPeriod, 1, onUpdate) { c, v -> c.copy(atrPeriod = v) }
    Step(stringResource(R.string.snr_swing), config.swingLeftBars, 1, onUpdate) { c, v -> c.copy(swingLeftBars = v, swingRightBars = v) }
    Step(stringResource(R.string.snr_displacement), config.minDisplacementAtr, 0.25, onUpdate) { c, v -> c.copy(minDisplacementAtr = v) }
    Step(stringResource(R.string.snr_width), config.maxWidthAtr, 0.1, onUpdate) { c, v -> c.copy(maxWidthAtr = v) }
    Step(stringResource(R.string.snr_departure), config.departureAtr, 0.25, onUpdate) { c, v -> c.copy(departureAtr = v) }
    Step(stringResource(R.string.snr_acceptance), config.acceptanceCloses, 1, onUpdate) { c, v -> c.copy(acceptanceCloses = v) }
    Step(stringResource(R.string.snr_reach_horizon), config.reachHorizonBars, 6, onUpdate) { c, v -> c.copy(reachHorizonBars = v) }
    Step(stringResource(R.string.snr_outcome_horizon), config.outcomeHorizonBars, 12, onUpdate) { c, v -> c.copy(outcomeHorizonBars = v) }
    Step(stringResource(R.string.snr_samples), config.minProbabilitySamples, 10, onUpdate) { c, v -> c.copy(minProbabilitySamples = v) }
    Step(stringResource(R.string.snr_spacing), config.signalSpacingBars, 1, onUpdate) { c, v -> c.copy(signalSpacingBars = v) }
    Line(stringResource(R.string.snr_breakout_entry), colors.textSecondary)
    Choices(SnrBreakoutEntry.entries, config.breakoutEntry, { it.name }) { entry -> onUpdate { it.copy(breakoutEntry = entry) } }
    SettingSwitch(stringResource(R.string.snr_execution_zones), config.useExecutionZones) { on ->
        onUpdate { it.copy(useExecutionZones = on) }
    }
    SettingSwitch(stringResource(R.string.snr_htf_agreement), config.requireHigherTimeframeAgreement) { on ->
        onUpdate { it.copy(requireHigherTimeframeAgreement = on) }
    }
}

@Composable
private fun InfoSection(frame: SnrOmegaFrame?) {
    val colors = FoxTheme.colors
    Section(stringResource(R.string.snr_info)) {
        val analysis = frame?.analysis
        val verdict = frame?.verdict
        val card = frame?.card
        if (card != null) Line(card.summary, colors.warning)
        if (analysis != null && verdict != null && card != null) {
            SnrExplanation.note(analysis, verdict, card)?.let { Line(it, colors.textSecondary) }
        }
        Line(stringResource(R.string.snr_info_signals), colors.textMuted)
        Line(stringResource(R.string.snr_info_score), colors.textMuted)
        Line(stringResource(R.string.snr_info_volume), colors.textMuted)
        Line(stringResource(R.string.snr_info_snrz, SnrzRulebook.missing.size), colors.textMuted)
        card?.let { Line("${it.engineVersion} · ${it.modelVersion} · ${it.configVersion}", colors.textMuted) }
    }
}

// ---- Small parts ----

@Composable
private fun <T> Choices(values: List<T>, selected: T?, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        values.forEach { value -> Chip(label(value), value == selected) { onSelect(value) } }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, style = MaterialTheme.typography.labelSmall) })
}

@Composable
private fun Step(
    title: String,
    value: Int,
    step: Int,
    onUpdate: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit,
    set: (SnrOmegaConfig, Int) -> SnrOmegaConfig,
) = StepRow(title, "$value", { onUpdate { set(it, value - step) } }, { onUpdate { set(it, value + step) } })

@Composable
private fun Step(
    title: String,
    value: Double,
    step: Double,
    onUpdate: ((SnrOmegaConfig) -> SnrOmegaConfig) -> Unit,
    set: (SnrOmegaConfig, Double) -> SnrOmegaConfig,
) {
    // Rounded, so that steps up and down again end on the very same setting.
    fun moved(by: Double) = Math.round((value + by) * 1_000.0) / 1_000.0
    StepRow(title, HighWinFormat.input(value), { onUpdate { set(it, moved(-step)) } }, { onUpdate { set(it, moved(step)) } })
}

@Composable
private fun StepRow(title: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    val colors = FoxTheme.colors
    val less = stringResource(R.string.snr_less, title)
    val more = stringResource(R.string.snr_more, title)
    @Composable
    fun Sign(sign: String, description: String, onClick: () -> Unit) = Text(
        sign,
        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = colors.accent,
        modifier = Modifier.clickable(onClick = onClick).semantics { contentDescription = description }
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, modifier = Modifier.weight(1f))
        Sign("−", less, onMinus)
        Text(value, style = MaterialTheme.typography.labelSmall, color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
        Sign("+", more, onPlus)
    }
}
