package com.foxtrader.app.feature.stronglevel.presentation

import com.foxtrader.app.domain.usecase.stronglevel.LevelState
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevel
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Text shared by the Strong Level chart overlay and its on-chart panel. */
internal object StrongLevelFormat {
    private val shortTime: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    fun digits(symbol: String): Int = StrongLevelSymbol.fromSymbol(symbol)?.priceDigits ?: DEFAULT_DIGITS

    /** Price with the symbol's own decimals: EURUSD 1.07953, XAUUSD 2345.67. */
    fun price(symbol: String, value: Double): String =
        if (value.isFinite()) String.format(Locale.US, "%.${digits(symbol)}f", value) else "—"

    fun r(value: Double): String = String.format(Locale.US, "%+.2fR", value)

    fun time(utcMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        shortTime.withZone(zone).format(Instant.ofEpochMilli(utcMs))

    fun level(symbol: String, level: StrongLevel): String {
        val armed = when (level.state) {
            LevelState.ARMED_BUY -> " ARMED BUY"
            LevelState.ARMED_SELL -> " ARMED SELL"
            else -> ""
        }
        return "${level.source.label}$armed ${price(symbol, level.price)}"
    }

    /** One word for a skipped signal, drawn next to its grey dot on the chart. */
    fun skipTag(status: SignalStatus): String = when (status) {
        SignalStatus.BLACKOUT -> "BLACKOUT"
        SignalStatus.OPPOSING_POI -> "POI"
        SignalStatus.CONCURRENT -> "OPEN TRADE"
        SignalStatus.OK -> ""
    }

    fun skipReason(signal: StrongLevelSignal): String = when (signal.status) {
        SignalStatus.BLACKOUT -> "BLACKOUT · no new entries 20:30–23:29 UTC"
        SignalStatus.OPPOSING_POI ->
            "OPPOSING_POI · opposing fresh POI " +
                (signal.poiDistanceAtr?.let { String.format(Locale.US, "%.2f ATR ", it) } ?: "") +
                "ahead (≤ 3 ATR)"
        SignalStatus.CONCURRENT -> "CONCURRENT · an earlier accepted signal was still open"
        SignalStatus.OK -> "OK"
    }

    private const val DEFAULT_DIGITS = 5
}
