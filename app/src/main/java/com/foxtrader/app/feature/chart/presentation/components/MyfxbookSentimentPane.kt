package com.foxtrader.app.feature.chart.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.foxtrader.app.data.remote.api.MyfxbookSentimentSource
import com.foxtrader.app.domain.sentiment.OutlookReading
import com.foxtrader.app.domain.sentiment.SentimentLitGate
import com.foxtrader.app.ui.theme.FoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/** Chart study for real Myfxbook long/short positioning. It does not use candle prices. */
@Composable
fun MyfxbookSentimentPane(symbol: String, modifier: Modifier = Modifier) {
    var reading by remember(symbol) { mutableStateOf<OutlookReading?>(null) }
    var message by remember(symbol) { mutableStateOf("Reading Myfxbook…") }
    LaunchedEffect(symbol) {
        message = "Reading Myfxbook…"
        val result = withContext(Dispatchers.IO) { runCatching { MyfxbookSentimentSource.load(symbol) } }
        reading = result.getOrNull()
        message = result.exceptionOrNull()?.message ?: ""
    }
    val colors = FoxTheme.colors
    val current = reading
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "Myfxbook · $symbol",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
        )
        if (current == null) {
            Text(message, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(18.dp)
                    .clip(RoundedCornerShape(9.dp)),
            ) {
                Box(
                    Modifier
                        .weight(current.shortPct.coerceAtLeast(1.0).toFloat())
                        .fillMaxHeight()
                        .background(colors.bearish),
                )
                Box(
                    Modifier
                        .weight(current.longPct.coerceAtLeast(1.0).toFloat())
                        .fillMaxHeight()
                        .background(colors.bullish),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "Short ${pct(current.shortPct)}%",
                    color = colors.bearishText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Long ${pct(current.longPct)}%",
                    color = colors.bullishText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                SentimentLitGate.biasText(current.longPct, current.shortPct),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
            )
            Text(
                current.source + " · not a price signal",
                style = MaterialTheme.typography.labelSmall,
                color = colors.textMuted,
            )
        }
    }
}

private fun pct(value: Double): String {
    val rounded = (value * 10.0).roundToInt() / 10.0
    return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else String.format(Locale.US, "%.1f", rounded)
}
