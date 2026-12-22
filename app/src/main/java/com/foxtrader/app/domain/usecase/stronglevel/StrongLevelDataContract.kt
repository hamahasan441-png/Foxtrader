package com.foxtrader.app.domain.usecase.stronglevel

/** Which price stream the engine consumes. Shown in the indicator info panel. */
enum class PriceBasis(val label: String) {
    MID("Mid price (bid + ask) / 2"),
    BID("Bid price only (ask unavailable)"),
}

/**
 * A raw M1 candle from the feed. Prices are bid; asks are optional.
 * [timeMs] is in the source clock selected by the caller ([sourceClockUtc]).
 * When bid and ask are both present on every field, the adapter uses mid price.
 * If any ask is missing, it uses bid everywhere and reports [PriceBasis.BID].
 */
data class RawM1Candle(
    val timeMs: Long,
    val openBid: Double,
    val highBid: Double,
    val lowBid: Double,
    val closeBid: Double,
    val openAsk: Double? = null,
    val highAsk: Double? = null,
    val lowAsk: Double? = null,
    val closeAsk: Double? = null,
)

enum class DroppedCandleReason {
    UNKNOWN_BROKER_OFFSET,
    INVALID_BROKER_TIME,
    DUPLICATE,
    OUT_OF_ORDER,
    IMPOSSIBLE_CANDLE,
}

data class DroppedCandle(val timeMs: Long, val reason: DroppedCandleReason)

/** Implementations log every dropped candle (section 6: "Drop and log"). */
fun interface StrongLevelDropLog {
    fun onDropped(symbol: String, dropped: DroppedCandle)
}

data class AdapterResult(
    val candles: List<M1Candle>,
    val dropped: List<DroppedCandle>,
    val priceBasis: PriceBasis,
    /** True when the broker offset is unknown; signals must stay blocked. */
    val offsetUnknown: Boolean,
)

/**
 * Converts raw feed candles into the engine's data contract:
 * closed M1 UTC candles `(openTimeUtc, open, high, low, close)`, strictly
 * increasing, no duplicates, no impossible bars. Never invents candles.
 */
object StrongLevelCandleAdapter {
    fun adapt(
        symbol: String,
        raw: List<RawM1Candle>,
        brokerOffset: BrokerOffset,
        sourceClockIsUtc: Boolean = false,
        dropLog: StrongLevelDropLog? = null,
    ): AdapterResult {
        val offsetsUnknown = brokerOffset is BrokerOffset.Unknown && !sourceClockIsUtc
        if (offsetsUnknown) {
            val dropped = raw.map { DroppedCandle(it.timeMs, DroppedCandleReason.UNKNOWN_BROKER_OFFSET) }
            dropped.forEach { dropLog?.onDropped(symbol, it) }
            return AdapterResult(emptyList(), dropped, PriceBasis.BID, offsetUnknown = true)
        }
        val useMid = raw.isNotEmpty() && raw.all {
            it.openAsk != null && it.highAsk != null && it.lowAsk != null && it.closeAsk != null
        }
        val basis = if (useMid) PriceBasis.MID else PriceBasis.BID
        val dropped = ArrayList<DroppedCandle>()
        val out = ArrayList<M1Candle>(raw.size)
        var lastUtc = Long.MIN_VALUE
        for (c in raw) {
            val utc = if (sourceClockIsUtc) c.timeMs else BrokerTime.brokerToUtcMs(c.timeMs, brokerOffset)
            if (utc == null) {
                val d = DroppedCandle(c.timeMs, DroppedCandleReason.INVALID_BROKER_TIME)
                dropped.add(d)
                dropLog?.onDropped(symbol, d)
                continue
            }
            val o = price(c.openBid, c.openAsk, useMid)
            val h = price(c.highBid, c.highAsk, useMid)
            val l = price(c.lowBid, c.lowAsk, useMid)
            val cl = price(c.closeBid, c.closeAsk, useMid)
            val impossible = !(o.isFinite() && h.isFinite() && l.isFinite() && cl.isFinite()) ||
                o <= 0.0 || h <= 0.0 || l <= 0.0 || cl <= 0.0 || h < l
            if (impossible) {
                val d = DroppedCandle(c.timeMs, DroppedCandleReason.IMPOSSIBLE_CANDLE)
                dropped.add(d)
                dropLog?.onDropped(symbol, d)
                continue
            }
            if (utc == lastUtc) {
                val d = DroppedCandle(c.timeMs, DroppedCandleReason.DUPLICATE)
                dropped.add(d)
                dropLog?.onDropped(symbol, d)
                continue
            }
            if (utc < lastUtc) {
                val d = DroppedCandle(c.timeMs, DroppedCandleReason.OUT_OF_ORDER)
                dropped.add(d)
                dropLog?.onDropped(symbol, d)
                continue
            }
            lastUtc = utc
            out.add(M1Candle(utc, o, h, l, cl))
        }
        return AdapterResult(out, dropped, basis, offsetUnknown = false)
    }

    private fun price(bid: Double, ask: Double?, useMid: Boolean): Double =
        if (useMid && ask != null) (bid + ask) / 2.0 else bid
}

/**
 * Decides which feed candles are closed and safe to give the engine.
 *
 * A minute candle is closed when the same series already holds a newer candle
 * (the feed has moved on), or when its minute ended at least [DEFAULT_GRACE_MS]
 * ago on the device clock. The newest candle is never trusted on the device
 * clock alone: a clock that runs a few seconds fast would otherwise feed a
 * still-forming candle, and the engine never revisits a candle it consumed.
 */
object StrongLevelClosedCandles {
    const val CANDLE_MS: Long = 60_000L
    const val DEFAULT_GRACE_MS: Long = 10_000L

