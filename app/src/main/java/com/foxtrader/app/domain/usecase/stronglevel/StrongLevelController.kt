package com.foxtrader.app.domain.usecase.stronglevel

/**
 * User settings for the Strong Level Breakout + POI indicator.
 * Strategy parameters are NOT here: they are fixed and read-only.
 */
data class StrongLevelSettings(
    val enabled: Boolean = true,
    val symbols: Set<StrongLevelSymbol> = setOf(StrongLevelSymbol.XAUUSD),
    val prepareNotifications: Boolean = true,
    val signalNotifications: Boolean = true,
    val closedNotifications: Boolean = true,
    val overlayLevels: Boolean = true,
    val overlayPois: Boolean = true,
    val overlaySignals: Boolean = true,
    /** Draw V2 and LiT trades and sweep marks. Display only: alerts always come from V1. */
    val overlayV2: Boolean = true,
    /** Draw Scalp trades. Display only, like V2. */
    val overlayScalp: Boolean = true,
    /** Draw M1 trades. Display only, like V2. */
    val overlayM1: Boolean = true,
) {
    /** The V2, LiT, Scalp and M1 trades that the switches leave visible. */
    fun visibleV2(state: StrongLevelViewState): List<StrongLevelSignal> = state.v2Signals.filter {
        when (it.strategy) {
            StrongLevelStrategy.V2_SCALP -> overlayScalp
            StrongLevelStrategy.V2_M1 -> overlayM1
            else -> overlayV2
        }
    }

    /** Every trade the switches leave visible, V1 included. */
    fun visibleTrades(state: StrongLevelViewState): List<StrongLevelSignal> =
        (if (overlaySignals) state.signals.filter { it.status == SignalStatus.OK && it.taken } else emptyList()) + visibleV2(state)
}

/** Persistence boundary for engine snapshots (Room/DataStore/file in the app, in-memory in tests). */
interface StrongLevelSnapshotStore {
    fun load(symbol: String): ByteArray?

    fun save(symbol: String, bytes: ByteArray)
}

/** Persistence boundary for signals. Must deduplicate by symbol + touch minute + side. */
interface StrongLevelSignalStore {
    fun upsert(signals: List<StrongLevelSignal>)

    fun all(symbol: String): List<StrongLevelSignal>
}

/** Notification boundary: the app maps these onto the existing notification channels. */
interface StrongLevelNotifier {
    fun prepare(symbol: String, candidate: PrepareCandidate)

    fun signal(signal: StrongLevelSignal)

    fun closed(signal: StrongLevelSignal)
}

class InMemoryStrongLevelSnapshotStore : StrongLevelSnapshotStore {
    private val data = HashMap<String, ByteArray>()

    override fun load(symbol: String): ByteArray? = data[symbol]?.copyOf()

    override fun save(symbol: String, bytes: ByteArray) {
        data[symbol] = bytes.copyOf()
    }
}

/**
 * In-memory signal store. Deduplicates by symbol + touch minute + side and
 * never changes what a stored signal showed (see [StrongLevelSignalHistory]).
 */
class InMemoryStrongLevelSignalStore : StrongLevelSignalStore {
    private val byKey = LinkedHashMap<String, StrongLevelSignal>()

    override fun upsert(signals: List<StrongLevelSignal>) {
        for (s in signals) {
            val existing = byKey[s.dedupeKey]
            byKey[s.dedupeKey] = if (existing == null) s else StrongLevelSignalHistory.mergeRecord(existing, s)
        }
    }

    override fun all(symbol: String): List<StrongLevelSignal> =
        byKey.values.filter { it.symbol == symbol }
}

