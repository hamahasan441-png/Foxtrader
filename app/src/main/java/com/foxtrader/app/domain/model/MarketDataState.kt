package com.foxtrader.app.domain.model

/**
 * Live data state of a market-data feed. Cached, stale and delayed prices are
 * never shown as live prices, and only [LIVE] data may authorise actionable
 * live signals.
 */
enum class MarketDataState(val label: String, val actionable: Boolean) {
    LIVE("LIVE", true),
    CONNECTING("CONNECTING", false),
    RECONNECTING("RECONNECTING", false),
    DELAYED("DELAYED", false),
    STALE("STALE", false),
    CACHED("CACHED", false),
    OFFLINE("OFFLINE", false),
    ERROR("ERROR", false),
}

/**
 * Freshness classifier for closed-bar feeds. It uses the close time of the
 * newest closed bar, the bar length and the result of the latest fetch.
 * Instrument sessions and exchange calendars are not available in the app, so
 * a closed market shows up as [MarketDataState.STALE] instead of LIVE.
 */
object MarketDataStateClassifier {
    const val DEFAULT_GRACE_MS = 5_000L

    fun classify(
        nowMs: Long,
        lastClosedBarCloseMs: Long?,
        barMs: Long,
        fetchFailed: Boolean,
        fromCache: Boolean,
        hasData: Boolean,
        graceMs: Long = DEFAULT_GRACE_MS,
    ): MarketDataState {
        if (!hasData) return if (fetchFailed) MarketDataState.ERROR else MarketDataState.CONNECTING
        if (fetchFailed) return if (fromCache) MarketDataState.CACHED else MarketDataState.STALE
        if (fromCache) return MarketDataState.CACHED
        if (barMs <= 0L || lastClosedBarCloseMs == null) return MarketDataState.STALE
        val age = (nowMs - lastClosedBarCloseMs).coerceAtLeast(0L)
        return when {
            age <= barMs + graceMs -> MarketDataState.LIVE
            age <= barMs * 3 + graceMs -> MarketDataState.DELAYED
            else -> MarketDataState.STALE
        }
    }

    fun ageMs(nowMs: Long, lastClosedBarCloseMs: Long?): Long =
        if (lastClosedBarCloseMs == null) 0L else (nowMs - lastClosedBarCloseMs).coerceAtLeast(0L)

    fun ageLabel(ageMs: Long): String = when {
        ageMs < 60_000L -> "${ageMs / 1000}s"
        ageMs < 3_600_000L -> "${ageMs / 60_000L}m"
        ageMs < 86_400_000L -> "${ageMs / 3_600_000L}h"
        else -> "${ageMs / 86_400_000L}d"
    }
}