    fun <T> select(
        candles: List<T>,
        nowMs: Long,
        graceMs: Long = DEFAULT_GRACE_MS,
        candleMs: Long = CANDLE_MS,
        openTimeMs: (T) -> Long,
    ): List<T> {
        if (candles.isEmpty()) return emptyList()
        var newest = Long.MIN_VALUE
        for (c in candles) newest = maxOf(newest, openTimeMs(c))
        return candles.filter { c ->
            val t = openTimeMs(c)
            t > 0L && (t < newest || t + candleMs + graceMs <= nowMs)
        }
    }

    /** Open time of the newest minute that ended at least [graceMs] before [nowMs]. */
    fun lastSurelyClosedOpenTime(nowMs: Long, graceMs: Long = DEFAULT_GRACE_MS): Long =
        Math.floorDiv(nowMs - graceMs, CANDLE_MS) * CANDLE_MS - CANDLE_MS
}

/**
 * The signal history shown to the user: every signal ever recorded, never removed.
 *
 * A signal's first record wins for everything that was shown: time, side, level,
 * status, taken, entry, SL and TP. Its exit is also kept once recorded. A newer
 * copy of the same signal (same symbol, touch minute and side) can only add an
 * outcome that was still missing for a taken signal, or the LATE flag. This
 * keeps old signals fixed even when the engine is rebuilt from a longer or
 * corrected history.
 */
object StrongLevelSignalHistory {
    fun mergeRecord(first: StrongLevelSignal, update: StrongLevelSignal): StrongLevelSignal {
        val withExit = if (first.taken && first.exitReason == null && update.exitReason != null) {
            first.copy(
                exitTimeUtcMs = update.exitTimeUtcMs,
                exitPrice = update.exitPrice,
                exitReason = update.exitReason,
                rGross = update.rGross,
            )
        } else {
            first
        }
        return if (update.late && !withExit.late) withExit.copy(late = true) else withExit
    }

    /** Stored records plus the engine's signals, ordered by touch minute (SELL before BUY). */
    fun merge(stored: List<StrongLevelSignal>, engine: List<StrongLevelSignal>): List<StrongLevelSignal> {
        val byKey = LinkedHashMap<String, StrongLevelSignal>()
        for (s in stored) byKey.putIfAbsent(s.dedupeKey, s)
        for (s in engine) {
            val old = byKey[s.dedupeKey]
            byKey[s.dedupeKey] = if (old == null) s else mergeRecord(old, s)
        }
        return byKey.values.sortedWith(compareBy({ it.timeUtcMs }, { if (it.side == SignalSide.SELL) 0 else 1 }))
    }
}

/** History coverage checks (section 6). */
object StrongLevelHistory {
    private const val DAY_MS = 86_400_000.0

    /** Calendar days spanned by a closed M1 series (first open time to last open time, plus one minute). */
    fun spanDays(candles: List<M1Candle>): Double {
        if (candles.isEmpty()) return 0.0
        val first = candles.first().timeUtcMs
        val last = candles.last().timeUtcMs
        return ((last - first).toDouble() + 60_000.0) / DAY_MS
    }

    fun coverage(candles: List<M1Candle>, config: StrongLevelConfig = StrongLevelConfig()): HistoryCoverage {
        if (candles.isEmpty()) return HistoryCoverage.Insufficient(0.0)
        return coverageSpan(candles.first().timeUtcMs, candles.last().timeUtcMs, config)
    }

    /** Coverage from the first and last closed M1 candle time (UTC ms). */
    fun coverageSpan(
        firstTimeUtcMs: Long,
        lastTimeUtcMs: Long,
        config: StrongLevelConfig = StrongLevelConfig(),
    ): HistoryCoverage {
        if (lastTimeUtcMs < firstTimeUtcMs) return HistoryCoverage.Insufficient(0.0)
        val days = ((lastTimeUtcMs - firstTimeUtcMs).toDouble() + 60_000.0) / DAY_MS
        return when {
            days < config.minHistoryDays -> HistoryCoverage.Insufficient(days)
            days < config.fullHistoryDays -> HistoryCoverage.Partial(days)
            else -> HistoryCoverage.Full(days)
        }
    }

    /** INSUFFICIENT_DATA blocks signals: fewer than 15 days of M1 history. */
    fun allowsSignals(coverage: HistoryCoverage): Boolean = coverage !is HistoryCoverage.Insufficient
}

/** Feed freshness checks (section 6: stale feed > 3 minutes while market is open). */
object StrongLevelFreshness {
    /** Simple market-open check for FX/metals: closed from Friday 21:00 UTC to Sunday 22:00 UTC. */
    fun isMarketOpenUtc(nowUtcMs: Long): Boolean {
        val z = java.time.Instant.ofEpochMilli(nowUtcMs).atZone(java.time.ZoneOffset.UTC)
        val dow = z.dayOfWeek.value // 1 = Monday .. 7 = Sunday
        val minute = z.hour * 60 + z.minute
        return when (dow) {
            5 -> minute < 21 * 60 // Friday closes at 21:00 UTC
            6 -> false // Saturday closed
            7 -> minute >= 22 * 60 // Sunday opens at 22:00 UTC
            else -> true
        }
    }

    fun feedState(
        lastFeedWallClockMs: Long?,
        nowWallClockMs: Long,
        marketOpen: Boolean = isMarketOpenUtc(nowWallClockMs),
        config: StrongLevelConfig = StrongLevelConfig(),
    ): FeedState {
        if (!marketOpen) return FeedState.Live
        if (lastFeedWallClockMs == null) return FeedState.Stale
        val age = nowWallClockMs - lastFeedWallClockMs
        return if (age > config.staleAfterMinutes * 60_000L) FeedState.Stale else FeedState.Live
    }
}
