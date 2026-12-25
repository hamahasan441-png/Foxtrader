package com.foxtrader.app.feature.snromega.presentation

import com.foxtrader.app.data.alerts.SnrOmegaAlertNotifier
import com.foxtrader.app.di.DefaultDispatcher
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.ChartSignal
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.SignalIdentity
import com.foxtrader.app.domain.model.SignalSource
import com.foxtrader.app.domain.repository.SnrLiveRecord
import com.foxtrader.app.domain.repository.SnrOmegaRepository
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.usecase.ai.MarketExplanation
import com.foxtrader.app.domain.usecase.signalintel.SignalFusionEngine
import com.foxtrader.app.domain.usecase.snromega.SnrExecutionGate
import com.foxtrader.app.domain.usecase.snromega.SnrExplanation
import com.foxtrader.app.domain.usecase.snromega.SnrModelCard
import com.foxtrader.app.domain.usecase.snromega.SnrModelRegistry
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaEngine
import com.foxtrader.app.domain.usecase.snromega.SnrScope
import com.foxtrader.app.domain.usecase.snromega.SnrVerdict
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class SnrFrameStatus {
    /** Deep history is on its way. */
    LOADING,
    READY,

    /** Computed from the chart's own bars only. Shown, but never recorded or announced. */
    SHORT_HISTORY,

    /** Invented prices are not analysed. */
    SAMPLE_DATA,
    REPLAY,
}

/** One immutable SNR OMEGA result for the chart. */
data class SnrOmegaFrame(
    val key: SnrSeriesKey,
    val status: SnrFrameStatus,
    val message: String? = null,
    val analysis: SnrOmegaAnalysis? = null,
    val verdict: SnrVerdict? = null,
    val card: SnrModelCard? = null,
    /** Deep history is missing and nobody has tried recently. */
    val loadDue: Boolean = false,
    val historyBars: Int = 0,
    val historyStart: Long? = null,
    /** Signals this app announced live, under whichever settings were active then. */
    val announced: List<SnrLiveRecord> = emptyList(),
)

/**
 * Runs the canonical engine for the chart and looks after what comes out of it.
 *
 * [live] and [replay] compute, [commit] stores and announces. They are separate
 * because only a live frame may be committed: there is no path from a replay or
 * a reconstructed signal to an alert.
 */
