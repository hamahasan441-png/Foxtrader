package com.foxtrader.app.feature.stronglevel.presentation

import com.foxtrader.app.domain.usecase.stronglevel.LevelSource
import com.foxtrader.app.domain.usecase.stronglevel.LevelState
import com.foxtrader.app.domain.usecase.stronglevel.PivotKind
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevel
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

class StrongLevelFormatTest {
    @Test
    fun pricesKeepTheSymbolsDecimals() {
        // EURUSD used to print as "1.08", which hid the level and broke the lot-size stop.
        assertEquals("1.07953", StrongLevelFormat.price("EURUSD", 1.079531))
        assertEquals("1.07953", StrongLevelFormat.price("eurusd", 1.079531))
        assertEquals("2345.68", StrongLevelFormat.price("XAUUSD", 2345.678))
        assertEquals("—", StrongLevelFormat.price("EURUSD", Double.NaN))
    }

    @Test
    fun levelTextNamesSourceArmedSideAndPrice() {
        fun level(state: LevelState) = StrongLevel(
            source = LevelSource.H4,
            kind = PivotKind.HIGH,
            price = 1.08012,
            pivotTimeUtcMs = 0L,
            activeFromUtcMs = 0L,
            expiryMinutes = 1,
            state = state,
            armedSide = null,
        )
        assertEquals("H4 ARMED SELL 1.08012", StrongLevelFormat.level("EURUSD", level(LevelState.ARMED_SELL)))
        assertEquals("H4 ARMED BUY 1.08012", StrongLevelFormat.level("EURUSD", level(LevelState.ARMED_BUY)))
        assertEquals("H4 1.08012", StrongLevelFormat.level("EURUSD", level(LevelState.ACTIVE)))
    }

    @Test
    fun skippedSignalsGetAShortReasonOnTheChart() {
        assertEquals("POI", StrongLevelFormat.skipTag(SignalStatus.OPPOSING_POI))
        assertEquals("BLACKOUT", StrongLevelFormat.skipTag(SignalStatus.BLACKOUT))
        assertEquals("OPEN TRADE", StrongLevelFormat.skipTag(SignalStatus.CONCURRENT))
        assertEquals("", StrongLevelFormat.skipTag(SignalStatus.OK))
    }

    @Test
    fun timeAndRAreCompact() {
        assertEquals("12-09 20:04", StrongLevelFormat.time(1_765_310_640_000L, ZoneOffset.UTC))
        assertEquals("+3.00R", StrongLevelFormat.r(3.0))
        assertEquals("-1.00R", StrongLevelFormat.r(-1.0))
    }
}
