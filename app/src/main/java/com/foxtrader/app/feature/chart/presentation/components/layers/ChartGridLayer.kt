package com.foxtrader.app.feature.chart.presentation.components.layers

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.StructureBreak
import com.foxtrader.app.domain.model.StructureBreakType
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.feature.chart.presentation.components.ChartViewport
import com.foxtrader.app.ui.theme.FoxAmber50
import com.foxtrader.app.ui.theme.FoxBearish
import com.foxtrader.app.ui.theme.FoxBullish
import com.foxtrader.app.ui.theme.FoxNeutral10
import com.foxtrader.app.ui.theme.FoxNeutral20
import com.foxtrader.app.ui.theme.FoxNeutral5
import com.foxtrader.app.ui.theme.FoxNeutral60
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Layer 0 — institutional grid (price levels + time divisions).
//
// Extracted from CandleChart.kt (Sprint 8.5). Functions are `internal` rather
// than `private` so the composable can call them across files; they remain
// module-private. Pure DrawScope extensions - no Compose state - which is
// what keeps them cheap enough for the 120fps budget.

/** Grid lines — horizontal price levels + vertical time divisions.
 *
 * TradingView-style: very subtle, almost invisible grid that doesn't
 * distract from the price action but provides orientation reference.
 */
internal fun DrawScope.drawGridLayer(
    viewport: ChartViewport,
    cw: Float,
    ch: Float,
    totalW: Float,
) {
    // Soft warm grid (~6%) on whole pixels: 0.5px lines rendered as uneven
    // hairlines on high-density screens.
    val gridColor = com.foxtrader.app.ui.theme.ChartPalette.Grid
    val gridStroke = 1f

    val priceLevelCount = viewport.priceGridLevelCount(6)
    for (levelIndex in 0 until priceLevelCount) {
        val level = viewport.priceGridLevel(levelIndex)
        val y = viewport.yForPrice(level, ch)
        if (y in 0f..ch) {
            drawLine(
                color = gridColor,
                start = Offset(0f, kotlin.math.floor(y) + 0.5f),
                end = Offset(totalW, kotlin.math.floor(y) + 0.5f),
                strokeWidth = gridStroke,
            )
        }
    }

    // Vertical grid lines (time divisions)
    val timeStep = viewport.niceTimeStep(6)
    if (timeStep > 0) {
        val startIdx = max(0, viewport.startIndex.toInt())
        val endIdx = (viewport.startIndex + viewport.visibleBars).toInt() + 1
        var i = startIdx - (startIdx % timeStep) + timeStep
        while (i < endIdx) {
            val x = viewport.xForIndex(i.toFloat(), cw)
            if (x in 0f..cw) {
                drawLine(
                    color = gridColor,
                    start = Offset(kotlin.math.floor(x) + 0.5f, 0f),
                    end = Offset(kotlin.math.floor(x) + 0.5f, ch),
                    strokeWidth = gridStroke,
                )
            }
            i += timeStep
        }
    }
}
