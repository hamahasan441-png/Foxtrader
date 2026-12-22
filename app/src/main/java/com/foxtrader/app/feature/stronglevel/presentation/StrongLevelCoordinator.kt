package com.foxtrader.app.feature.stronglevel.presentation

import com.foxtrader.app.data.alerts.StrongLevelAlertNotifier
import com.foxtrader.app.data.stronglevel.StrongLevelSettingsStore
import com.foxtrader.app.data.stronglevel.StrongLevelStorage
import com.foxtrader.app.di.IoDispatcher
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.SourcedCandles
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.MarketRepository
import com.foxtrader.app.domain.usecase.stronglevel.BrokerOffset
import com.foxtrader.app.domain.usecase.stronglevel.HistoryCoverage
import com.foxtrader.app.domain.usecase.stronglevel.M1Candle
import com.foxtrader.app.domain.usecase.stronglevel.ProvisionalTouch
import com.foxtrader.app.domain.usecase.stronglevel.RawM1Candle
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelCandleAdapter
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelChartScan
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelChartScanner
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelClosedCandles
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelController
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelFreshness
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelV2
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelV2Result
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelViewState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-side coordinator for Strong Level Breakout + POI.
 *
 * Candle source: [MarketRepository] real M1 candles (UTC epoch millis). The
 * indicator needs 15 to 75 days of M1 history, but one provider request and the
 * chart's Room cache are capped at 5,000 bars (~3.5 days). The coordinator
 * therefore pages older M1 candles through [MarketRepository.loadOlderCandles]
 * and keeps its own raw-history file, without growing the chart cache.
 *
 * All controller access is serialized by one mutex, so history replay, live
 * closes and UI reads can never mutate the engine at the same time.
 *
 * The repository exposes single-price candles, so bid is used everywhere and
 * the info panel shows "Bid price only (ask unavailable)".
 *
 * All work runs on the IO dispatcher. No order-execution component is used.
 */