/** Read model for the chart overlay, signal card and settings. */
data class StrongLevelViewState(
    val symbol: String,
    val supportedSymbol: Boolean,
    val enabled: Boolean,
    val weakerEvidence: Boolean,
    val coverage: HistoryCoverage,
    val feedState: FeedState,
    val priceBasis: PriceBasis?,
    val levels: List<StrongLevel>,
    val pois: List<StrongLevelPoi>,
    val signals: List<StrongLevelSignal>,
    val openSignal: StrongLevelSignal?,
    val currentAtr: Double,
    val partialHistoryBadge: Boolean = coverage is HistoryCoverage.Partial,
    val insufficientData: Boolean = coverage is HistoryCoverage.Insufficient,
    val infoText: String = StrongLevelInfo.TEXT,
    /** True while the app is loading M1 history. */
    val historyLoading: Boolean = false,
    /** Short message when history could not be loaded or the provider has no real M1 data. */
    val historyError: String? = null,
    /** Close of the newest closed M1 candle when available. */
    val lastPrice: Double? = null,
    /** First M1 candle held by the study, or null while it has not run. */
    val historyFromUtcMs: Long? = null,
    /** Chart candles analysed by the chart scan (up to 5,000), 0 before the first scan. */
    val scanCandles: Int = 0,
    /** Length of the scanned candles in minutes. */
    val scanBarMinutes: Int = 0,
    /** V2, LiT, Scalp and M1 trades. Kept apart from [signals], which are V1 and drive the alerts. */
    val v2Signals: List<StrongLevelSignal> = emptyList(),
    val sweeps: List<StrongLevelSweep> = emptyList(),
    val trends: List<StrongLevelTrend> = emptyList(),
) {
    /** The M1 study is not ready, so levels, zones and signals come from the chart scan. */
    val usingChartScan: Boolean get() = insufficientData && scanCandles > 0

    /** There are levels and zones to draw, from the M1 study or from the chart scan. */
    val analysisReady: Boolean get() = !insufficientData || scanCandles > 0
}

/**
 * Coordinates history load, incremental live updates, catch-up after a
 * disconnect/restart, persistence and alert decisions for every enabled symbol.
 *
 * Pure Kotlin: call it from a background dispatcher; it never touches order
 * execution and has no dependency on any broker or trading class.
 */
