package com.foxtrader.app.domain.usecase.stronglevel

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

/**
 * Broker server clock rule. Many FX brokers run on UTC+2 in winter and
 * UTC+3 in summer (European DST). The offset must be known explicitly: a wrong
 * offset silently produces wrong daily and H4 levels, so [Unknown] blocks
 * signals until the user sets it.
 */
sealed class BrokerOffset {
    /** Fixed offset in minutes east of UTC (for example +120 for UTC+2). */
    data class Fixed(val offsetMinutes: Int) : BrokerOffset()

    /**
     * European server clock: UTC+2 in winter, UTC+3 while EU summer time is in
     * force (last Sunday of March 01:00 UTC to last Sunday of October 01:00 UTC).
     */
    data class EuropeDaylight(
        val winterOffsetMinutes: Int = 120,
        val summerOffsetMinutes: Int = 180,
    ) : BrokerOffset()

    /** Offset not configured or not verified. Signals stay blocked. */
    data object Unknown : BrokerOffset()
}

/**
 * Pure UTC <-> broker-time conversion for M1 candle timestamps.
 *
 * All inputs and outputs are epoch milliseconds. Broker timestamps are treated
 * as "local wall clock" encoded in epoch milliseconds shifted by the offset.
 */
object BrokerTime {
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 3_600_000L

    /** True while EU summer time is in force at the given UTC instant. */
    fun isEuropeSummerTime(utcMs: Long): Boolean {
        val utc = Instant.ofEpochMilli(utcMs).atZone(ZoneOffset.UTC)
        val year = utc.year
        val marchStart = lastSunday(year, 3).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + HOUR_MS
        val octoberEnd = lastSunday(year, 10).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + HOUR_MS
        return utcMs >= marchStart && utcMs < octoberEnd
    }

    private fun lastSunday(year: Int, month: Int): LocalDate {
        val lastDay = LocalDate.of(year, month, 1).with(TemporalAdjusters.lastDayOfMonth())
        return lastDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
    }

    /** Broker offset (minutes east of UTC) at a given UTC instant, or null when unknown. */
    fun offsetMinutesAt(utcMs: Long, rule: BrokerOffset): Int? = when (rule) {
        is BrokerOffset.Unknown -> null
        is BrokerOffset.Fixed -> rule.offsetMinutes
        is BrokerOffset.EuropeDaylight ->
            if (isEuropeSummerTime(utcMs)) rule.summerOffsetMinutes else rule.winterOffsetMinutes
    }

    /**
     * Convert a broker server timestamp to UTC.
     *
     * Returns null when the offset is unknown, or when the broker timestamp
     * falls inside the spring-forward gap and therefore never existed.
     * In the autumn overlap (the repeated hour) the earlier UTC instant is
     * returned; the duplicate/out-of-order filter drops the repeated candles.
     */
    fun brokerToUtcMs(brokerTimeMs: Long, rule: BrokerOffset): Long? = when (rule) {
        is BrokerOffset.Unknown -> null
        is BrokerOffset.Fixed -> brokerTimeMs - rule.offsetMinutes * MINUTE_MS
        is BrokerOffset.EuropeDaylight -> {
            val candidates = intArrayOf(rule.winterOffsetMinutes, rule.summerOffsetMinutes)
                .map { brokerTimeMs - it * MINUTE_MS }
                .filter { utc -> offsetMinutesAt(utc, rule) != null && utc + offsetMinutesAt(utc, rule)!! * MINUTE_MS == brokerTimeMs }
                .sorted()
            candidates.firstOrNull()
        }
    }

    /** Convert a UTC timestamp to the broker server clock. */
    fun utcToBrokerMs(utcMs: Long, rule: BrokerOffset): Long? {
        val offset = offsetMinutesAt(utcMs, rule) ?: return null
        return utcMs + offset * MINUTE_MS
    }
}