class SnrOmegaCoordinator @Inject constructor(
    private val engine: SnrOmegaEngine,
    private val history: SnrOmegaHistoryProvider,
    private val records: SnrOmegaRepository,
    private val notifier: SnrOmegaAlertNotifier,
    @DefaultDispatcher private val dispatcher: CoroutineDispatcher,
) {
    private data class Memo(
        val key: SnrSeriesKey,
        val config: SnrOmegaConfig,
        val candles: List<Candle>,
        val analysis: SnrOmegaAnalysis,
    )

    @Volatile private var memo: Memo? = null
    @Volatile private var announced: Pair<SnrSeriesKey, List<SnrLiveRecord>>? = null
    private val commitLock = Mutex()

    /** Last analysis stored, and whether it was allowed to alert. Ticks repeat frames. */
    private var committed: Pair<SnrOmegaAnalysis, Boolean>? = null

    /** @param closed the chart's closed time bars, oldest first. */
    suspend fun live(
        key: SnrSeriesKey,
        closed: List<Candle>,
        source: CandleSource,
        config: SnrOmegaConfig,
        vetoed: Boolean,
        now: Long = System.currentTimeMillis(),
    ): SnrOmegaFrame {
        if (!source.isTrustworthy) return SnrOmegaFrame(key, SnrFrameStatus.SAMPLE_DATA)
        return withContext(dispatcher) {
            when (val known = history.current(key, closed, now)) {
                SnrHistory.Needed -> SnrOmegaFrame(key, SnrFrameStatus.LOADING, loadDue = true)
                is SnrHistory.Ready -> frame(key, known.candles, config, SnrFrameStatus.READY, null, vetoed, now)
                is SnrHistory.Short ->
                    frame(key, known.candles, config, SnrFrameStatus.SHORT_HISTORY, known.reason, vetoed, now)
                        .copy(loadDue = known.retryDue)
            }
        }
    }

    suspend fun load(key: SnrSeriesKey) {
        history.load(key)
        if (announced?.first != key) refreshAnnounced(key)
    }

    /** @param visible the bars replay has revealed so far. */
    suspend fun replay(key: SnrSeriesKey, visible: List<Candle>, source: CandleSource, config: SnrOmegaConfig): SnrOmegaFrame {
        if (!source.isTrustworthy) return SnrOmegaFrame(key, SnrFrameStatus.SAMPLE_DATA)
        return withContext(dispatcher) {
            val bars = history.atReplayClock(key, visible)
            val analysis = analyze(key, bars, config, SnrScope.REPLAY)
            SnrOmegaFrame(
                key, SnrFrameStatus.REPLAY,
                analysis = analysis,
                verdict = SnrExecutionGate.judge(analysis, key.timeframe, 0L, config, isReplay = true),
                card = cardFor(analysis),
                historyBars = bars.size,
                historyStart = bars.firstOrNull()?.timestamp,
            )
        }
    }

    private suspend fun frame(
        key: SnrSeriesKey,
        candles: List<Candle>,
        config: SnrOmegaConfig,
        status: SnrFrameStatus,
        message: String?,
        vetoed: Boolean,
        now: Long,
    ): SnrOmegaFrame {
        // A tick changes neither the closed bars nor the answer.
        val known = memo
        val analysis = if (known != null && known.key == key && known.candles === candles && known.config == config.engineKey()) {
            known.analysis
        } else {
            analyze(key, candles, config, SnrScope.LIVE).also { memo = Memo(key, config.engineKey(), candles, it) }
        }
        return SnrOmegaFrame(
            key, status, message,
            analysis = analysis,
            verdict = SnrExecutionGate.judge(analysis, key.timeframe, now, config, vetoed = vetoed),
            card = cardFor(analysis),
            historyBars = candles.size,
            historyStart = candles.firstOrNull()?.timestamp,
            announced = announced?.takeIf { it.first == key }?.second.orEmpty(),
        )
    }

    private suspend fun analyze(key: SnrSeriesKey, candles: List<Candle>, config: SnrOmegaConfig, scope: SnrScope): SnrOmegaAnalysis {
        val context = currentCoroutineContext()
        return engine.analyze(key.symbol, key.provider, key.timeframe, candles, config, scope) { context.ensureActive() }
    }

    private fun cardFor(a: SnrOmegaAnalysis): SnrModelCard =
        SnrModelRegistry.cardFor(a.symbol, a.timeframe, a.engineVersion, a.modelVersion, a.configVersion)

    /** [frame] with the live conditions judged again, after the risk veto became known. */
    fun rejudge(frame: SnrOmegaFrame, config: SnrOmegaConfig, vetoed: Boolean, now: Long = System.currentTimeMillis()): SnrOmegaFrame {
        val analysis = frame.analysis ?: return frame
        if (frame.status == SnrFrameStatus.REPLAY) return frame
        return frame.copy(verdict = SnrExecutionGate.judge(analysis, frame.key.timeframe, now, config, vetoed = vetoed))
    }

    /**
     * Store the frame and, if the trader asked for alerts, announce a new setup.
     *
     * @param vetoChecked whether the risk and psychology veto has already judged
     *   this closed bar. Until it has, the setup is stored but not announced.
     *
     * The alert is claimed in the database first. If the app dies between the two
     * the alert is lost, which is the safe side: it can never be sent twice.
     */
    suspend fun commit(
        frame: SnrOmegaFrame,
        config: SnrOmegaConfig,
        vetoChecked: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Unit = withContext(dispatcher) {
        if (frame.status != SnrFrameStatus.READY) return@withContext
        val analysis = frame.analysis ?: return@withContext
        val verdict = frame.verdict ?: return@withContext
        val fresh = verdict.freshSignal
        val mayAlert = vetoChecked && config.alertsEnabled && SnrRejection.RISK_VETO !in verdict.reasons
        commitLock.withLock {
            if (committed?.first === analysis && committed?.second == mayAlert) return@withContext
            records.save(analysis, config, fresh, now)
            if (fresh != null) {
                val spacing = config.sanitized().maxConfirmationBars * frame.key.timeframe.minutes * 60_000L
                if (mayAlert && records.claimAlert(fresh, spacing, now)) notifier.setup(fresh, frame.card)
                refreshAnnounced(frame.key)
            }
            committed = analysis to mayAlert
        }
    }

    private suspend fun refreshAnnounced(key: SnrSeriesKey) {
        val rows = runCatchingUnlessCancelled { records.liveSignals(key.provider, key.symbol, key.timeframe, 0L) }
        announced = key to rows.orEmpty()
    }

    /** Stored experiments, with the holdout result that ships with the app among them. */
    suspend fun reports(): List<SnrReport> {
        records.addReport(SnrModelRegistry.holdoutReport)
        return records.reports()
    }

    /** Forget cached history and results, after the data provider changed. */
    fun reset() {
        history.clear()
        memo = null
        announced = null
    }

    private suspend fun <T> runCatchingUnlessCancelled(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

/** Evidence for the fusion audit: only a signal confirmed on the newest closed bar. */
fun SnrOmegaFrame.fusionEvidence(): SignalFusionEngine.SnrOmegaEvidence? {
    if (status != SnrFrameStatus.READY) return null
    val signal = analysis?.latestSignal ?: return null
    val model = card ?: return null
    return SignalFusionEngine.SnrOmegaEvidence(
        direction = signal.direction,
        score = signal.evidence,
        mayVote = model.mayVote,
        detail = "${signal.setup.label} · ${model.validation.label}",
    )
}

/**
 * Signals placed on the chart by candle time.
 *
 * Bar numbers would be wrong: the engine's history is deeper than the chart's.
 * Signals older than the first chart bar have no candle to sit on and are left out.
 */
fun SnrOmegaFrame.chartSignals(candles: List<Candle>, latestConfirmedIndex: Int): List<ChartSignal> {
    val result = analysis ?: return emptyList()
    if (candles.isEmpty()) return emptyList()
    fun indexOf(timestamp: Long) = candles.binarySearchBy(timestamp) { it.timestamp }

    val placed = LinkedHashMap<String, ChartSignal>()
    // As announced comes first: later settings must not replace what the trader was told.
    for (record in announced) {
        val index = indexOf(record.timestamp).takeIf { it >= 0 } ?: continue
        val id = SignalIdentity.snrOmega(key.symbol, key.timeframe, record.timestamp, record.direction)
        placed[id] = chartSignal(
            id, record.direction, record.entry, record.stopLoss, record.takeProfit, index, record.timestamp,
            record.evidence, live = index == latestConfirmedIndex, setup = record.setup.lowercase().replace('_', ' '),
            configVersion = record.configVersion,
        )
    }
    for (signal in result.signals) {
        val index = indexOf(signal.timestamp).takeIf { it >= 0 } ?: continue
        val id = SignalIdentity.snrOmega(key.symbol, key.timeframe, signal.timestamp, signal.direction)
        placed.getOrPut(id) { signal.toChartSignal(id, index, latestConfirmedIndex, status) }
    }
    return placed.values.toList()
}

private fun SnrSignal.toChartSignal(id: String, index: Int, latestConfirmedIndex: Int, status: SnrFrameStatus) = chartSignal(
    id, direction, entry, stopLoss, takeProfit, index, timestamp, evidence,
    live = index == latestConfirmedIndex && (status == SnrFrameStatus.READY || status == SnrFrameStatus.REPLAY),
    setup = setup.label, configVersion = configVersion,
)

@Suppress("LongParameterList")
private fun chartSignal(
    id: String,
    direction: Direction,
    entry: Double,
    stopLoss: Double,
    takeProfit: Double,
    index: Int,
    timestamp: Long,
    evidence: Int,
    live: Boolean,
    setup: String,
    configVersion: String,
) = ChartSignal(
    id = id,
    source = SignalSource.SNR_OMEGA,
    direction = direction,
    entry = entry,
    sl = stopLoss,
    tp = takeProfit,
    barIndex = index,
    timestamp = timestamp,
    confidence = evidence / 100.0,
    isLive = live,
    label = "SNR OMEGA · $setup · score $evidence",
    eventKey = id,
    variant = configVersion,
)

/** Adds what SNR OMEGA sees to the explanation. A note to read, never an input to the decision. */
fun MarketExplanation.withSnrOmega(frame: SnrOmegaFrame?): MarketExplanation {
    val note = SnrExplanation.note(
        frame?.analysis ?: return this, frame.verdict ?: return this, frame.card ?: return this,
    ) ?: return this
    return copy(mentorNotes = mentorNotes + note)
}
