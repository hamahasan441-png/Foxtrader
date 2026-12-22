package com.foxtrader.app.domain.usecase.stronglevel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin "Strong Level Breakout + POI" engine.
 *
 * No Android dependencies: it runs on the JVM in unit tests and off the main
 * thread in the app.
 *
 * Processing model:
 * - Candles are fed one closed M1 candle at a time in UTC.
 * - History replay and live updates use the same [feedClosedCandle] path, so
 *   batch and incremental runs are identical by construction.
 * - A level state-machine step for minute `j` is evaluated when minute `j+1`
 *   closes. That matches `reference.py` (`range(active_from, n - 1)`): the
 *   newest minute is never evaluated as a touch until the next minute arrives.
 * - Entry, SL and TP are frozen at creation; nothing is deleted or changed.
 */
class StrongLevelEngine internal constructor(
    private val state: EngineState,
) {
    val symbol: String get() = state.symbol
    val config: StrongLevelConfig get() = state.config

    constructor(
        symbol: String = StrongLevelSymbol.DEFAULT.symbol,
        config: StrongLevelConfig = StrongLevelConfig(),
    ) : this(EngineState(symbol, config))

    /** Number of closed M1 candles fed so far. */
    val candleCount: Int get() = state.candleCount

    /** Time of the last candle fed, or null before the first candle. */
    val lastCandleTimeUtcMs: Long? get() = if (state.candleCount == 0) null else state.lastTimeMs

    /** Time of the first candle fed, or null before the first candle. */
    val firstCandleTimeUtcMs: Long? get() = if (state.candleCount == 0) null else state.times.firstOrNull()

    /** Close of the newest closed candle, or NaN before the first candle. */
    val lastClose: Double get() = state.pending?.close ?: Double.NaN

    /** U = Wilder ATR(14) of the last completed M15 bar. NaN before the first one. */
    val currentAtr: Double get() = (state.m15.atr ?: Double.NaN) * config.unitAtrScale

    /**
     * Feed one closed M1 candle (UTC open time, strictly increasing).
     * Returns the events produced by this candle. Duplicate or out-of-order
     * candles are rejected by the data adapter before they reach the engine.
     */
    fun feedClosedCandle(candle: M1Candle): List<StrongLevelEvent> {
        require(candle.timeUtcMs > state.lastTimeMs) {
            "M1 candles must be strictly increasing"
        }
        val events = ArrayList<StrongLevelEvent>()
        val k = state.candleCount
        state.times.add(candle.timeUtcMs)

        // 1) Finalize every timeframe bar that closes at or before this candle.
        val m15Closed = state.m15.add(candle)
        val h1Closed = state.h1.add(candle)
        val h4Closed = state.h4.add(candle)
        val dayClosed = state.daily.add(candle)
        val uAtCandle = currentAtr

        // 2) New POIs from finalized timeframe bars (order M15 -> H1 -> H4 like reference.py).
        if (m15Closed) detectPoi(state.m15, k, candle.timeUtcMs, events)
        if (h1Closed) detectPoi(state.h1, k, candle.timeUtcMs, events)
        if (h4Closed) detectPoi(state.h4, k, candle.timeUtcMs, events)

        // 3) New levels from finalized H4 / daily bars (pivot needs k bars on the right).
        if (h4Closed) detectH4Levels(k, candle.timeUtcMs, uAtCandle, events)
        if (dayClosed) detectDailyLevels(k, candle.timeUtcMs, uAtCandle, events)

        // 4) Advance first-touch / invalidation of every active POI with this candle.
        updatePois(candle, k, events)

        // 5) Evaluate the deferred level state machine for the previous minute j = k - 1.
        val pending = state.pending
        if (pending != null) {
            evaluateLevelsAt(pending, events)
        }

        // 6) Follow-up of the open accepted signal on this candle.
        if (pending != null) {
            advanceOpenTrade(candle, k, events)
        }

        // 7) Remember this candle as pending; its touch is evaluated on the next close.
        state.pending = PendingCandle(
            index = k,
            timeMs = candle.timeUtcMs,
            open = candle.open,
            high = candle.high,
            low = candle.low,
            close = candle.close,
            u = uAtCandle,
        )
        state.candleCount = k + 1
        state.lastTimeMs = candle.timeUtcMs
        return events
    }

    /** Feed a series of closed M1 candles. */
    fun feedClosedCandles(candles: List<M1Candle>): List<StrongLevelEvent> {
        val events = ArrayList<StrongLevelEvent>()
        for (candle in candles) events.addAll(feedClosedCandle(candle))
        return events
    }

    /** All levels created so far, ordered like reference.py: active_from, price, expiry. */
    fun levels(): List<StrongLevel> = state.levels.map { it.toSnapshot() }

    /** All POIs created so far, ordered by timeframe then candle time. */
    fun pois(): List<StrongLevelPoi> {
        val n = state.candleCount
        return state.pois
            .map { it.toSnapshot(n, state.times) }
            .sortedWith(compareBy({ it.timeframe.ordinal }, { it.candleTimeUtcMs }, { it.activeFromUtcMs }))
    }

    /** All signals in creation order (touch minute, then side). */
    fun signals(): List<StrongLevelSignal> = state.signals.map { it.toSnapshot() }

    /** The accepted signal currently open, if any. */
    fun openSignal(): StrongLevelSignal? = state.openTrade?.toSnapshot()

    /**
     * Marks a signal as LATE (found by catch-up after a disconnect or restart).
     * Only the flag changes; time, side, entry, SL and TP stay frozen.
     */
    fun markLate(signalTimeUtcMs: Long, side: SignalSide) {
        state.signals.firstOrNull { it.timeMs == signalTimeUtcMs && it.side == side }?.late = true
    }

    /**
     * "Prepare" alert candidate: an armed level is within 0.5 ATR of the last
     * close, the clear-distance check currently passes, and no signal is open.
     * Uses the newest closed candle as the current price reference.
     */
    fun prepareCandidate(): PrepareCandidate? {
        val pt = state.pending ?: return null
        if (state.openTrade != null) return null
        val u = pt.u
        if (!(u > 0.0)) return null
        for (level in state.levels) {
            val side = level.side
            if (side == 0) continue
            val distance = abs(pt.close - level.price)
            if (distance > 0.5 * u) continue
            val wantDemand = side < 0
            var near: Double? = null
            for (poi in state.pois) {
                if (poi.isDemand != wantDemand) continue
                if (!poi.isFreshAt(pt.index)) continue
                val d = if (side > 0) {
                    if (poi.low > level.price) (poi.low - level.price) / u else null
                } else {
                    if (poi.high < level.price) (level.price - poi.high) / u else null
                }
                if (d != null && (near == null || d < near!!)) near = d
            }
            if (near != null && near!! <= config.clearAtr) continue
            return PrepareCandidate(
                key = level.toSnapshot().key,
                level = level.toSnapshot(),
                side = if (side > 0) SignalSide.BUY else SignalSide.SELL,
                distanceAtr = distance / u,
                poiDistanceAtr = near,
            )
        }
        return null
    }

    /** Signals whose createdAt is after [sinceTimeUtcMs] not needed: simple filter helper for callers. */
    fun signalsSince(timeUtcMs: Long, inclusive: Boolean = false): List<StrongLevelSignal> =
        state.signals.filter { if (inclusive) it.timeMs >= timeUtcMs else it.timeMs > timeUtcMs }
            .map { it.toSnapshot() }

    /**
     * Provisional UI state between candle closes: an armed level that the live
     * price is touching right now. Never confirmed, never persisted as a signal.
     */
    fun provisionalTouch(livePrice: Double): ProvisionalTouch? {
        if (state.pending == null) return null
        for (level in state.levels) {
            val side = level.side
            if (side == 0) continue
            val touched = if (side > 0) livePrice >= level.price else livePrice <= level.price
            if (touched) {
                return ProvisionalTouch(
                    level = level.toSnapshot(),
                    side = if (side > 0) SignalSide.BUY else SignalSide.SELL,
                    livePrice = livePrice,
                    confirmed = false,
                )
            }
        }
        return null
    }

    /** Binary snapshot of the complete engine state (levels, POIs, signals, partial bars). */
    fun snapshotBytes(): ByteArray {
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use {
            it.writeInt(STRONG_LEVEL_SNAPSHOT_VERSION)
            it.writeObject(state)
        }
        return bytes.toByteArray()
    }

    // ---------------------------------------------------------------------
    // Bar finalization handling
    // ---------------------------------------------------------------------

    private fun detectPoi(tf: TfState, activeIndex: Int, activeTimeMs: Long, events: MutableList<StrongLevelEvent>) {
        if (!config.canBuild(tf.tf)) return
        val bars = tf.bars
        val i = bars.size - 1
        if (i < config.poiFirstBar) return
        val atr = tf.atrs
        val disp = bars[i - 1]
        val body = abs(disp.close - disp.open)
        if (body < config.poiBodyAtr * atr[i - 2]) return
        val d = if (disp.close > disp.open) 1 else -1
        val third = bars[i]
        val pre = bars[i - 2]
        val wStart = i - 1 - config.poiBreakBars
        val wEnd = i - 1 // exclusive; reference slice(i-1-10, i-1) = bars i-11 .. i-2
        if (d > 0) {
            var highest = bars[wStart].high
            for (x in wStart + 1 until wEnd) highest = max(highest, bars[x].high)
            if (!(third.low > pre.high && disp.close > highest)) return
        } else {
            var lowest = bars[wStart].low
            for (x in wStart + 1 until wEnd) lowest = min(lowest, bars[x].low)
            if (!(third.high < pre.low && disp.close < lowest)) return
        }
        for (j in i - 2 downTo i - 2 - config.poiLookback + 1) {
            val bar = bars[j]
            if ((bar.close - bar.open) * d < 0) {
                val rec = PoiRec(
                    order = state.pois.size,
                    timeframe = tf.tf,
                    isDemand = d > 0,
                    low = bar.low,
                    high = bar.high,
                    candleTimeMs = bar.startMs,
                    activeIndex = activeIndex,
                    activeTimeMs = activeTimeMs,
                    lifeBars = config.poiLifeM1Bars(tf.tf),
                )
                state.pois.add(rec)
                events.add(StrongLevelEvent.PoiActivated(rec.toSnapshot(state.candleCount, state.times)))
                break
            }
        }
    }

    private fun detectH4Levels(activeIndex: Int, activeTimeMs: Long, u: Double, events: MutableList<StrongLevelEvent>) {
        val bars = state.h4.bars
        val m = bars.size - 1
        val p = m - config.h4PivotBars
        if (p < config.h4PivotBars) return
        val pivot = bars[p]
        if (pivot.high > maxHigh(bars, p - config.h4PivotBars, p) &&
            pivot.high >= maxHigh(bars, p + 1, p + config.h4PivotBars + 1)
        ) {
            addLevelIfUsable(LevelSource.H4, PivotKind.HIGH, pivot.high, pivot.startMs, activeIndex, activeTimeMs, config.h4ExpiryMinutes, u, events)
        }
        if (pivot.low < minLow(bars, p - config.h4PivotBars, p) &&
            pivot.low <= minLow(bars, p + 1, p + config.h4PivotBars + 1)
        ) {
            addLevelIfUsable(LevelSource.H4, PivotKind.LOW, pivot.low, pivot.startMs, activeIndex, activeTimeMs, config.h4ExpiryMinutes, u, events)
        }
    }

    private fun detectDailyLevels(activeIndex: Int, activeTimeMs: Long, u: Double, events: MutableList<StrongLevelEvent>) {
        val bars = state.daily.bars
        val m = bars.size - 1
        val p = m - config.dailyPivotBars
        if (p < config.dailyPivotBars) return
        val pivot = bars[p]
        if (pivot.high > maxDailyHigh(bars, p - config.dailyPivotBars, p) &&
            pivot.high >= maxDailyHigh(bars, p + 1, p + config.dailyPivotBars + 1)
        ) {
            addLevelIfUsable(LevelSource.D1, PivotKind.HIGH, pivot.high, pivot.startMs, activeIndex, activeTimeMs, config.dailyExpiryMinutes, u, events)
        }
        if (pivot.low < minDailyLow(bars, p - config.dailyPivotBars, p) &&
            pivot.low <= minDailyLow(bars, p + 1, p + config.dailyPivotBars + 1)
        ) {
            addLevelIfUsable(LevelSource.D1, PivotKind.LOW, pivot.low, pivot.startMs, activeIndex, activeTimeMs, config.dailyExpiryMinutes, u, events)
        }
    }

    private fun addLevelIfUsable(
        source: LevelSource,
        kind: PivotKind,
        price: Double,
        pivotTimeMs: Long,
        activeIndex: Int,
        activeTimeMs: Long,
        expiryMinutes: Int,
        u: Double,
        events: MutableList<StrongLevelEvent>,
    ) {
        if (!(u > 0.0)) return
        val rec = LevelRec(source, kind, price, pivotTimeMs, activeIndex, activeTimeMs, expiryMinutes)
        // Insert in reference order: active_from, price, expiry. New levels share activeIndex.
        var pos = state.levels.size
        while (pos > 0) {
            val prev = state.levels[pos - 1]
            val cmp = compareValuesBy(prev, rec, { it.activeIndex }, { it.price }, { it.expiryMinutes })
            if (cmp <= 0) break
            pos--
        }
        state.levels.add(pos, rec)
        events.add(StrongLevelEvent.LevelActivated(rec.toSnapshot()))
    }

    private fun updatePois(candle: M1Candle, k: Int, events: MutableList<StrongLevelEvent>) {
        for (poi in state.pois) {
            if (poi.activeIndex > k) continue
            if (k >= poi.activeIndex + poi.lifeBars) continue
            val touched = if (poi.isDemand) candle.low <= poi.high else candle.high >= poi.low
            if (touched && poi.hitIndex < 0) {
                poi.hitIndex = k
                events.add(StrongLevelEvent.PoiFirstTouched(poi.toSnapshot(state.candleCount + 1, state.times)))
            }
            val bad = if (poi.isDemand) candle.close < poi.low else candle.close > poi.high
            if (bad && poi.badIndex < 0) poi.badIndex = k
        }
    }

    // ---------------------------------------------------------------------
    // Level state machine + signal creation (for deferred minute j)
    // ---------------------------------------------------------------------

    private fun evaluateLevelsAt(pt: PendingCandle, events: MutableList<StrongLevelEvent>) {
        val j = pt.index
        val touches = ArrayList<TouchCandidate>()
        for (level in state.levels) {
            if (level.activeIndex > j) continue
            if (level.state == LevelState.CONSUMED || level.state == LevelState.EXPIRED) continue
            if (pt.timeMs - level.activeTimeMs > level.expiryMinutes * MINUTE_MS) {
                val previous = level.state
                level.state = LevelState.EXPIRED
                events.add(StrongLevelEvent.LevelStateChanged(level.toSnapshot(), previous))
                continue
            }
            val p = level.price
            val side = level.side
            if ((side > 0 && pt.high >= p) || (side < 0 && pt.low <= p)) {
                val gap = if (side > 0) pt.open > p else pt.open < p
                if (!gap) touches.add(TouchCandidate(side, level))
                val previous = level.state
                level.side = 0
                level.state = LevelState.CONSUMED
                events.add(StrongLevelEvent.LevelStateChanged(level.toSnapshot(), previous))
                continue
            }
            if (side == 0) {
                val previous = level.state
                when {
                    pt.close <= p - config.armAtr * pt.u -> {
                        level.side = 1
                        level.state = LevelState.ARMED_BUY
                        events.add(StrongLevelEvent.LevelStateChanged(level.toSnapshot(), previous))
                    }
                    pt.close >= p + config.armAtr * pt.u -> {
                        level.side = -1
                        level.state = LevelState.ARMED_SELL
                        events.add(StrongLevelEvent.LevelStateChanged(level.toSnapshot(), previous))
                    }
                }
            }
        }
        if (touches.isEmpty()) return
        // reference.py sorts touches by (time, side): SELL (-1) before BUY (+1).
        touches.sortBy { it.side }
        val seen = HashSet<Int>()
        for (candidate in touches) {
            if (!seen.add(candidate.side)) continue
            createSignal(candidate.side, candidate.level, pt, events)
        }
    }

    private fun createSignal(side: Int, level: LevelRec, pt: PendingCandle, events: MutableList<StrongLevelEvent>) {
        val j = pt.index
        val p = level.price
        val u = pt.u
        val wantDemand = side < 0
        var near: Double? = null
        for (poi in state.pois) {
            if (poi.isDemand != wantDemand) continue
            if (!poi.isFreshAt(j)) continue
            val d = if (side > 0) {
                if (poi.low > p) (poi.low - p) / u else null
            } else {
                if (poi.high < p) (p - poi.high) / u else null
            }
            if (d != null && (near == null || d < near!!)) near = d
        }
        val minute = minuteOfDayUtc(pt.timeMs)
        var status = when {
            config.isBlackout(minute) -> SignalStatus.BLACKOUT
            near != null && near!! <= config.clearAtr -> SignalStatus.OPPOSING_POI
            else -> SignalStatus.OK
        }
        if (status == SignalStatus.OK) {
            // CONCURRENT when an earlier accepted signal is still open at minute j
            // (or closed exactly on minute j: reference.py uses `i0 <= free`).
            if (state.openTrade != null || state.lastExitIndex == j) {
                status = SignalStatus.CONCURRENT
            }
        }
        val sl = p - side * config.slAtr * u
        val tp = p + side * config.slAtr * config.rr * u
        val rec = SignalRec(
            symbol = state.symbol,
            timeMs = pt.timeMs,
            side = if (side > 0) SignalSide.BUY else SignalSide.SELL,
            level = p,
            source = level.source,
            pivotTimeMs = level.pivotTimeMs,
            atr = u,
            poiDistanceAtr = near,
            status = status,
            entry = p,
            sl = sl,
            tp = tp,
            entryIndex = j,
        )
        state.signals.add(rec)
        if (status != SignalStatus.OK) {
            events.add(StrongLevelEvent.SignalEmitted(rec.toSnapshot()))
            return
        }
        rec.taken = true
        state.openTrade = rec
        events.add(StrongLevelEvent.SignalEmitted(rec.toSnapshot()))

        // Entry-candle stop check (i == i0): target is never counted on the entry candle.
        val d = side
        val stopHit = d * ((if (d > 0) pt.low else pt.high) - rec.sl) <= 0.0
        if (stopHit) {
            closeTrade(rec, pt.timeMs, rec.sl, ExitReason.SL, j, events)
        }
    }

    private fun advanceOpenTrade(candle: M1Candle, k: Int, events: MutableList<StrongLevelEvent>) {
        val rec = state.openTrade ?: return
        val exit = exitOnCandle(
            side = rec.side,
            signalTimeUtcMs = rec.timeMs,
            sl = rec.sl,
            tp = rec.tp,
            candle = candle,
            afterEntryCandle = k > rec.entryIndex,
            maxHoldMinutes = config.maxHoldMinutes,
        ) ?: return
        closeTrade(rec, candle.timeUtcMs, exit.price, exit.reason, k, events)
    }

    private fun closeTrade(rec: SignalRec, exitTimeMs: Long, px: Double, why: ExitReason, exitIndex: Int, events: MutableList<StrongLevelEvent>) {
        val d = if (rec.side == SignalSide.BUY) 1 else -1
        rec.exitTimeMs = exitTimeMs
        rec.exitPrice = px
        rec.exitReason = why
        rec.rGross = d * (px - rec.entry) / (config.slAtr * rec.atr)
        state.lastExitIndex = exitIndex
        state.openTrade = null
        events.add(StrongLevelEvent.SignalClosed(rec.toSnapshot()))
    }

    private data class TouchCandidate(val side: Int, val level: LevelRec)

    private fun maxHigh(bars: List<OhlcBar>, fromInclusive: Int, toExclusive: Int): Double {
        var v = bars[fromInclusive].high
        for (x in fromInclusive + 1 until toExclusive) v = max(v, bars[x].high)
        return v
    }

    private fun minLow(bars: List<OhlcBar>, fromInclusive: Int, toExclusive: Int): Double {
        var v = bars[fromInclusive].low
        for (x in fromInclusive + 1 until toExclusive) v = min(v, bars[x].low)
        return v
    }

    private fun maxDailyHigh(bars: List<DailyBar>, fromInclusive: Int, toExclusive: Int): Double {
        var v = bars[fromInclusive].high
        for (x in fromInclusive + 1 until toExclusive) v = max(v, bars[x].high)
        return v
    }

    private fun minDailyLow(bars: List<DailyBar>, fromInclusive: Int, toExclusive: Int): Double {
        var v = bars[fromInclusive].low
        for (x in fromInclusive + 1 until toExclusive) v = min(v, bars[x].low)
        return v
    }

    companion object {
        internal const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 86_400_000L

        /** Exit of an accepted signal on one candle: why it closed and at what price. */
        internal data class Exit(val reason: ExitReason, val price: Double)

        /**
         * The exit rule for an accepted signal on one M1 candle (reference.py follow-up).
         * The engine uses it for its own open trade, and the controller uses it for
         * a stored open trade that a rebuilt engine no longer tracks, so both close
         * the same way. On the entry candle only the stop counts.
         */
        internal fun exitOnCandle(
            side: SignalSide,
            signalTimeUtcMs: Long,
            sl: Double,
            tp: Double,
            candle: M1Candle,
            afterEntryCandle: Boolean,
            maxHoldMinutes: Int,
        ): Exit? {
            val d = if (side == SignalSide.BUY) 1 else -1
            var exit: Exit? = null
            if (afterEntryCandle && candle.timeUtcMs - signalTimeUtcMs >= maxHoldMinutes * MINUTE_MS) {
                exit = Exit(ExitReason.TIME, candle.open)
            }
            val stopLevel = if (d > 0) candle.low else candle.high
            if (d * (stopLevel - sl) <= 0.0) {
                val px = if (afterEntryCandle && d * (candle.open - sl) < 0.0) candle.open else sl
                exit = Exit(ExitReason.SL, px)
            } else if (afterEntryCandle) {
                val targetLevel = if (d > 0) candle.high else candle.low
                if (d * (targetLevel - tp) >= 0.0) exit = Exit(ExitReason.TP, tp)
            }
            return exit
        }

        /** Restore an engine from bytes produced by [snapshotBytes]. */
        fun fromSnapshotBytes(bytes: ByteArray): StrongLevelEngine {
            ObjectInputStream(ByteArrayInputStream(bytes)).use { input ->
                val version = input.readInt()
                require(version == STRONG_LEVEL_SNAPSHOT_VERSION) { "Unknown snapshot version $version" }
                val state = input.readObject() as EngineState
                return StrongLevelEngine(state)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Serializable internal state
    // ---------------------------------------------------------------------

    internal data class OhlcBar(
        val startMs: Long,
        val endMs: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
    ) : Serializable

    internal data class DailyBar(
        val startMs: Long,
        val endMs: Long,
        val high: Double,
        val low: Double,
        val count: Int,
    ) : Serializable

    internal class TfState(val tf: PoiTimeframe, val atrPeriod: Int = 14) : Serializable {
        var curKey: Long = Long.MIN_VALUE
        var hasCur: Boolean = false
        var curOpen: Double = 0.0
        var curHigh: Double = 0.0
        var curLow: Double = 0.0
        var curClose: Double = 0.0
        val bars: ArrayList<OhlcBar> = ArrayList()
        val atrs: ArrayList<Double> = ArrayList()
        var prevClose: Double? = null
        var atr: Double? = null

        /** Adds the candle; returns true when a timeframe bar was finalized. */
        fun add(candle: M1Candle): Boolean {
            val dur = tf.minutes * 60_000L
            val key = Math.floorDiv(candle.timeUtcMs, dur) * dur
            if (!hasCur) {
                start(key, candle)
                return false
            }
            if (key == curKey) {
                curHigh = max(curHigh, candle.high)
                curLow = min(curLow, candle.low)
                curClose = candle.close
                return false
            }
            val finished = OhlcBar(curKey, curKey + dur, curOpen, curHigh, curLow, curClose)
            start(key, candle)
            bars.add(finished)
            val prev = prevClose ?: finished.close
            val tr = max(finished.high, prev) - min(finished.low, prev)
            val a = if (atr == null) tr else atr!! + (tr - atr!!) / atrPeriod.toDouble()
            atr = a
            prevClose = finished.close
            atrs.add(a)
            return true
        }

        private fun start(key: Long, candle: M1Candle) {
            hasCur = true
            curKey = key
            curOpen = candle.open
            curHigh = candle.high
            curLow = candle.low
            curClose = candle.close
        }
    }

    internal class DailyState(val minDayBars: Int) : Serializable {
        var curKey: Long = Long.MIN_VALUE
        var hasCur: Boolean = false
        var high: Double = 0.0
        var low: Double = 0.0
        var close: Double = 0.0
        var count: Int = 0
        val bars: ArrayList<DailyBar> = ArrayList()

        /** Trading day = 22:00 UTC to 22:00 UTC. Adds the candle; returns true when a valid day was finalized. */
        fun add(candle: M1Candle): Boolean {
            // key = (time + 2h).normalize() : midnight UTC of the calendar day after 22:00 start.
            val key = Math.floorDiv(candle.timeUtcMs + 2 * 3_600_000L, 86_400_000L) * 86_400_000L
            if (!hasCur) {
                start(key, candle)
                return false
            }
            if (key == curKey) {
                high = max(high, candle.high)
                low = min(low, candle.low)
                close = candle.close
                count++
                return false
            }
            val finished = DailyBar(curKey, curKey + 22 * 3_600_000L, high, low, count)
            start(key, candle)
            return if (finished.count >= minDayBars) {
                bars.add(finished)
                true
            } else {
                false
            }
        }

        private fun start(key: Long, candle: M1Candle) {
            hasCur = true
            curKey = key
            high = candle.high
            low = candle.low
            close = candle.close
            count = 1
        }
    }

    internal class LevelRec(
        val source: LevelSource,
        val kind: PivotKind,
        val price: Double,
        val pivotTimeMs: Long,
        val activeIndex: Int,
        val activeTimeMs: Long,
        val expiryMinutes: Int,
    ) : Serializable {
        var state: LevelState = LevelState.ACTIVE
        var side: Int = 0

        fun toSnapshot(): StrongLevel = StrongLevel(
            source = source,
            kind = kind,
            price = price,
            pivotTimeUtcMs = pivotTimeMs,
            activeFromUtcMs = activeTimeMs,
            expiryMinutes = expiryMinutes,
            state = state,
            armedSide = when (side) {
                1 -> SignalSide.BUY
                -1 -> SignalSide.SELL
                else -> null
            },
        )
    }

    internal class PoiRec(
        val order: Int,
        val timeframe: PoiTimeframe,
        val isDemand: Boolean,
        val low: Double,
        val high: Double,
        val candleTimeMs: Long,
        val activeIndex: Int,
        val activeTimeMs: Long,
        val lifeBars: Int,
    ) : Serializable {
        var hitIndex: Int = -1
        var badIndex: Int = -1

        /** Freshness for a signal at minute [j], matching reference.py's `z[4] < i and z[6] >= i and z[7] >= i`. */
        fun isFreshAt(j: Int): Boolean {
            if (activeIndex >= j) return false
            val end = activeIndex + lifeBars
            val inv = if (badIndex >= 0) badIndex else end
            if (inv < j) return false
            val ft = if (hitIndex >= 0 && hitIndex <= inv) hitIndex else Int.MAX_VALUE
            return ft >= j
        }

        fun toSnapshot(n: Int, times: List<Long>): StrongLevelPoi {
            val end = min(n, activeIndex + lifeBars)
            val inv = if (badIndex >= 0) badIndex else end
            val ft = if (hitIndex >= 0 && hitIndex <= inv) hitIndex else n
            val firstTouch = if (ft < n) times[ft] else null
            val invalidated = if (inv < n) times[inv] else null
            return StrongLevelPoi(
                timeframe = timeframe,
                type = if (isDemand) PoiType.DEMAND else PoiType.SUPPLY,
                low = low,
                high = high,
                candleTimeUtcMs = candleTimeMs,
                activeFromUtcMs = activeTimeMs,
                firstTouchUtcMs = firstTouch,
                invalidatedUtcMs = invalidated,
                freshAtEnd = firstTouch == null && invalidated == null,
            )
        }
    }

    internal class SignalRec(
        val symbol: String,
        val timeMs: Long,
        val side: SignalSide,
        val level: Double,
        val source: LevelSource,
        val pivotTimeMs: Long,
        val atr: Double,
        val poiDistanceAtr: Double?,
        val status: SignalStatus,
        val entry: Double,
        val sl: Double,
        val tp: Double,
        val entryIndex: Int,
    ) : Serializable {
        var taken: Boolean = false
        var exitTimeMs: Long? = null
        var exitPrice: Double? = null
        var exitReason: ExitReason? = null
        var rGross: Double? = null
        var late: Boolean = false

        fun toSnapshot(): StrongLevelSignal = StrongLevelSignal(
            symbol = symbol,
            timeUtcMs = timeMs,
            side = side,
            level = level,
            source = source,
            pivotTimeUtcMs = pivotTimeMs,
            atr = atr,
            poiDistanceAtr = poiDistanceAtr,
            status = status,
            entry = entry,
            sl = sl,
            tp = tp,
            taken = taken,
            exitTimeUtcMs = exitTimeMs,
            exitPrice = exitPrice,
            exitReason = exitReason,
            rGross = rGross,
            late = late,
        )
    }

    internal class PendingCandle(
        val index: Int,
        val timeMs: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val u: Double,
    ) : Serializable

    internal class EngineState(val symbol: String, val config: StrongLevelConfig) : Serializable {
        var candleCount: Int = 0
        var lastTimeMs: Long = Long.MIN_VALUE
        val times: ArrayList<Long> = ArrayList()
        val m15: TfState = TfState(PoiTimeframe.M15, config.atrPeriod)
        val h1: TfState = TfState(PoiTimeframe.H1, config.atrPeriod)
        val h4: TfState = TfState(PoiTimeframe.H4, config.atrPeriod)
        val daily: DailyState = DailyState(config.minDayBars)
        val levels: ArrayList<LevelRec> = ArrayList()
        val pois: ArrayList<PoiRec> = ArrayList()
        val signals: ArrayList<SignalRec> = ArrayList()
        var pending: PendingCandle? = null
        var openTrade: SignalRec? = null
        var lastExitIndex: Int = -1
    }
}
