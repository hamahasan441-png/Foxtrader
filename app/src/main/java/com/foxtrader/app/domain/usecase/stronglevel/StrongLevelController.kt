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
)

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
 * never changes a stored signal's time, side, entry, SL or TP.
 */
class InMemoryStrongLevelSignalStore : StrongLevelSignalStore {
    private val byKey = LinkedHashMap<String, StrongLevelSignal>()

    override fun upsert(signals: List<StrongLevelSignal>) {
        for (s in signals) {
            val existing = byKey[s.dedupeKey]
            byKey[s.dedupeKey] = if (existing == null) {
                s
            } else {
                existing.copy(
                    taken = existing.taken || s.taken,
                    exitTimeUtcMs = s.exitTimeUtcMs ?: existing.exitTimeUtcMs,
                    exitPrice = s.exitPrice ?: existing.exitPrice,
                    exitReason = s.exitReason ?: existing.exitReason,
                    rGross = s.rGross ?: existing.rGross,
                    late = existing.late || s.late,
                )
            }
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
)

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
    var settings: StrongLevelSettings = StrongLevelSettings(),
    private val dropLog: StrongLevelDropLog? = null,
) {
    private class Runtime(val symbol: String) {
        var engine: StrongLevelEngine? = null
        var coverage: HistoryCoverage = HistoryCoverage.Insufficient(0.0)
        var feedState: FeedState = FeedState.Live
        var priceBasis: PriceBasis? = null
        var lastFeedWallMs: Long? = null
        val preparedKeys = HashSet<String>()
        var restoredWithHistory: Boolean = false
    }

    private val runtimes = HashMap<String, Runtime>()

    private fun runtime(symbol: String): Runtime = runtimes.getOrPut(symbol.uppercase()) { Runtime(symbol.uppercase()) }

    private fun ensureEngine(rt: Runtime): StrongLevelEngine {
        rt.engine?.let { return it }
        val bytes = snapshotStore.load(rt.symbol)
        val engine = if (bytes != null) {
            runCatching { StrongLevelEngine.fromSnapshotBytes(bytes) }.getOrNull()
                ?: StrongLevelEngine(rt.symbol, config)
        } else {
            StrongLevelEngine(rt.symbol, config)
        }
        if (engine.lastCandleTimeUtcMs != null) rt.restoredWithHistory = true
        rt.engine = engine
        return engine
    }

    private fun symbolAllowed(symbol: String): Boolean {
        val def = StrongLevelSymbol.fromSymbol(symbol) ?: return false
        return settings.enabled && def in settings.symbols
    }

    /**
     * Load (or refresh) the M1 history for [symbol] and process every candle
     * that is newer than the persisted state. Missing candles are processed in
     * order; signals found this way are marked LATE and get no late entry alert.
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
        val coverage = StrongLevelHistory.coverage(adapted.candles, config)
        rt.coverage = coverage
        rt.feedState = FeedState.Live
        rt.lastFeedWallMs = clock()
        if (!StrongLevelHistory.allowsSignals(coverage)) {
            // INSUFFICIENT_DATA: do not run, no signals.
            return view(symbol)
        }
        val engine = ensureEngine(rt)
        val wasRestoredWithHistory = rt.restoredWithHistory && engine.lastCandleTimeUtcMs != null
        val lastProcessed = engine.lastCandleTimeUtcMs
        val events = ArrayList<StrongLevelEvent>()
        for (candle in adapted.candles) {
            if (lastProcessed != null && candle.timeUtcMs <= lastProcessed) continue
            events.addAll(engine.feedClosedCandle(candle))
        }
        val late = markMissingAsLate || wasRestoredWithHistory
        val emitted = events.filterIsInstance<StrongLevelEvent.SignalEmitted>().map { it.signal }
        if (late) emitted.forEach { engine.markLate(it.timeUtcMs, it.side) }
        val finalSignals = engine.signals()
        persist(rt, engine, finalSignals)
        dispatchAlerts(rt, events, finalSignals, allowPrepare = false)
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
        val def = StrongLevelSymbol.fromSymbol(symbol) ?: return view(symbol)
        if (def !in settings.symbols) return view(symbol)
        val adapted = StrongLevelCandleAdapter.adapt(rt.symbol, listOf(raw), brokerOffset, sourceClockIsUtc, dropLog)
        rt.priceBasis = adapted.priceBasis
        if (adapted.offsetUnknown) {
            rt.feedState = FeedState.UnknownBrokerOffset("Set the broker server time offset to calculate UTC levels.")
            return view(symbol)
        }
        // A delivered candle proves the feed is alive.
        rt.lastFeedWallMs = nowWallMs
        if (rt.feedState is FeedState.UnknownBrokerOffset) rt.feedState = FeedState.Live
        val candle = adapted.candles.firstOrNull() ?: return view(symbol)
        if (!StrongLevelHistory.allowsSignals(rt.coverage)) return view(symbol)
        val engine = ensureEngine(rt)
        val last = engine.lastCandleTimeUtcMs
        if (last != null && candle.timeUtcMs <= last) return view(symbol)
        val events = engine.feedClosedCandle(candle)
        val finalSignals = engine.signals()
        persist(rt, engine, finalSignals)
        dispatchAlerts(rt, events, finalSignals, allowPrepare = true)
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

    /** Current read model for [symbol]. */
    fun view(symbol: String): StrongLevelViewState {
        val key = symbol.uppercase()
        val rt = runtimes[key]
        val def = StrongLevelSymbol.fromSymbol(key)
        val engine = rt?.engine
        val signals = engine?.signals() ?: emptyList()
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
            openSignal = engine?.openSignal(),
            currentAtr = engine?.currentAtr ?: Double.NaN,
        )
    }

