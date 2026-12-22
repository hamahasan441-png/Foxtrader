package com.foxtrader.app.feature.highwin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.foxtrader.app.data.highwin.HighWinSettingsStore
import com.foxtrader.app.data.highwin.HighWinStorage
import com.foxtrader.app.di.IoDispatcher
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.highwin.HighWinBreakouts
import com.foxtrader.app.domain.usecase.highwin.HighWinDip
import com.foxtrader.app.domain.usecase.highwin.HighWinEngine
import com.foxtrader.app.domain.usecase.highwin.HighWinHistory
import com.foxtrader.app.domain.usecase.highwin.HighWinMode
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.highwin.HighWinTrade
import com.foxtrader.app.domain.usecase.highwin.HighWinTrend
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelClosedCandles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/** Candles of one timeframe: how many are loaded and why there are none. */
data class HighWinSource(val candles: Int = 0, val loading: Boolean = true, val error: String? = null)

data class HighWinState(
    val symbol: String = "",
    val breakouts: HighWinBreakouts = HighWinBreakouts(),
    val dip: HighWinDip = HighWinDip(),
    val m5: HighWinSource = HighWinSource(),
    val d1: HighWinSource = HighWinSource(),
) {
    val trends: List<HighWinTrend> get() = breakouts.trends + listOfNotNull(dip.trend)

    fun history(mode: HighWinMode): HighWinHistory? = when (mode) {
        HighWinMode.HALF -> breakouts.half
        HighWinMode.WIDE -> breakouts.wide
        HighWinMode.DIP -> dip.history
    }

    fun trades(modes: Set<HighWinMode>): List<HighWinTrade> =
        HighWinMode.entries.filter { it in modes }.flatMap { history(it)?.trades.orEmpty() }
}

/**
 * Loads up to 15,000 M5 and 5,000 D1 candles of the chart's symbol, whatever the
 * chart timeframe is, and the M1 candles of each breakout trade, and keeps the High Win trades up to date while the
 * indicator is on. Signals only: nothing here sends alerts or orders.
 */
