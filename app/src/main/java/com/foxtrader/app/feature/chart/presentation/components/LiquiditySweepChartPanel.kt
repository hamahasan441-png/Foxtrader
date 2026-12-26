package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepState
import com.foxtrader.app.feature.chart.presentation.LiquiditySweepPanelState
import com.foxtrader.app.ui.theme.FoxTheme

/**
 * Liquidity Sweep card inside the price chart: what the model sees on the
 * newest closed bar, and what its signals did on the loaded bars. Tap it for
 * the full sentences. Signals only: nothing here can place an order.
 */
@Composable
fun LiquiditySweepChartPanel(
    state: LiquiditySweepPanelState,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FoxTheme.colors
    var expanded by rememberSaveable { mutableStateOf(false) }
    val accent = when (state.state) {
        SweepState.ENTRY_READY -> colors.bullish
        SweepState.WAIT_ENTRY, SweepState.IN_TRADE -> colors.warning
        SweepState.BIAS_SET -> colors.textSecondary
        SweepState.LEVELS_MARKED, SweepState.IDLE -> colors.textMuted
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.surface.copy(alpha = if (expanded) 0.95f else 0.78f),
        border = BorderStroke(1.dp, accent.copy(alpha = if (expanded) 0.6f else 0.3f)),
        modifier = modifier
            .widthIn(max = 260.dp)
            .semantics { contentDescription = "Liquidity Sweep status: ${state.label}. ${state.now}" },
    ) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f, fill = false).clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(7.dp).background(accent, CircleShape))
                    Text(
                        "Liquidity Sweep",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                    )
                    PanelLine(state.label, accent, bold = true)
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
            PanelLine(state.now, colors.textPrimary, maxLines = if (expanded) 6 else 2)
            PanelLine(state.record, colors.textSecondary, maxLines = if (expanded) 4 else 1)
            if (!expanded) return@Column
            PanelLine("${state.shownSignals} arrows on the chart. Once shown, an arrow is kept and never redrawn.", colors.textSecondary, maxLines = 3)
            state.note?.let { PanelLine(it, colors.textMuted, maxLines = 4) }
            PanelLine(
                "Results use the loaded bars only, count a bar that hits stop and target as a loss, " +
                    "and leave out spread and commission.",
                colors.textMuted,
                maxLines = 4,
            )
            state.costNote?.let { PanelLine(it, colors.textMuted, maxLines = 3) }
        }
    }
}

@Composable
private fun PanelLine(text: String, color: Color, bold: Boolean = false, maxLines: Int = 1) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