    /** Stored signals (deduplicated) for the signal history. */
    fun storedSignals(symbol: String): List<StrongLevelSignal> = signalStore.all(symbol.uppercase())

    private fun persist(rt: Runtime, engine: StrongLevelEngine, signals: List<StrongLevelSignal>) {
        snapshotStore.save(rt.symbol, engine.snapshotBytes())
        signalStore.upsert(signals)
    }

    private fun dispatchAlerts(
        rt: Runtime,
        events: List<StrongLevelEvent>,
        finalSignals: List<StrongLevelSignal>,
        allowPrepare: Boolean,
    ) {
        if (!symbolAllowed(rt.symbol)) return
        if (rt.coverage is HistoryCoverage.Insufficient) return
        if (rt.feedState is FeedState.Stale || rt.feedState is FeedState.UnknownBrokerOffset) return
        val now = clock()
        for (event in events) {
            when (event) {
                is StrongLevelEvent.SignalEmitted -> {
                    val s = finalSignals.firstOrNull { it.timeUtcMs == event.signal.timeUtcMs && it.side == event.signal.side } ?: event.signal
                    if (s.status != SignalStatus.OK) continue
                    if (!settings.signalNotifications) continue
                    // Do not send an entry alert for a signal older than 2 minutes.
                    if (now - s.timeUtcMs > ENTRY_ALERT_MAX_AGE_MS) continue
                    if (isEntryAlertBlocked(rt)) continue
                    notifier.signal(s)
                }
                is StrongLevelEvent.SignalClosed -> {
                    if (!settings.closedNotifications) continue
                    val s = finalSignals.firstOrNull { it.timeUtcMs == event.signal.timeUtcMs && it.side == event.signal.side } ?: event.signal
                    notifier.closed(s)
                }
                else -> Unit
            }
        }
        if (allowPrepare && settings.prepareNotifications && !isEntryAlertBlocked(rt)) {
            val engine = rt.engine ?: return
            if (engine.openSignal() == null) {
                val candidate = engine.prepareCandidate()
                if (candidate != null && rt.preparedKeys.add(candidate.key)) {
                    notifier.prepare(rt.symbol, candidate)
                }
            }
        }
    }

    private fun isEntryAlertBlocked(rt: Runtime): Boolean =
        rt.feedState is FeedState.Stale || rt.feedState is FeedState.UnknownBrokerOffset ||
            !settings.enabled || StrongLevelSymbol.fromSymbol(rt.symbol) !in settings.symbols

    companion object {
        const val ENTRY_ALERT_MAX_AGE_MS = 2 * 60_000L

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
