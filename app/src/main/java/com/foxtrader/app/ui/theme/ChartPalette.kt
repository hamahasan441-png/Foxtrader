package com.foxtrader.app.ui.theme

import androidx.compose.ui.graphics.Color

// ============================================================================
// CHART PALETTE — soft, low-glare colors for the price chart and its panes.
//
// Every overlay used to pick its own fully saturated Material color (pure
// purple VWAP, neon cyan, 0xFFFFC107 yellow, 0xFF2196F3 blue ...). Stacked on
// one warm dark canvas they fought each other and with the candles. These
// colors share one lightness band and a reduced chroma, so several studies can
// sit on the chart together and stay readable without glare. Direction is
// still never carried by color alone: labels and arrows remain.
// ============================================================================
object ChartPalette {
    // Candles
    val CandleUp = FoxBullish
    val CandleDown = FoxBearish

    // Canvas furniture
    val Grid = Color(0x0FF3EDE3)          // warm ivory, ~6%
    val AxisText = Color(0xFF8F867B)
    val AxisBackground = FoxNeutral5
    val AxisSeparator = FoxNeutral20
    val ZeroLine = Color(0x26F3EDE3)

    // Moving averages
    val EmaFast = Color(0xFFE8B05C)       // soft amber (brand)
    val EmaSlow = Color(0xFFCFC6BA)       // warm ivory (distinct from the blue bands)

    // Bands and channels
    val Bollinger = Color(0xFF8E9FE6)     // periwinkle
    val Keltner = Color(0xFF5FC0A0)       // sea green
    val Donchian = Color(0xFFE0A16A)      // apricot

    // Volume-weighted
    val Vwap = Color(0xFFC39BE0)          // orchid
    val AnchoredVwap = Color(0xFF6CC3CC)  // soft teal

    // Ichimoku
    val IchimokuTenkan = Color(0xFFE6BE5A)
    val IchimokuKijun = Color(0xFF79A9DB)
    val IchimokuChikou = Color(0xFFB59BDE)
    val IchimokuSpanA = Color(0xFF5FB892)
    val IchimokuSpanB = Color(0xFFD9797F)

    // Trend markers
    val ParabolicSar = Color(0xFFD8B26A)

    // Pivots
    val PivotCentral = Color(0xFFE6C66E)
    val PivotResistance = Color(0xFFE38A8F)
    val PivotSupport = Color(0xFF6FC69C)

    // Oscillator panes
    val MacdLine = Color(0xFF79A9DB)
    val MacdSignal = Color(0xFFE8A866)
    val RsiLine = Color(0xFFB4A2F0)       // soft violet
    val StochK = Color(0xFF79A9DB)
    val StochD = Color(0xFFE8A866)
    val Overbought = FoxBearish
    val Oversold = FoxBullish
}
