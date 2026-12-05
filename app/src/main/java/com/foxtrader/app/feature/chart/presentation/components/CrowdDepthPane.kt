package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.foxtrader.app.data.remote.api.MyfxbookSentimentSource
import com.foxtrader.app.domain.sentiment.CrowdDepth
import com.foxtrader.app.domain.sentiment.OutlookReading
import com.foxtrader.app.ui.theme.FoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/** Live crowd reading. The ratio is the long/short split. It does not invent a trade. */
@Composable
fun CrowdDepthPane(symbol: String, modifier: Modifier = Modifier) {
    var reading by remember(symbol) { mutableStateOf<OutlookReading?>(null) }
    var message by remember(symbol) { mutableStateOf("Reading Myfxbook lots…") }
    LaunchedEffect(symbol) {
        while (true) {
            val result = withContext(Dispatchers.IO) { runCatching { MyfxbookSentimentSource.load(symbol) } }
            reading = result.getOrNull()
            message = result.exceptionOrNull()?.message ?: ""
            delay(300_000)
        }
    }
    val colors = FoxTheme.colors
    val current = reading
    val decision = current?.let(CrowdDepth::preview)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "Market depth · $symbol",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
        )
        if (current == null || decision == null) {
            Text(message, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    decision.label,
                    color = colors.textPrimary,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    lotsLine(current),
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Text(decision.note, style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        }
    }
}

private fun lotsLine(reading: OutlookReading): String {
    val longLots = reading.longLots
    val shortLots = reading.shortLots
    if (longLots == null || shortLots == null) return "lots unavailable"
    return "L ${fmt(longLots)} · S ${fmt(shortLots)}"
}

private fun fmt(value: Double): String = String.format(Locale.US, "%,.0f", value)
