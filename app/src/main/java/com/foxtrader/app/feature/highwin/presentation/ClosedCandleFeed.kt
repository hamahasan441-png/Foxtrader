package com.foxtrader.app.feature.highwin.presentation

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.MarketDataStateClassifier
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelClosedCandles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private const val MINUTE_MS = 60_000L

/**
 * The closed candles of one timeframe, kept complete, whatever timeframe the
 * chart shows. Shared by the indicators that load their own candles.
 */
internal class ClosedCandleFeed(
    private val repository: MarketRepository,
    private val symbol: String,
    private val timeframe: Timeframe,
    private val capacity: Int,
) {
    @Volatile
    var candles: List<Candle> = emptyList()
        private set

    /** When to ask for older history again after the provider had none or failed. */
    private var olderRetryMs = 0L
    private val barMs = timeframe.minutes * MINUTE_MS
    /** Provenance of the newest page: LIVE from a provider, CACHED from the local store. */
    @Volatile
    private var lastSource: CandleSource? = null

    /** Calls [analyse] whenever the candles changed, until cancelled. */
    suspend fun follow(report: (HighWinSource) -> Unit, analyse: suspend (List<Candle>) -> Unit) {
        var analysed: Pair<Long, Int>? = null
        var pauseMs = MIN_PAUSE_MS
        while (true) {
            var error: String? = null
            val newestMs = candles.lastOrNull()?.timestamp
            try {
                download()
                // Report freshness before analysis so a scan of stale data is never marked LIVE.
                report(sourceNow(error = null))
                val key = candles.lastOrNull()?.let { it.timestamp to candles.size }
                if (key != null && key != analysed) {
                    analyse(candles)
                    analysed = key
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = e.message?.takeIf { it.isNotBlank() } ?: "Candles could not be loaded."
            }
            report(sourceNow(error))
            // A closed market or a failing provider is asked less and less often.
            val newer = candles.lastOrNull()?.timestamp != newestMs
            pauseMs = if (newer) MIN_PAUSE_MS else (pauseMs * 2).coerceAtMost(MAX_PAUSE_MS)
            val dueMs = (candles.lastOrNull()?.timestamp ?: 0L) + 2 * barMs + StrongLevelClosedCandles.DEFAULT_GRACE_MS
            delay(maxOf(dueMs - System.currentTimeMillis(), if (newer) MIN_PAUSE_MS else pauseMs))
        }
    }

    /** Freshness state computed from the newest closed bar and the latest fetch result. */
    private fun sourceNow(error: String?): HighWinSource {
        val now = System.currentTimeMillis()
        val lastClose = candles.lastOrNull()?.let { it.timestamp + barMs }
        val state = MarketDataStateClassifier.classify(
            nowMs = now,
            lastClosedBarCloseMs = lastClose,
            barMs = barMs,
            fetchFailed = error != null,
            fromCache = lastSource == CandleSource.CACHED,
            hasData = candles.isNotEmpty(),
        )
        return HighWinSource(
            candles = candles.size,
            loading = false,
            error = error,
            state = state,
            lastUpdateMs = lastClose ?: 0L,
            ageMs = MarketDataStateClassifier.ageMs(now, lastClose),
        )
    }

    /**
     * All candles the first time, later only what is missing. History pages
     * are used because they leave the chart's own cache alone.
     */
    private suspend fun download() {
        val now = System.currentTimeMillis()
        val missing = (now - (candles.lastOrNull()?.timestamp ?: 0L)) / barMs + OVERLAP
        val page = repository.loadOlderCandles(symbol, timeframe, now, missing.coerceAtMost(PAGE.toLong()).toInt()).getOrThrow()
        check(!page.isSynthetic) { "Sample data is not analysed. Choose a real data provider." }
        lastSource = page.source
        var all = mergeCandles(candles, closedCandles(page, timeframe))
        repeat(MAX_PAGES) {
            val first = all.firstOrNull()?.timestamp
            if (first == null || now < olderRetryMs || all.size >= capacity) return@repeat
            val older = repository.loadOlderCandles(symbol, timeframe, first, (capacity - all.size).coerceAtMost(PAGE)).getOrNull()
            val added = older?.let { page -> closedCandles(page, timeframe).filter { it.timestamp < first } }.orEmpty()
            if (added.isEmpty()) olderRetryMs = now + OLDER_RETRY_MS
            all = mergeCandles(added, all)
        }
        candles = all.takeLast(capacity)
    }

    private companion object {
        const val MIN_PAUSE_MS = MINUTE_MS
        const val MAX_PAUSE_MS = 15 * MINUTE_MS
        const val OLDER_RETRY_MS = 60 * MINUTE_MS
        const val MAX_PAGES = 20
        const val PAGE = 5_000
        const val OVERLAP = 5
    }
}

/** Generated sample candles are never analysed. */
internal fun closedCandles(sourced: SourcedCandles, timeframe: Timeframe): List<Candle> {
    if (sourced.isSynthetic) return emptyList()
    return StrongLevelClosedCandles.select(
        sourced.candles,
        System.currentTimeMillis(),
        candleMs = timeframe.minutes * MINUTE_MS,
    ) { it.timestamp }
}

/** Joins two candle lists; [newer] wins where both have a candle. */
internal fun mergeCandles(older: List<Candle>, newer: List<Candle>): List<Candle> {
    val byTime = HashMap<Long, Candle>((older.size + newer.size) * 2)
    older.forEach { byTime[it.timestamp] = it }
    newer.forEach { byTime[it.timestamp] = it }
    return byTime.values.sortedBy { it.timestamp }
}
