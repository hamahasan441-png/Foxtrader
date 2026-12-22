package com.foxtrader.app.feature.highwin.presentation

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** Text shared by the High Win chart overlay and its panel. Works for any symbol. */
internal object HighWinFormat {
    private val shortTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yy-MM-dd HH:mm")

    /** Decimals that suit the size of the price: 1.07953, 151.234, 24310.5, 0.00001234. */
    fun price(value: Double): String {
        if (!value.isFinite()) return "—"
        val size = abs(value)
        val digits = when {
            size >= 10_000.0 -> 1
            size >= 1_000.0 -> 2
            size >= 20.0 -> 3
            size >= 0.01 -> 5
            else -> 8
        }
        return String.format(Locale.US, "%.${digits}f", value)
    }

    fun r(value: Double): String = String.format(Locale.US, "%+.2fR", value)

    fun money(value: Double, currency: String): String = String.format(Locale.US, "%,.2f %s", value, currency)

    fun signedMoney(value: Double, currency: String): String = String.format(Locale.US, "%+,.2f %s", value, currency)

    fun time(utcMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        shortTime.withZone(zone).format(Instant.ofEpochMilli(utcMs))

    /** Up to six decimals without trailing zeros, for text fields. */
    fun input(value: Double): String =
        String.format(Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
}
