package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.StrategySignal
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.signalintel.SignalSeriesIntegrity
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import javax.inject.Inject
import javax.inject.Singleton

/** Where a series comes from. Different scopes never share state. */
enum class SnrScope { LIVE, REPLAY, SCANNER }

/**
 * SNR OMEGA: support and resistance zones, what price does at them, and the
 * setups that follow.
 *
 * [analyze] gives the same answer as folding the bars one at a time from
 * scratch. It is fast on a live chart only because the previous fold is
 * remembered and continued when the new list extends it; any other list is
 * recomputed from its beginning.
 */
@Singleton
class SnrOmegaEngine @Inject constructor() {

    private data class Key(
        val scope: SnrScope,
        val provider: String,
        val symbol: String,
        val timeframe: Timeframe,
        val config: SnrOmegaConfig,
        val tickSize: Double?,
    )

    /** One series. Its own lock, so a long scan never makes the live chart wait. */
    private class Slot {
        var cached: Cached? = null
    }

    private class Cached(val session: SnrOmegaSession) {
        /** Fingerprint of every bar the session has consumed, oldest first. */
        var prints = LongArray(1_024)
        var times = LongArray(1_024)
        var size = 0

        fun note(bar: Candle) {
            if (size == prints.size) {
                prints = prints.copyOf(size * 2)
                times = times.copyOf(size * 2)
            }
            prints[size] = fingerprint(bar)
            times[size] = bar.timestamp
            size++
        }
    }

    private val lock = Any()
    private val cache = object : LinkedHashMap<Key, Slot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Slot>?): Boolean = size > MAX_SESSIONS
    }

    /**
     * @param candles closed bars only, oldest first.
     * @param checkpoint called regularly during long folds; throw from it to cancel.
     */
    @Suppress("LongParameterList")
    fun analyze(
        symbol: String,
        provider: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        config: SnrOmegaConfig = SnrOmegaConfig(),
        scope: SnrScope = SnrScope.LIVE,
        tickSize: Double? = null,
        checkpoint: () -> Unit = {},
    ): SnrOmegaAnalysis {
        val integrity = SignalSeriesIntegrity.validate(candles, MIN_BARS)
        if (!integrity.valid) {
            val reason = if (candles.size < MIN_BARS) SnrRejection.WARM_UP else SnrRejection.INVALID_DATA
            return SnrOmegaAnalysis.empty(symbol, provider, timeframe, reason, integrity.reason ?: reason.label)
        }
        val tick = tickSize?.takeIf { it.isFinite() && it > 0.0 }
        val key = Key(scope, provider, symbol, timeframe, config.engineKey(), tick)
        val slot = synchronized(lock) { cache.getOrPut(key) { Slot() } }
        synchronized(slot) {
            val known = slot.cached
            val resume = known?.let { resumeFrom(it, candles) } ?: -1
            val entry = if (known != null && resume >= 0) {
                known
            } else {
                Cached(SnrOmegaSession(symbol, provider, timeframe, config, tick)).also { slot.cached = it }
            }
            for (i in max0(resume) until candles.size) {
                if (i % CHECKPOINT_EVERY == 0) checkpoint()
                val bar = candles[i]
                if (entry.session.append(bar) == SnrOmegaSession.Append.ACCEPTED) entry.note(bar)
            }
            return entry.session.analysis()
        }
    }

    /**
     * Index of the first bar the session has not consumed, or -1 when the list
     * is not a continuation of what it has seen.
     *
     * The list may have lost bars from its front, because charts trim old
     * history. It may not have gained any there, nor changed any it kept.
     */
    private fun resumeFrom(known: Cached, candles: List<Candle>): Int {
        if (known.size == 0) return 0
        val at = known.times.binarySearch(candles.first().timestamp, 0, known.size)
        if (at < 0) return -1
        val overlap = known.size - at
        if (overlap > candles.size) return -1
        for (i in 0 until overlap) if (fingerprint(candles[i]) != known.prints[at + i]) return -1
        return overlap
    }

    /** Forget everything, for example after the stored history was replaced. */
    fun reset() = synchronized(lock) { cache.clear() }

    /**
     * The engine as a backtest strategy.
     *
     * One fold replayed by timestamp. That is legitimate because the fold cannot
     * see past the bar it is on, and it is what keeps a year of M5 bars usable.
     */
    @Suppress("LongParameterList")
    fun backtestFunction(
        symbol: String,
        provider: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        config: SnrOmegaConfig = SnrOmegaConfig(),
        tickSize: Double? = null,
        checkpoint: () -> Unit = {},
    ): (List<Candle>, Int) -> StrategySignal? {
        if (!SignalSeriesIntegrity.validate(candles, MIN_BARS).valid) return { _, _ -> null }
        val session = SnrOmegaSession(symbol, provider, timeframe, config, tickSize, SnrRetention.UNLIMITED)
        candles.forEachIndexed { i, bar ->
            if (i % CHECKPOINT_EVERY == 0) checkpoint()
            session.append(bar)
        }
        val byTime = session.analysis().signals.associateBy { it.timestamp }
        return { visible, index ->
            visible.getOrNull(index)?.let { byTime[it.timestamp] }?.let { signal ->
                StrategySignal(
                    index = index,
                    timestamp = signal.timestamp,
                    direction = signal.direction,
                    entry = signal.entry,
                    stopLoss = signal.stopLoss,
                    takeProfit = signal.takeProfit,
                    confidence = signal.evidence,
                    setupType = "SNR OMEGA ${signal.setup.label}",
                )
            }
        }
    }

    private fun max0(v: Int) = if (v < 0) 0 else v

    companion object {
        const val MIN_BARS = 50
        private const val MAX_SESSIONS = 12
        private const val CHECKPOINT_EVERY = 256

        private fun fingerprint(bar: Candle): Long {
            var hash = bar.timestamp
            hash = hash * 31 + bar.open.toRawBits()
            hash = hash * 31 + bar.high.toRawBits()
            hash = hash * 31 + bar.low.toRawBits()
            hash = hash * 31 + bar.close.toRawBits()
            hash = hash * 31 + bar.volume.toRawBits()
            return hash
        }

        private fun LongArray.binarySearch(value: Long, from: Int, to: Int): Int =
            java.util.Arrays.binarySearch(this, from, to, value)
    }
}