@Singleton
class StrongLevelCoordinator
    @Inject
    constructor(
        private val marketRepository: MarketRepository,
        private val storage: StrongLevelStorage,
        private val notifier: StrongLevelAlertNotifier,
        private val settingsStore: StrongLevelSettingsStore,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + io)
        private val controller = StrongLevelController(
            snapshotStore = storage,
            signalStore = storage,
            notifier = notifier,
            settings = settingsStore.settings.value,
        )
        private val controllerMutex = Mutex()
        private val _state = MutableStateFlow(controller.view(DEFAULT_SYMBOL))
        val state: StateFlow<StrongLevelViewState> = _state.asStateFlow()

        @Volatile
        private var activeSymbol: String = DEFAULT_SYMBOL
        private val loadJobs = ConcurrentHashMap<String, Job>()
        private val liveJobs = ConcurrentHashMap<String, Job>()
        private val tickerJobs = ConcurrentHashMap<String, Job>()
        private val lastSeen = ConcurrentHashMap<String, Long>()
        private val nextCatchUpAtMs = ConcurrentHashMap<String, Long>()
        private val catchUpBackoffMs = ConcurrentHashMap<String, Long>()
        private val catchUpInFlight = ConcurrentHashMap.newKeySet<String>()
        private val lastLoadAttemptMs = ConcurrentHashMap<String, Long>()
        private val loadGeneration = ConcurrentHashMap<String, Long>()
        private val loading = ConcurrentHashMap.newKeySet<String>()
        private val historyErrors = ConcurrentHashMap<String, String>()

        @Volatile
        private var chartTimeframe: Timeframe = Timeframe.M15

        @Volatile
        private var chartScan: ScanResult? = null
        private var scanJob: Job? = null

        /** Closed M1 candles of the active symbol and the V2 result computed from them. */
        private val v2Mutex = Mutex()
        private var v2Symbol: String? = null
        private val v2Candles = ArrayList<M1Candle>()

        @Volatile
        private var v2Study: Pair<String, StrongLevelV2Result>? = null

        private class ScanResult(
            val timeframe: Timeframe,
            val scan: StrongLevelChartScan,
            val firstMs: Long,
            val lastMs: Long,
        )

        /** Keep controller settings in sync with the persisted user settings. */
        fun applySettings() {
            controller.settings = settingsStore.settings.value
        }

        /** Load up to 75 calendar days of real M1 history, then follow live M1 closes. */
        fun start(symbol: String) {
            val key = symbol.uppercase()
            val previous = activeSymbol
            activeSymbol = key
            if (previous != key) {
                loadJobs.remove(previous)?.cancel()
                liveJobs.remove(previous)?.cancel()
                tickerJobs.remove(previous)?.cancel()
            }
            loadJobs.remove(key)?.cancel()
            applySettings()
            val generation = nextGeneration(key)
            if (StrongLevelSymbol.fromSymbol(key) == null) {
                loading.remove(key)
                historyErrors.remove(key)
                scanJob?.cancel()
                scope.launch { publish(key) }
                return
            }
            startScan(key)
            loadJobs[key] = scope.launch {
                publish(key)
                loadHistory(key, generation)
                if (loadGeneration[key] == generation && activeSymbol == key) {
                    startLive(key)
                }
            }
        }

        /** Re-evaluate freshness and catch up missing M1 closes while the pane is visible. */
        fun tick(symbol: String) {
            val key = symbol.uppercase()
            if (key != activeSymbol) return
            scope.launch {
                try {
                    maybeCatchUp(key)
                    val view = controllerMutex.withLock { controller.refreshFeedState(key) }
                    publish(key, view)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep the last valid view; the next tick retries.
                }
            }
        }

        /** Re-publish the view after settings change. */
        fun refreshView(symbol: String) {
            val key = symbol.uppercase()
            scope.launch {
                try {
                    applySettings()
                    if (key == activeSymbol) publish(key)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Ignore and keep the last valid view.
                }
            }
        }

        fun refresh(symbol: String) {
            start(symbol)
        }

        fun provisionalTouch(symbol: String, livePrice: Double): ProvisionalTouch? =
            controller.provisionalTouch(symbol, livePrice)

        private fun nextGeneration(key: String): Long {
            val next = (loadGeneration[key] ?: 0L) + 1L
            loadGeneration[key] = next
            return next
        }

        private suspend fun publish(symbol: String, base: StrongLevelViewState? = null) {
            if (symbol != activeSymbol) return
            try {
                val view = base ?: controllerMutex.withLock { controller.view(symbol) }
                val scan = chartScan?.takeIf { it.timeframe == scanTimeframe() }?.scan
                val study = v2Study?.takeIf { it.first == symbol }?.second
                val scanV2 = scan?.takeIf { it.symbol == symbol }?.v2
                _state.value = StrongLevelV2.attach(StrongLevelChartScanner.merge(view, scan), study, scanV2).copy(
                    historyLoading = symbol in loading,
                    historyError = historyErrors[symbol],
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Keep the last valid view.
            }
        }

        /** The chart moved to another timeframe: analyse that timeframe's candles. */
        fun setChartTimeframe(timeframe: Timeframe) {
            if (chartTimeframe == timeframe) return
            chartTimeframe = timeframe
            if (scanJob != null && StrongLevelSymbol.fromSymbol(activeSymbol) != null) startScan(activeSymbol)
        }

        /** Stops are far smaller than an H4 or D1 candle, so those charts use H1 candles. */
        private fun scanTimeframe(): Timeframe =
            chartTimeframe.takeIf { it.minutes <= Timeframe.H1.minutes } ?: Timeframe.H1

        /**
         * Analyse the last 5,000 chart candles now and after every new candle.
         * Independent of the M1 history load, so the chart is never empty while
         * that is running or when the provider has too little M1 data.
         */
        private fun startScan(key: String) {
            scanJob?.cancel()
            val timeframe = scanTimeframe()
            scanJob = scope.launch {
                publish(key)
                val startedMs = System.currentTimeMillis()
                // The chart is already downloading its own timeframe; give it time first.
                var nextRefreshMs = if (timeframe == chartTimeframe) startedMs + SCAN_CHART_LOAD_MS else startedMs
                while (isActive) {
                    try {
                        val now = System.currentTimeMillis()
                        if (scanIsDue(key, timeframe, startedMs, now)) {
                            val behind = !runScan(key, timeframe, now)
                            if (behind && now >= nextRefreshMs) {
                                nextRefreshMs = now + SCAN_REFRESH_MS
                                marketRepository.refreshCandles(key, timeframe, StrongLevelChartScanner.MAX_CANDLES)
                                runScan(key, timeframe, System.currentTimeMillis())
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Keep the last scan; the next round retries.
                    }
                    delay(if (currentScan(key, timeframe) == null) SCAN_FIRST_POLL_MS else TICKER_INTERVAL_MS)
                }
            }
        }

        private fun currentScan(key: String, timeframe: Timeframe): ScanResult? =
            chartScan?.takeIf { it.timeframe == timeframe && it.scan.symbol == key }

        private fun scanIsDue(key: String, timeframe: Timeframe, startedMs: Long, now: Long): Boolean {
            if (!settingsStore.settings.value.enabled) return false
            val last = currentScan(key, timeframe) ?: return true
            // The chart's history can still be growing right after it opened.
            if (now - startedMs < SCAN_SETTLE_MS) return true
            return now >= last.lastMs + 2 * timeframe.minutes * MINUTE_MS + StrongLevelClosedCandles.DEFAULT_GRACE_MS
        }

        /** Scans the cached candles. Returns false when they are missing, few or out of date. */
        private suspend fun runScan(key: String, timeframe: Timeframe, now: Long): Boolean {
            val barMs = timeframe.minutes * MINUTE_MS
            val closed = StrongLevelClosedCandles
                .select(realCandles(marketRepository.getSourcedCandles(key, timeframe)), now, candleMs = barMs) { it.timestamp }
                .takeLast(StrongLevelChartScanner.MAX_CANDLES)
            if (closed.isEmpty()) return false
            val first = closed.first().timestamp
            val last = closed.last().timestamp
            val done = currentScan(key, timeframe)
            if (done == null || done.firstMs != first || done.lastMs != last) {
                val previous = storage.loadScan(key, timeframe)
                val previousV2 = storage.loadV2(key, timeframe)
                val scan = StrongLevelChartScanner
                    .scan(key, timeframe.minutes, closed.map { it.toRaw() }, previous, previousV2)
                    ?: return false
                if (scan.history != previous) storage.saveScan(key, timeframe, scan.history)
                storage.saveV2(key, timeframe, previousV2, scan.v2)
                // Never publish a scan for a chart that has moved on.
                if (key != activeSymbol || timeframe != scanTimeframe()) return true
                chartScan = ScanResult(timeframe, scan, first, last)
                publish(key)
            }
            val upToDate = last + 2 * barMs + StrongLevelClosedCandles.DEFAULT_GRACE_MS > now ||
                !StrongLevelFreshness.isMarketOpenUtc(now)
            return closed.size >= SCAN_MIN_CANDLES && upToDate
        }

        /**
         * Runs V2 on the M1 study's candles and recorded V1 signals. [reset]
         * replaces the candles (history load); otherwise [fresh] is appended.
         * V2 is display only, so a failure never affects V1 or its alerts.
         */
        private suspend fun updateV2(key: String, fresh: List<RawM1Candle>, reset: Boolean) {
            try {
                v2Mutex.withLock {
                    if (key != activeSymbol || (!reset && v2Symbol != key)) return
                    val valid = StrongLevelCandleAdapter
                        .adapt(key, fresh, BrokerOffset.Fixed(0), sourceClockIsUtc = true).candles
                    if (reset) v2Candles.clear()
                    v2Symbol = key
                    val last = v2Candles.lastOrNull()?.timeUtcMs ?: Long.MIN_VALUE
                    v2Candles += valid.filter { it.timeUtcMs > last }
                    val oldest = (v2Candles.lastOrNull()?.timeUtcMs ?: return) - TRIM_HISTORY_MS
                    // Trim a day at a time, not on every candle.
                    if (v2Candles.first().timeUtcMs < oldest - DAY_MS) v2Candles.removeAll { it.timeUtcMs < oldest }
                    val view = controllerMutex.withLock { controller.view(key) }
                    if (view.insufficientData) return
                    val previous = storage.loadV2(key, null)
                    val next = StrongLevelV2.analyse(1, v2Candles, view.signals, previous)
                    storage.saveV2(key, null, previous, next)
                    v2Study = key to next
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Keep the last V2 result; the next candle retries.
            }
        }

        private suspend fun loadHistory(key: String, generation: Long) {
            loading.add(key)
            historyErrors.remove(key)
            lastLoadAttemptMs[key] = System.currentTimeMillis()
            // Show the restored snapshot while the network history loads.
            controllerMutex.withLock { runCatching { controller.firstHistoryTimeUtcMs(key) } }
            if (v2Study?.first != key) v2Study = key to storage.loadV2(key, null)
            publish(key)
            try {
                val history = buildHistory(key)
                if (loadGeneration[key] != generation) return
                if (history.isNotEmpty()) {
                    controllerMutex.withLock {
                        controller.loadHistory(
                            symbol = key,
                            raw = history,
                            // Repository candles are already UTC epoch milliseconds.
                            brokerOffset = BrokerOffset.Fixed(0),
                            sourceClockIsUtc = true,
                        )
                    }
                    lastSeen[key] = history.last().timeMs
                    updateV2(key, history, reset = true)
                } else {
                    val hasSnapshot = controllerMutex.withLock { controller.lastHistoryTimeUtcMs(key) != null }
                    if (!hasSnapshot) {
                        historyErrors[key] = "No real M1 candles from the provider. Strong Level needs real M1 history."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (loadGeneration[key] == generation) {
                    historyErrors[key] = e.message?.takeIf { it.isNotBlank() } ?: "Could not load M1 history."
                }
            } finally {
                if (loadGeneration[key] == generation) {
                    loading.remove(key)
                    publish(key)
                }
            }
        }

        /**
         * Build up to 75 days of real closed M1 candles from the recent
         * repository series, the cached raw history and older provider pages.
         */
        private suspend fun buildHistory(key: String): List<RawM1Candle> {
            val now = System.currentTimeMillis()
            // 1) Fresh recent M1 candles; this also keeps the chart's M1 series warm.
            runCatching { marketRepository.refreshCandles(key, Timeframe.M1, RECENT_BARS) }
            val recentRaw = closedCandles(
                runCatching { realCandles(marketRepository.getSourcedCandles(key, Timeframe.M1)) }.getOrDefault(emptyList()),
                now,
            ).map { it.toRaw() }

            // 2) Merge with the cached raw history for this symbol/provider.
            val cached = runCatching { storage.loadHistory(key) }.getOrNull()
            var history = mergeHistory(cached?.candles.orEmpty(), recentRaw)
            var exhausted = cached != null && cached.exhausted && history.isNotEmpty()

            // 3) Decide how far back older pages are needed.
            val range = controllerMutex.withLock {
                val first = runCatching { controller.firstHistoryTimeUtcMs(key) }.getOrNull()
                val last = runCatching { controller.lastHistoryTimeUtcMs(key) }.getOrNull()
                first to last
            }
            val engineFirst = range.first
            val engineLast = range.second
            val latest = history.lastOrNull()?.timeMs ?: now
            val fullTarget = latest - FULL_HISTORY_MS
            val staleSnapshot = engineFirst != null && (engineLast == null || engineLast < fullTarget)
            if (staleSnapshot) {
                // Restored snapshot is older than the 75-day window: rebuild from fresh history.
                controllerMutex.withLock { controller.resetHistory(key) }
                history = history.filter { it.timeMs >= fullTarget }
                exhausted = false
            } else if (engineLast != null) {
                history = fillGapAfter(key, history, engineLast, now)
            }
            val target: Long? = when {
                staleSnapshot -> fullTarget
                exhausted -> null
                engineFirst == null -> fullTarget
                engineFirst > fullTarget -> fullTarget
                else -> null
            }

            var pages = 0
            var newlyExhausted = false
            while (target != null && pages < MAX_HISTORY_PAGES) {
                val oldest = history.firstOrNull()?.timeMs
                if (oldest != null && oldest <= target) break
                val before = oldest ?: now
                val page = runCatching {
                    marketRepository.loadOlderCandles(key, Timeframe.M1, before, PAGE_BARS).getOrNull()
                }.getOrNull()
                pages++
                if (page == null || page.source == CandleSource.SYNTHETIC) break
                if (page.candles.isEmpty()) {
                    newlyExhausted = true
                    break
                }
                val fresh = page.candles
                    .filter { it.timestamp > 0L && (oldest == null || it.timestamp < oldest) && it.timestamp + 60_000L <= now }
                    .map { it.toRaw() }
                if (fresh.isEmpty()) {
                    newlyExhausted = true
                    break
                }
                history = mergeHistory(fresh, history)
            }
            exhausted = exhausted || newlyExhausted

            // Keep the cache bounded to the window the engine can use.
            val newest = history.lastOrNull()?.timeMs ?: now
            val keepFrom = newest - TRIM_HISTORY_MS
            if (history.isNotEmpty() && history.first().timeMs < keepFrom) {
                history = history.filter { it.timeMs >= keepFrom }
            }
            val changed = cached == null ||
                pages > 0 ||
                exhausted != cached.exhausted ||
                history.size != cached.candles.size ||
                history.lastOrNull()?.timeMs != cached.candles.lastOrNull()?.timeMs
            if (changed && history.isNotEmpty()) {
                runCatching { storage.saveHistory(key, history, exhausted) }
            }
            return history
        }

        /**
         * The cached history ends where the last history build stopped, and the
         * recent window holds only the newest 5,000 bars (~3.5 trading days). After
         * a longer absence the minutes between the engine's last candle and that
         * window are missing, and the engine would skip them for good (it never
         * revisits a minute). Page them in before anything newer is fed. A market
         * closure costs one request that returns nothing newer.
         */
        private suspend fun fillGapAfter(
            key: String,
            history: List<RawM1Candle>,
            engineLast: Long,
            now: Long,
        ): List<RawM1Candle> {
            val firstAfter = history.firstOrNull { it.timeMs > engineLast }?.timeMs ?: return history
            if (firstAfter <= engineLast + MINUTE_MS) return history
            var merged = history
            var before = firstAfter
            var pages = 0
            while (pages < MAX_HISTORY_PAGES && before > engineLast + MINUTE_MS) {
                val page = runCatching {
                    marketRepository.loadOlderCandles(key, Timeframe.M1, before, PAGE_BARS).getOrNull()
                }.getOrNull()
                pages++
                if (page == null || page.source == CandleSource.SYNTHETIC) break
                val fresh = page.candles
                    .filter { it.timestamp > engineLast && it.timestamp < before && it.timestamp + MINUTE_MS <= now }
                    .map { it.toRaw() }
                if (fresh.isEmpty()) break
                merged = mergeHistory(fresh, merged)
                before = fresh.minOf { it.timeMs }
            }
            return merged
        }

        /**
         * Latest M1 candles for catch-up. The light request reads them without
         * rewriting the chart's cached M1 series. If it fails, or lags behind what
         * was already fed, fall back to refreshing the cached series.
         */
        private suspend fun fetchRecentM1(key: String, now: Long, bars: Int, lastProcessed: Long): List<Candle> {
            val light = runCatching {
                marketRepository.loadOlderCandles(key, Timeframe.M1, now + MINUTE_MS, bars.coerceIn(MIN_CATCH_UP_BARS, PAGE_BARS))
                    .getOrNull()
            }.getOrNull()
            val lightCandles = light?.takeIf { it.source != CandleSource.SYNTHETIC }?.candles.orEmpty()
            val lightNewest = lightCandles.maxOfOrNull { it.timestamp }
            if (lightNewest != null && lightNewest >= lastProcessed) return lightCandles
            runCatching { marketRepository.refreshCandles(key, Timeframe.M1, RECENT_BARS) }
            val sourced = runCatching { marketRepository.getSourcedCandles(key, Timeframe.M1) }.getOrNull()
                ?: return emptyList()
            return if (sourced.isSynthetic) emptyList() else sourced.candles
        }

        private suspend fun maybeCatchUp(key: String) {
            if (key in loading) return
            val def = StrongLevelSymbol.fromSymbol(key) ?: return
            val settings = settingsStore.settings.value
            if (!settings.enabled || def !in settings.symbols) return
            val now = System.currentTimeMillis()
            val view = controllerMutex.withLock { controller.view(key) }
            if (view.insufficientData) {
                // Retry a failed or empty history load after a short pause.
                val lastAttempt = lastLoadAttemptMs[key] ?: 0L
                if (now - lastAttempt >= RETRY_HISTORY_MS) launchReload(key)
                return
            }
            if (view.coverage is HistoryCoverage.Partial) {
                // Keep trying to extend partial history to the full 75-day window
                // unless the provider already reported that no older data exists.
                val exhausted = runCatching { storage.loadHistory(key)?.exhausted == true }.getOrDefault(false)
                val lastAttempt = lastLoadAttemptMs[key] ?: 0L
                if (!exhausted && now - lastAttempt >= EXTEND_RETRY_MS) launchReload(key)
            }
            if (!StrongLevelFreshness.isMarketOpenUtc(now)) return
            val lastProcessed = controllerMutex.withLock { controller.lastHistoryTimeUtcMs(key) } ?: return
            // Behind as soon as one minute has closed (plus a short grace for the live
            // stream) and was not fed. When the chart shows another timeframe no M1
            // ticks arrive, so this is what keeps the signals live.
            val target = StrongLevelClosedCandles.lastSurelyClosedOpenTime(now)
            if (lastProcessed >= target) return
            if (now < (nextCatchUpAtMs[key] ?: 0L)) return
            if (!catchUpInFlight.add(key)) return
            try {
                val missingBars = (target - lastProcessed) / MINUTE_MS + 2L
                if (missingBars > CATCH_UP_MAX_BARS) {
                    // Too far behind for one request: the paged history load fills the gap.
                    nextCatchUpAtMs[key] = now + RETRY_HISTORY_MS
                    launchReload(key)
                    return
                }
                val candles = fetchRecentM1(key, now, missingBars.toInt(), lastProcessed)
                applySettings()
                var fed = false
                controllerMutex.withLock {
                    for (c in closedCandles(candles, now)) {
                        if (c.timestamp <= lastProcessed) continue
                        controller.onLiveCandle(
                            symbol = key,
                            raw = c.toRaw(),
                            brokerOffset = BrokerOffset.Fixed(0),
                            sourceClockIsUtc = true,
                            nowWallMs = now,
                        )
                        lastSeen[key] = maxOf(lastSeen[key] ?: 0L, c.timestamp)
                        fed = true
                    }
                }
                // Back off while the provider has nothing new (quiet minute, daily break).
                val backoff = if (fed) CATCH_UP_INTERVAL_MS else (catchUpBackoffMs[key] ?: CATCH_UP_INTERVAL_MS)
                nextCatchUpAtMs[key] = now + backoff
                catchUpBackoffMs[key] = if (fed) CATCH_UP_INTERVAL_MS else minOf(backoff * 2, CATCH_UP_MAX_INTERVAL_MS)
                if (fed) {
                    updateV2(key, closedCandles(candles, now).sortedBy { it.timestamp }.map { it.toRaw() }, reset = false)
                    publish(key)
                }
            } finally {
                catchUpInFlight.remove(key)
            }
        }

        private fun launchReload(key: String) {
            if (key in loading) return
            loadJobs.remove(key)?.cancel()
            val generation = nextGeneration(key)
            loadJobs[key] = scope.launch { loadHistory(key, generation) }
        }

        private fun startLive(key: String) {
            liveJobs.remove(key)?.cancel()
            liveJobs[key] = scope.launch {
                try {
                    marketRepository.observeSourcedCandles(key, Timeframe.M1).collect { sourced ->
                        try {
                            if (sourced.isSynthetic) return@collect
                            val now = System.currentTimeMillis()
                            val closed = closedCandles(sourced.candles, now)
                            if (closed.isEmpty()) return@collect
                            applySettings()
                            var fed = false
                            controllerMutex.withLock {
                                val last = lastSeen[key] ?: 0L
                                for (c in closed) {
                                    if (c.timestamp <= last) continue
                                    controller.onLiveCandle(
                                        symbol = key,
                                        raw = c.toRaw(),
                                        brokerOffset = BrokerOffset.Fixed(0),
                                        sourceClockIsUtc = true,
                                        nowWallMs = now,
                                    )
                                    lastSeen[key] = c.timestamp
                                    fed = true
                                }
                            }
                            if (fed && key == activeSymbol) {
                                updateV2(key, closed.map { it.toRaw() }, reset = false)
                                publish(key)
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            // Keep the last valid view; the ticker retries catch-up.
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Observation failed; the ticker still refreshes state.
                }
            }
            tickerJobs.remove(key)?.cancel()
            tickerJobs[key] = scope.launch {
                while (isActive) {
                    delay(TICKER_INTERVAL_MS)
                    try {
                        if (activeSymbol == key) {
                            maybeCatchUp(key)
                            val view = controllerMutex.withLock { controller.refreshFeedState(key) }
                            publish(key, view)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Ignore and retry on the next tick.
                    }
                }
            }
        }

        /** Closed candles only: a newer candle exists, or the minute ended at least the grace ago. */
        private fun closedCandles(candles: List<Candle>, nowMs: Long): List<Candle> =
            StrongLevelClosedCandles.select(candles, nowMs) { it.timestamp }

        private fun realCandles(sourced: SourcedCandles): List<Candle> =
            if (sourced.isSynthetic) emptyList() else sourced.candles

        /** Merge two candle lists; on duplicate timestamps the newer list wins. */
        private fun mergeHistory(older: List<RawM1Candle>, newer: List<RawM1Candle>): List<RawM1Candle> {
            val a = older.sortedBy { it.timeMs }
            val b = newer.sortedBy { it.timeMs }
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a
            val out = ArrayList<RawM1Candle>(a.size + b.size)
            var i = 0
            var j = 0
            while (i < a.size || j < b.size) {
                val pick = when {
                    j >= b.size -> a[i++]
                    i >= a.size -> b[j++]
                    a[i].timeMs < b[j].timeMs -> a[i++]
                    b[j].timeMs < a[i].timeMs -> b[j++]
                    else -> {
                        i++
                        b[j++]
                    }
                }
                if (out.isEmpty() || out.last().timeMs != pick.timeMs) out.add(pick)
            }
            return out
        }

        private fun Candle.toRaw(): RawM1Candle = RawM1Candle(
            timeMs = timestamp,
            openBid = open,
            highBid = high,
            lowBid = low,
            closeBid = close,
        )

        private companion object {
            const val DEFAULT_SYMBOL = "XAUUSD"
            const val RECENT_BARS = 5_000
            const val PAGE_BARS = 5_000
            const val MAX_HISTORY_PAGES = 32
            const val FULL_HISTORY_MS = 75L * 24L * 60L * 60L * 1000L
            const val TRIM_HISTORY_MS = 76L * 24L * 60L * 60L * 1000L
            const val MINUTE_MS = 60_000L
            const val DAY_MS = 24L * 60L * 60L * 1000L
            const val TICKER_INTERVAL_MS = 10_000L
            const val CATCH_UP_INTERVAL_MS = 20_000L
            const val CATCH_UP_MAX_INTERVAL_MS = 4 * 60_000L
            const val MIN_CATCH_UP_BARS = 10
            const val CATCH_UP_MAX_BARS = PAGE_BARS - 100L
            const val RETRY_HISTORY_MS = 120_000L
            const val EXTEND_RETRY_MS = 5 * 60_000L
            const val SCAN_MIN_CANDLES = 1_000
            const val SCAN_CHART_LOAD_MS = 15_000L
            const val SCAN_FIRST_POLL_MS = 2_000L
            const val SCAN_SETTLE_MS = 60_000L
            const val SCAN_REFRESH_MS = 5 * 60_000L
        }
    }