@HiltViewModel
class HighWinViewModel
    @Inject
    constructor(
        private val repository: MarketRepository,
        private val storage: HighWinStorage,
        private val settingsStore: HighWinSettingsStore,
        private val appPreferences: AppPreferences,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : ViewModel() {
        private val _state = MutableStateFlow(HighWinState())
        val state: StateFlow<HighWinState> = _state.asStateFlow()
        val settings: StateFlow<HighWinSettings> = settingsStore.settings

        private var job: Job? = null
        private var symbol: String? = null

        fun start(newSymbol: String) {
            if (symbol == newSymbol && job?.isActive == true) return
            stop()
            symbol = newSymbol
            job = viewModelScope.launch(io) {
                appPreferences.dataProvider.collectLatest { provider -> run(newSymbol, provider) }
            }
        }

        fun stop() {
            job?.cancel()
            job = null
        }

        fun updateSettings(transform: (HighWinSettings) -> HighWinSettings) = settingsStore.update(transform)

        private suspend fun run(symbol: String, provider: DataProvider) = coroutineScope {
            fun load(mode: HighWinMode) = storage.load(mode, symbol, provider)
            // Recorded trades are on the chart at once, before any download.
            _state.value = HighWinState(
                symbol = symbol,
                breakouts = HighWinBreakouts(load(HighWinMode.HALF), load(HighWinMode.WIDE)),
                dip = HighWinDip(load(HighWinMode.DIP)),
            )
            fun save(mode: HighWinMode, old: HighWinHistory?, new: HighWinHistory?) {
                if (new != null && new != old) storage.save(mode, symbol, provider, new)
            }
            // Finding entries and adding results both change the same record.
            val lock = Mutex()
            suspend fun change(transform: (HighWinBreakouts) -> HighWinBreakouts) = lock.withLock {
                val old = _state.value.breakouts
                val new = transform(old)
                save(HighWinMode.HALF, old.half, new.half)
                save(HighWinMode.WIDE, old.wide, new.wide)
                _state.update { it.copy(breakouts = new) }
            }
            val m5 = Series(symbol, Timeframe.M5, HighWinEngine.MAX_BREAKOUT_CANDLES)
            launch {
                m5.follow({ s -> _state.update { it.copy(m5 = s) } }) { bars ->
                    change { HighWinEngine.breakouts(symbol, bars, it) }
                }
            }
            launch {
                val minutes = MinuteCandles(symbol)
                while (isActive) {
                    if (m5.candles.isNotEmpty()) resolve(minutes, { m5.candles }, ::change)
                    delay(POLL_MS)
                }
            }
            launch {
                Series(symbol, Timeframe.D1, HighWinEngine.MAX_DAYS).follow({ s -> _state.update { it.copy(d1 = s) } }) { days ->
                    val old = _state.value.dip.history
                    val new = HighWinEngine.dip(days, old)
                    save(HighWinMode.DIP, old, new.history)
                    _state.update { it.copy(dip = new) }
                }
            }
        }

        /** Newest trade first, one entry at a time, so results appear while the rest still loads. */
        private suspend fun resolve(
            minutes: MinuteCandles,
            m5: () -> List<Candle>,
            change: suspend ((HighWinBreakouts) -> HighWinBreakouts) -> Unit,
        ) {
            val open = _state.value.trades(setOf(HighWinMode.HALF, HighWinMode.WIDE)).filter { it.isOpen }
            for (time in open.map { it.timeUtcMs }.distinct().sortedDescending()) {
                // Taken before the minutes, so the minutes always reach at least as far.
                val bars = m5()
                val candles = minutes.from(time) ?: continue
                fun add(h: HighWinHistory?) = HighWinEngine.resolve(h, bars) { t -> candles.takeIf { t.timeUtcMs == time } }
                change { it.copy(half = add(it.half), wide = add(it.wide)) }
            }
        }

        /** M1 candles from the entry of each open breakout trade until its time limit. */
        private inner class MinuteCandles(private val symbol: String) {
            private inner class Entry(var candles: List<Candle> = emptyList(), var untilMs: Long = 0L, var failures: Int = 0, var retryMs: Long = 0L)

            private val entries = HashMap<Long, Entry>()

            /** Null while they could not be loaded. Empty when the provider has none. */
            suspend fun from(timeMs: Long): List<Candle>? {
                val e = entries.getOrPut(timeMs) { Entry() }
                val now = System.currentTimeMillis()
                val end = minOf(now, timeMs + HighWinEngine.BREAKOUT_MAX_HOLD_MS + 2 * HighWinEngine.BREAKOUT_BAR_MINUTES * MINUTE_MS)
                if (e.untilMs >= end || now - e.untilMs < MINUTE_MS) return e.candles
                if (now < e.retryMs) return null
                val page = between(e.candles.lastOrNull()?.timestamp ?: timeMs, end)
                if (page == null) {
                    e.failures++
                    e.retryMs = now + e.failures * MINUTE_RETRY_MS
                    // Some providers never serve old M1 candles; then the M5 candles decide.
                    return if (e.failures >= MAX_FAILURES && _state.value.m5.error == null) emptyList() else null
                }
                e.failures = 0
                e.candles = merge(e.candles, page)
                e.untilMs = end
                return e.candles
            }

            /** All M1 candles of the period, in as many pages as the provider needs, or null after an error. */
            private suspend fun between(startMs: Long, endMs: Long): List<Candle>? {
                var all = emptyList<Candle>()
                var before = endMs
                repeat(MAX_PAGES) {
                    val limit = ((before - startMs) / MINUTE_MS).toInt() + OVERLAP
                    val page = repository.loadOlderCandles(symbol, Timeframe.M1, before, limit).getOrNull() ?: return null
                    all = merge(closed(page, Timeframe.M1), all)
                    val first = page.candles.minOfOrNull { it.timestamp }
                    if (first == null || first <= startMs || first >= before) return all.filter { it.timestamp >= startMs }
                    before = first
                }
                return all.filter { it.timestamp >= startMs }
            }
        }

        /** The closed candles of one timeframe, kept complete. */
        private inner class Series(private val symbol: String, private val timeframe: Timeframe, private val capacity: Int) {
            @Volatile
            var candles: List<Candle> = emptyList()
                private set

            /** When to ask for older history again after the provider had none or failed. */
            private var olderRetryMs = 0L
            private val barMs = timeframe.minutes * MINUTE_MS

            /** Calls [analyse] whenever the candles changed, until cancelled. */
            suspend fun follow(report: (HighWinSource) -> Unit, analyse: suspend (List<Candle>) -> Unit) {
                var analysed: Pair<Long, Int>? = null
                var pauseMs = MIN_PAUSE_MS
                while (true) {
                    var error: String? = null
                    val newestMs = candles.lastOrNull()?.timestamp
                    try {
                        download()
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
                    report(HighWinSource(candles.size, loading = false, error = error))
                    // A closed market or a failing provider is asked less and less often.
                    val newer = candles.lastOrNull()?.timestamp != newestMs
                    pauseMs = if (newer) MIN_PAUSE_MS else (pauseMs * 2).coerceAtMost(MAX_PAUSE_MS)
                    val dueMs = (candles.lastOrNull()?.timestamp ?: 0L) + 2 * barMs + StrongLevelClosedCandles.DEFAULT_GRACE_MS
                    delay(maxOf(dueMs - System.currentTimeMillis(), if (newer) MIN_PAUSE_MS else pauseMs))
                }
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
                var all = merge(candles, closed(page, timeframe))
                repeat(MAX_PAGES) {
                    val first = all.firstOrNull()?.timestamp
                    if (first == null || now < olderRetryMs || all.size >= capacity) return@repeat
                    val older = repository.loadOlderCandles(symbol, timeframe, first, (capacity - all.size).coerceAtMost(PAGE)).getOrNull()
                    val added = older?.let { page -> closed(page, timeframe).filter { it.timestamp < first } }.orEmpty()
                    if (added.isEmpty()) olderRetryMs = now + OLDER_RETRY_MS
                    all = merge(added, all)
                }
                candles = all.takeLast(capacity)
            }
        }

        /** Generated sample candles are never analysed. */
        private fun closed(sourced: SourcedCandles, timeframe: Timeframe): List<Candle> {
            if (sourced.isSynthetic) return emptyList()
            return StrongLevelClosedCandles.select(
                sourced.candles,
                System.currentTimeMillis(),
                candleMs = timeframe.minutes * MINUTE_MS,
            ) { it.timestamp }
        }

        /** Joins two candle lists; [newer] wins where both have a candle. */
        private fun merge(older: List<Candle>, newer: List<Candle>): List<Candle> {
            val byTime = HashMap<Long, Candle>((older.size + newer.size) * 2)
            older.forEach { byTime[it.timestamp] = it }
            newer.forEach { byTime[it.timestamp] = it }
            return byTime.values.sortedBy { it.timestamp }
        }

        private companion object {
            const val MINUTE_MS = 60_000L
            const val POLL_MS = 10_000L
            const val MIN_PAUSE_MS = MINUTE_MS
            const val MAX_PAUSE_MS = 15 * MINUTE_MS
            const val MINUTE_RETRY_MS = 5 * MINUTE_MS
            const val OLDER_RETRY_MS = 60 * MINUTE_MS
            const val MAX_PAGES = 20
            const val PAGE = 5_000
            const val OVERLAP = 5
            const val MAX_FAILURES = 3
        }
    }