class StrongLevelController(
    private val config: StrongLevelConfig = StrongLevelConfig(),
    private val snapshotStore: StrongLevelSnapshotStore = InMemoryStrongLevelSnapshotStore(),
    private val signalStore: StrongLevelSignalStore = InMemoryStrongLevelSignalStore(),
    private val notifier: StrongLevelNotifier = object : StrongLevelNotifier {
        override fun prepare(symbol: String, candidate: PrepareCandidate) = Unit

        override fun signal(signal: StrongLevelSignal) = Unit

        override fun closed(signal: StrongLevelSignal) = Unit
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    settings: StrongLevelSettings = StrongLevelSettings(),
    private val dropLog: StrongLevelDropLog? = null,
) {
    /** Volatile so the UI thread can apply settings while IO work reads them. */
    @Volatile
    var settings: StrongLevelSettings = settings

    private class Runtime(val symbol: String) {
        var engine: StrongLevelEngine? = null
        var coverage: HistoryCoverage = HistoryCoverage.Insufficient(0.0)
        var feedState: FeedState = FeedState.Live
        var priceBasis: PriceBasis? = null
        var lastFeedWallMs: Long? = null
        val preparedKeys = HashSet<String>()
        var restoredWithHistory: Boolean = false
        var ignoreStoredSnapshot: Boolean = false
    }

    private val runtimes = HashMap<String, Runtime>()
    private val lastPersistWallMs = HashMap<String, Long>()

    private fun runtime(symbol: String): Runtime = runtimes.getOrPut(symbol.uppercase()) { Runtime(symbol.uppercase()) }

    private fun ensureEngine(rt: Runtime): StrongLevelEngine {
        rt.engine?.let { return it }
        val bytes = if (rt.ignoreStoredSnapshot) null else snapshotStore.load(rt.symbol)
        val engine = if (bytes != null) {
            runCatching { StrongLevelEngine.fromSnapshotBytes(bytes) }.getOrNull()
                ?: StrongLevelEngine(rt.symbol, config)
        } else {
            StrongLevelEngine(rt.symbol, config)
        }
        if (engine.lastCandleTimeUtcMs != null) rt.restoredWithHistory = true
        rt.engine = engine
        val first = engine.firstCandleTimeUtcMs
        val last = engine.lastCandleTimeUtcMs
        if (first != null && last != null && rt.coverage is HistoryCoverage.Insufficient) {
            rt.coverage = StrongLevelHistory.coverageSpan(first, last, config)
        }
        return engine
    }

    /** First closed M1 candle time held by the engine snapshot, or null. */
    fun firstHistoryTimeUtcMs(symbol: String): Long? = ensureEngine(runtime(symbol)).firstCandleTimeUtcMs

    /** Last closed M1 candle time processed so far, or null. */
    fun lastHistoryTimeUtcMs(symbol: String): Long? = ensureEngine(runtime(symbol)).lastCandleTimeUtcMs

    /** Drop the stored engine state so the next load rebuilds it from fresh history. */
    fun resetHistory(symbol: String) {
        val rt = runtime(symbol)
        rt.engine = null
        rt.ignoreStoredSnapshot = true
        rt.restoredWithHistory = false
        rt.coverage = HistoryCoverage.Insufficient(0.0)
        rt.preparedKeys.clear()
        lastPersistWallMs.remove(rt.symbol)
    }

    private fun symbolAllowed(symbol: String): Boolean {
        val def = StrongLevelSymbol.fromSymbol(symbol) ?: return false
        return settings.enabled && def in settings.symbols
    }

    /**
     * Load (or refresh) the M1 history for [symbol] and process every candle
     * that is newer than the persisted state. Missing candles are processed in
     * order; signals found this way are marked LATE, and only one confirmed
     * within the last 2 minutes still gets an entry alert.
     *
     * [raw] must contain the full available M1 history (up to 75 calendar days).
     */
    fun loadHistory(
        symbol: String,
        raw: List<RawM1Candle>,
        brokerOffset: BrokerOffset,
        sourceClockIsUtc: Boolean = false,
        markMissingAsLate: Boolean = false,
    ): StrongLevelViewState {
        val rt = runtime(symbol)
        val def = StrongLevelSymbol.fromSymbol(symbol)
        if (def == null) {
            rt.feedState = FeedState.UnknownBrokerOffset("Symbol is disabled for this indicator")
            return view(symbol)
        }
        val adapted = StrongLevelCandleAdapter.adapt(rt.symbol, raw, brokerOffset, sourceClockIsUtc, dropLog)
        rt.priceBasis = adapted.priceBasis
        if (adapted.offsetUnknown) {
            rt.feedState = FeedState.UnknownBrokerOffset("Set the broker server time offset to calculate UTC levels.")
            return view(symbol)
        }
        var engine = ensureEngine(rt)
        val rawFirst = adapted.candles.firstOrNull()?.timeUtcMs
        val rawLast = adapted.candles.lastOrNull()?.timeUtcMs
        val engineFirst = engine.firstCandleTimeUtcMs
        // New signals that a rebuild finds inside the span the old engine already covered
        // were never available live: they are flagged LATE (old ones stay as recorded).
        var rebuiltOverUtcMs: Long? = null
        if (engineFirst != null && rawFirst != null && rawFirst < engineFirst) {
            rebuiltOverUtcMs = engineFirst
            // The supplied history starts earlier than the restored state.
            // Rebuild from the fuller history so older pivots and POIs are computed too.
            engine = StrongLevelEngine(rt.symbol, config)
            rt.engine = engine
            rt.restoredWithHistory = false
            rt.ignoreStoredSnapshot = true
            rt.preparedKeys.clear()
        }
        // Coverage spans the restored engine history plus the supplied candles,
        // so a restart with only recent candles keeps the full-history state.
        val first = listOfNotNull(engine.firstCandleTimeUtcMs, rawFirst).minOrNull()
        val last = listOfNotNull(engine.lastCandleTimeUtcMs, rawLast).maxOrNull()
        val coverage = if (first != null && last != null) {
            StrongLevelHistory.coverageSpan(first, last, config)
        } else {
            HistoryCoverage.Insufficient(0.0)
        }
        rt.coverage = coverage
        rt.feedState = FeedState.Live
        val wallNow = clock()
        rt.lastFeedWallMs = if (rawLast != null) minOf(wallNow, rawLast + 60_000L) else wallNow
        if (!StrongLevelHistory.allowsSignals(coverage)) {
            // INSUFFICIENT_DATA: do not run, no signals.
            return view(symbol)
        }
        val wasRestoredWithHistory = rt.restoredWithHistory && engine.lastCandleTimeUtcMs != null
        val lastProcessed = engine.lastCandleTimeUtcMs
        val knownBefore = storedByKey(rt.symbol)
        val events = ArrayList<TimedEvent>()
        val fed = ArrayList<M1Candle>()
        for (candle in adapted.candles) {
            if (lastProcessed != null && candle.timeUtcMs <= lastProcessed) continue
            val confirmedAt = candle.timeUtcMs + StrongLevelEngine.MINUTE_MS
            engine.feedClosedCandle(candle).forEach { events.add(TimedEvent(it, confirmedAt)) }
            fed.add(candle)
        }
        val late = markMissingAsLate || wasRestoredWithHistory
        events.map { it.event }.filterIsInstance<StrongLevelEvent.SignalEmitted>().forEach {
            val s = it.signal
            val backfilled = rebuiltOverUtcMs != null && s.timeUtcMs >= rebuiltOverUtcMs && s.dedupeKey !in knownBefore
            if (late || backfilled) engine.markLate(s.timeUtcMs, s.side)
        }
        persist(rt, engine, engine.signals(), force = true, nowWallMs = wallNow)
        resolveOrphanedTrades(rt, engine, fed, events)
        dispatchAlerts(rt, events, knownBefore, allowPrepare = false)
        return view(symbol)
    }

    /**
     * Process one newly closed live M1 candle. Call off the main thread.
     */
    fun onLiveCandle(
        symbol: String,
        raw: RawM1Candle,
        brokerOffset: BrokerOffset,
        sourceClockIsUtc: Boolean = false,
        nowWallMs: Long = clock(),
    ): StrongLevelViewState {
        val rt = runtime(symbol)
        StrongLevelSymbol.fromSymbol(symbol) ?: return view(symbol)
        val adapted = StrongLevelCandleAdapter.adapt(rt.symbol, listOf(raw), brokerOffset, sourceClockIsUtc, dropLog)
        rt.priceBasis = adapted.priceBasis
        if (adapted.offsetUnknown) {
            rt.feedState = FeedState.UnknownBrokerOffset("Set the broker server time offset to calculate UTC levels.")
            return view(symbol)
        }
        // A delivered candle proves the feed is alive: clear STALE right away, so the
        // alert for the candle that ends a quiet spell is not swallowed.
        rt.lastFeedWallMs = nowWallMs
        rt.feedState = FeedState.Live
        val candle = adapted.candles.firstOrNull() ?: return view(symbol)
        if (!StrongLevelHistory.allowsSignals(rt.coverage)) return view(symbol)
        val engine = ensureEngine(rt)
        val last = engine.lastCandleTimeUtcMs
        if (last != null && candle.timeUtcMs <= last) return view(symbol)
        val knownBefore = storedByKey(rt.symbol)
        val confirmedAt = candle.timeUtcMs + StrongLevelEngine.MINUTE_MS
        val events = engine.feedClosedCandle(candle).mapTo(ArrayList()) { TimedEvent(it, confirmedAt) }
        persist(rt, engine, engine.signals(), force = events.isNotEmpty(), nowWallMs = nowWallMs)
        resolveOrphanedTrades(rt, engine, listOf(candle), events)
        dispatchAlerts(rt, events, knownBefore, allowPrepare = true)
        return view(symbol)
    }

    /**
     * Periodic staleness check (call from a timer while the market is open).
     * STALE stops new alerts.
     */
    fun refreshFeedState(symbol: String, nowWallMs: Long = clock()): StrongLevelViewState {
        val rt = runtime(symbol)
        if (rt.feedState is FeedState.UnknownBrokerOffset) return view(symbol)
        rt.feedState = StrongLevelFreshness.feedState(
            lastFeedWallClockMs = rt.lastFeedWallMs,
            nowWallClockMs = nowWallMs,
            marketOpen = StrongLevelFreshness.isMarketOpenUtc(nowWallMs),
            config = config,
        )
        return view(symbol)
    }

    /** Live provisional state between closes. Always unconfirmed. */
    fun provisionalTouch(symbol: String, livePrice: Double): ProvisionalTouch? {
        if (!settings.enabled || !settings.overlayLevels) return null
        return runtimes[symbol.uppercase()]?.engine?.provisionalTouch(livePrice)
    }

    /**
     * Current read model for [symbol]. Signals are the full recorded history
     * (persisted store plus engine), so a signal stays on the chart after a
     * restart or an engine rebuild exactly as it was first shown.
     */
    fun view(symbol: String): StrongLevelViewState {
        val key = symbol.uppercase()
        val rt = runtimes[key]
        val def = StrongLevelSymbol.fromSymbol(key)
        val engine = rt?.engine
        val signals = if (def == null) {
            emptyList()
        } else {
            StrongLevelSignalHistory.merge(storedSignalsOrEmpty(key), engine?.signals() ?: emptyList())
        }
        val engineOpen = engine?.openSignal()
        val openSignal = engineOpen?.let { open -> signals.firstOrNull { it.dedupeKey == open.dedupeKey } ?: open }
        return StrongLevelViewState(
            symbol = key,
            supportedSymbol = def != null,
            enabled = settings.enabled && def != null && def in settings.symbols,
            weakerEvidence = def?.evidenceNote != null,
            coverage = rt?.coverage ?: HistoryCoverage.Insufficient(0.0),
            feedState = rt?.feedState ?: FeedState.Live,
            priceBasis = rt?.priceBasis,
            levels = engine?.levels() ?: emptyList(),
            pois = engine?.pois() ?: emptyList(),
            signals = signals,
            openSignal = openSignal,
            currentAtr = engine?.currentAtr ?: Double.NaN,
            lastPrice = engine?.lastClose?.takeIf { it.isFinite() },
            historyFromUtcMs = engine?.firstCandleTimeUtcMs,
        )
    }

    /** Stored signals (deduplicated) for the signal history. */
    fun storedSignals(symbol: String): List<StrongLevelSignal> = signalStore.all(symbol.uppercase())

    private fun persist(
        rt: Runtime,
        engine: StrongLevelEngine,
        signals: List<StrongLevelSignal>,
        force: Boolean = false,
        nowWallMs: Long = clock(),
    ) {
        val previous = lastPersistWallMs[rt.symbol]
        if (!force && previous != null && nowWallMs - previous < SNAPSHOT_SAVE_INTERVAL_MS) return
        lastPersistWallMs[rt.symbol] = nowWallMs
        runCatching { snapshotStore.save(rt.symbol, engine.snapshotBytes()) }
        runCatching { signalStore.upsert(signals) }
    }

    /** An engine event and the time it became known: the close of the candle that produced it. */
    private class TimedEvent(val event: StrongLevelEvent, val confirmedAtUtcMs: Long)

    private fun storedSignalsOrEmpty(symbol: String): List<StrongLevelSignal> =
        runCatching { signalStore.all(symbol) }.getOrDefault(emptyList())

    private fun storedByKey(symbol: String): Map<String, StrongLevelSignal> =
        storedSignalsOrEmpty(symbol).associateBy { it.dedupeKey }

    /**
     * A stored, accepted signal can be left open with no engine tracking it, when
     * the engine was rebuilt from a longer or corrected history that no longer
     * takes that trade. Close it on the candles just fed with the same exit rule
     * the engine uses, so it does not stay open on the chart forever.
     */
    private fun resolveOrphanedTrades(
        rt: Runtime,
        engine: StrongLevelEngine,
        fed: List<M1Candle>,
        events: MutableList<TimedEvent>,
    ) {
        if (fed.isEmpty()) return
        val engineByKey = engine.signals().associateBy { it.dedupeKey }
        val engineOpenKey = engine.openSignal()?.dedupeKey
        val history = StrongLevelSignalHistory.merge(storedSignalsOrEmpty(rt.symbol), engineByKey.values.toList())
        val resolved = ArrayList<StrongLevelSignal>()
        for (s in history) {
            if (s.status != SignalStatus.OK || !s.taken || s.exitReason != null) continue
            if (s.dedupeKey == engineOpenKey) continue
            if (engineByKey[s.dedupeKey]?.taken == true) continue
            for (candle in fed) {
                if (candle.timeUtcMs <= s.timeUtcMs) continue
                val exit = StrongLevelEngine.exitOnCandle(
                    side = s.side,
                    signalTimeUtcMs = s.timeUtcMs,
                    sl = s.sl,
                    tp = s.tp,
                    candle = candle,
                    afterEntryCandle = true,
                    maxHoldMinutes = config.maxHoldMinutes,
                ) ?: continue
                val d = if (s.side == SignalSide.BUY) 1.0 else -1.0
                val closed = s.copy(
                    exitTimeUtcMs = candle.timeUtcMs,
                    exitPrice = exit.price,
                    exitReason = exit.reason,
                    rGross = d * (exit.price - s.entry) / (config.slAtr * s.atr),
                )
                resolved.add(closed)
                events.add(TimedEvent(StrongLevelEvent.SignalClosed(closed), candle.timeUtcMs + StrongLevelEngine.MINUTE_MS))
                break
            }
        }
        if (resolved.isNotEmpty()) runCatching { signalStore.upsert(resolved) }
    }

    private fun dispatchAlerts(
        rt: Runtime,
        events: List<TimedEvent>,
        knownBefore: Map<String, StrongLevelSignal>,
        allowPrepare: Boolean,
    ) {
        if (!symbolAllowed(rt.symbol)) return
        if (rt.coverage is HistoryCoverage.Insufficient) return
        if (rt.feedState is FeedState.Stale || rt.feedState is FeedState.UnknownBrokerOffset) return
        val now = clock()
        val shown by lazy { view(rt.symbol).signals.associateBy { it.dedupeKey } }
        for (timed in events) {
            // Age counts from when the signal could first be known (the close of the
            // candle that confirmed it), not from its touch minute: a touch at minute j
            // is confirmed when minute j + 1 closes, already 2 minutes after j opened.
            // Old events replayed while loading history or catching up must not alert.
            if (now - timed.confirmedAtUtcMs > ENTRY_ALERT_MAX_AGE_MS) continue
            when (val event = timed.event) {
                is StrongLevelEvent.SignalEmitted -> {
                    val key = event.signal.dedupeKey
                    // Already recorded before this update (alerted live, or history): never alert twice.
                    if (knownBefore.containsKey(key)) continue
                    val s = shown[key] ?: event.signal
                    if (s.status != SignalStatus.OK) continue
                    if (!settings.signalNotifications) continue
                    if (isEntryAlertBlocked(rt)) continue
                    runCatching { notifier.signal(s) }
                }
                is StrongLevelEvent.SignalClosed -> {
                    if (!settings.closedNotifications) continue
                    val key = event.signal.dedupeKey
                    if (knownBefore[key]?.exitReason != null) continue
                    val s = shown[key] ?: event.signal
                    if (s.status != SignalStatus.OK || !s.taken || s.exitTimeUtcMs == null) continue
                    runCatching { notifier.closed(s) }
                }
                else -> Unit
            }
        }
        if (allowPrepare && settings.prepareNotifications && !isEntryAlertBlocked(rt)) {
            val engine = rt.engine ?: return
            if (engine.openSignal() == null) {
                val candidate = engine.prepareCandidate()
                if (candidate != null && rt.preparedKeys.add(candidate.key)) {
                    runCatching { notifier.prepare(rt.symbol, candidate) }
                }
            }
        }
    }

    private fun isEntryAlertBlocked(rt: Runtime): Boolean =
        rt.feedState is FeedState.Stale || rt.feedState is FeedState.UnknownBrokerOffset ||
            !settings.enabled || StrongLevelSymbol.fromSymbol(rt.symbol) !in settings.symbols

    companion object {
        /**
         * Entry and close alerts fire only if they are sent within 2 minutes of the
         * close of the candle that confirmed them. Replayed history never alerts.
         */
        const val ENTRY_ALERT_MAX_AGE_MS = 2 * 60_000L
        private const val SNAPSHOT_SAVE_INTERVAL_MS = 5 * 60_000L

        /** Live result in R for a signal: realised R after exit, or mark-to-market R while open. */
        fun liveResultR(signal: StrongLevelSignal, currentPrice: Double? = null): Double? {
            if (signal.status != SignalStatus.OK) return null
            signal.rGross?.let { return it }
            if (!signal.taken || currentPrice == null) return null
            val d = if (signal.side == SignalSide.BUY) 1.0 else -1.0
            val risk = kotlin.math.abs(signal.entry - signal.sl)
            if (risk <= 0.0) return null
            return d * (currentPrice - signal.entry) / risk
        }
    }
}
