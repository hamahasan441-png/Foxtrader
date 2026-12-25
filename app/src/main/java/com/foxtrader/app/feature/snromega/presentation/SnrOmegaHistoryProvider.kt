package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.signalintel.ConfirmedBarPolicy
import com.foxtrader.app.domain.usecase.snromega.SnrHistoryWindow
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

data class SnrSeriesKey(val provider: String, val symbol: String, val timeframe: Timeframe)

/** What is known about one series right now. */
sealed interface SnrHistory {
    /** Nothing loaded yet, or bars are missing: [SnrOmegaHistoryProvider.load] is due. */
    data object Needed : SnrHistory

    /** The provider could not deliver. [candles] are what the caller already had. */
    data class Short(val candles: List<Candle>, val reason: String, val retryDue: Boolean) : SnrHistory

    data class Ready(val candles: List<Candle>) : SnrHistory
}

/**
 * Deep closed history for SNR OMEGA, shared by the chart, replay and the scanner.
 *
 * Loading and reading are separate on purpose. A chart frame is computed on
 * every tick and must never wait for the network, so [current] only ever looks
 * at memory; [load] runs beside it and the chart recomputes when it returns.
 *
 * Generated sample candles are refused: a zone found in invented prices would
 * look exactly like a real one.
 */
@Singleton
class SnrOmegaHistoryProvider @Inject constructor(
    private val repository: MarketRepository,
    private val preferences: AppPreferences,
) {
    private class Entry {
        val loading = Mutex()
        @Volatile var candles: List<Candle> = emptyList()
        @Volatile var gap = false
        @Volatile var failure: String? = null
        @Volatile var attemptedAt: Long? = null
    }

    private val lock = Any()
    private val entries = object : LinkedHashMap<SnrSeriesKey, Entry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SnrSeriesKey, Entry>?): Boolean = size > MAX_SERIES
    }

    private fun entry(key: SnrSeriesKey): Entry = synchronized(lock) { entries.getOrPut(key) { Entry() } }

    /** History for [key], continued with the [closed] bars the caller holds. No I/O. */
    fun current(key: SnrSeriesKey, closed: List<Candle>, now: Long = System.currentTimeMillis()): SnrHistory {
        val entry = entry(key)
        synchronized(entry) {
            if (entry.candles.isNotEmpty()) {
                val extended = SnrHistoryWindow.extend(entry.candles, closed)
                entry.gap = extended.gap
                if (extended.candles !== entry.candles) {
                    entry.candles = SnrHistoryWindow.roll(extended.candles, key.timeframe)
                }
                if (!entry.gap) return SnrHistory.Ready(entry.candles)
            }
            // A gap right after a download means this feed and the history do not join up.
            val attempted = entry.attemptedAt
            val waiting = attempted != null && now - attempted < RETRY_AFTER_MS
            val reason = entry.failure ?: "History does not join the chart".takeIf { waiting }
            return if (reason == null) SnrHistory.Needed else SnrHistory.Short(closed, reason, retryDue = !waiting)
        }
    }

    /** Bars replay may see. Never loads and never changes what the live chart uses. */
    fun atReplayClock(key: SnrSeriesKey, visible: List<Candle>): List<Candle> =
        SnrHistoryWindow.replay(entry(key).candles, visible)

    /** Fetch what is missing. Concurrent calls for one series share a single download. */
    suspend fun load(key: SnrSeriesKey, now: Long = System.currentTimeMillis()) {
        val entry = entry(key)
        if (!entry.loading.tryLock()) {
            entry.loading.withLock { }
            return
        }
        try {
            entry.attemptedAt = now
            val loaded = download(key, entry.candles, now)
            synchronized(entry) {
                entry.candles = loaded
                entry.gap = false
                entry.failure = null
            }
        } catch (cancel: CancellationException) {
            entry.attemptedAt = null
            throw cancel
        } catch (e: Exception) {
            entry.failure = e.message?.takeIf { it.isNotBlank() } ?: "History could not be loaded"
        } finally {
            entry.loading.unlock()
        }
    }

    private suspend fun download(key: SnrSeriesKey, known: List<Candle>, now: Long): List<Candle> {
        val barMillis = key.timeframe.minutes * 60_000L
        val start = SnrHistoryWindow.startFor(now, key.timeframe)
        // From the newest bar back until the known bars, or the window start, are reached.
        val floor = known.lastOrNull()?.timestamp ?: start
        val pages = ArrayList<List<Candle>>()
        var before = now
        while (pages.size < MAX_PAGES && before > floor) {
            val wanted = ((before - floor) / barMillis + OVERLAP).coerceIn(MIN_PAGE, MAX_PAGE)
            val page = fetch(key, before, wanted.toInt())
            // A failed first page is a failure; a failed older one just ends the history earlier.
            val sourced = if (pages.isEmpty()) page.getOrThrow() else page.getOrNull() ?: break
            check(!sourced.isSynthetic) { "Sample data is not analysed" }
            // The repository always asks the selected provider. After a switch in
            // mid-download the next page would come from another market feed.
            check(preferences.dataProvider.value.name == key.provider) { "The data provider changed" }
            val bars = sourced.candles.filter { it.timestamp < before }.sortedBy { it.timestamp }
            if (bars.isEmpty()) break
            pages += bars
            before = bars.first().timestamp
        }
        val fresh = pages.asReversed().flatten().distinctBy { it.timestamp }
        val closed = fresh.subList(0, ConfirmedBarPolicy.latestConfirmedIndex(fresh, key.timeframe, now) + 1)
        // If the pages never reached the known bars, joining them would hide a hole.
        val joinable = known.isNotEmpty() && before <= known.last().timestamp
        val result = if (joinable) SnrHistoryWindow.roll(SnrHistoryWindow.extend(known, closed).candles, key.timeframe)
        else SnrHistoryWindow.align(closed, key.timeframe)
        check(result.size >= SnrOmegaEngine.MIN_BARS) { "Only ${result.size} closed candles available" }
        return result
    }

    /** One retry, because a page lost to a hiccup would shorten the history until the next start. */
    private suspend fun fetch(key: SnrSeriesKey, before: Long, limit: Int): Result<SourcedCandles> {
        val first = repository.loadOlderCandles(key.symbol, key.timeframe, before, limit)
        return if (first.isSuccess) first else repository.loadOlderCandles(key.symbol, key.timeframe, before, limit)
    }

    /** Forget everything, for example when the data provider changes. */
    fun clear() = synchronized(lock) { entries.clear() }

    private companion object {
        const val MAX_SERIES = 6
        const val MAX_PAGES = 12
        const val MIN_PAGE = 50L
        const val MAX_PAGE = 5_000L
        const val OVERLAP = 5L
        const val RETRY_AFTER_MS = 60_000L
    }
}
