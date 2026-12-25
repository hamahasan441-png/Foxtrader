package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** Immutable records of signals and forecasts, keyed by unique id. */
data class DeepNumerologyArchive(
    val signals: List<NumerologySignal> = emptyList(),
    val forecasts: List<NumerologyForecast> = emptyList(),
)

/**
 * First-shown records are immutable: projection fields never change, a resolved
 * outcome is never replaced, and a later run can only add new records or fill
 * the outcome of a record that was still open. Forecast updates append new
 * forecasts; the original forecast is preserved. Signals are never dropped;
 * only old resolved forecasts are trimmed beyond the retention cap.
 */
object NumerologyArchive {
    fun merge(previous: DeepNumerologyArchive, fresh: DeepNumerologyArchive): DeepNumerologyArchive {
        val prevSignals = previous.signals.associateBy { it.id }
        val freshSignals = fresh.signals.associateBy { it.id }
        val signalIds = LinkedHashSet<String>().apply {
            addAll(previous.signals.map { it.id })
            addAll(fresh.signals.map { it.id })
        }
        val signals = signalIds.mapNotNull { id ->
            val p = prevSignals[id]
            val f = freshSignals[id]
            when {
                p == null -> f
                f == null -> p
                p.outcome != SignalOutcome.UNRESOLVED -> p
                f.outcome != SignalOutcome.UNRESOLVED -> p.copy(
                    outcome = f.outcome,
                    phase = NumerologyPhase.RESOLVED,
                    resolvedAtMs = f.resolvedAtMs,
                    exitPrice = f.exitPrice,
                    rGross = f.rGross,
                    rNet = f.rNet,
                )
                else -> p
            }
        }.sortedBy { it.confirmationTimeMs }

        val prevForecasts = previous.forecasts.associateBy { it.id }
        val freshForecasts = fresh.forecasts.associateBy { it.id }
        val forecastIds = LinkedHashSet<String>().apply {
            addAll(previous.forecasts.map { it.id })
            addAll(fresh.forecasts.map { it.id })
        }
        val mergedForecasts = forecastIds.mapNotNull { id ->
            val p = prevForecasts[id]
            val f = freshForecasts[id]
            when {
                p == null -> f
                f == null -> p
                p.resolved -> p
                f.resolved -> p.copy(
                    resolved = true,
                    interacted = f.interacted,
                    interactionTimeMs = f.interactionTimeMs,
                    reactionDirection = f.reactionDirection,
                    resolutionNote = f.resolutionNote,
                )
                else -> p
            }
        }.sortedBy { it.createdAtMs }
        val forecasts = if (mergedForecasts.size > NumerologySpec.MAX_FORECASTS_RETAINED) {
            val unresolved = mergedForecasts.filter { !it.resolved }
            val resolved = mergedForecasts.filter { it.resolved }
            val keep = (NumerologySpec.MAX_FORECASTS_RETAINED - unresolved.size)
                .coerceAtLeast(NumerologySpec.MAX_FORECASTS_RETAINED / 2)
            (unresolved + resolved.takeLast(keep)).sortedBy { it.createdAtMs }
        } else mergedForecasts
        return DeepNumerologyArchive(signals, forecasts)
    }
}

/**
 * Deep Numerology V3: a standalone, causal, non-repainting numerical study.
 *
 * Layers (see [NumerologyIntelligence]):
 * 1. discovery: projections from enabled engines on confirmed swing anchors;
 * 2. adaptive clustering: ATR- and tick-aware clusters, matched to persistent
 *    zone sessions with freshness, touch/rejection history, invalidation, expiry;
 * 3. independent evidence: convergence counts evidence families, never
 *    correlated engine formulas;
 * 4. market context: trend, volatility, structure, sweep and session tags from
 *    closed bars up to the decision bar;
 * 5. price reaction: an explicit state machine ending in a closed-candle rule;
 * 6. signal governor: per-zone and global limits, cooldown, ATR separation,
 *    opposing-conflict block, zone reset re-entry and spread rejection;
 * 7. statistical gate: net-of-cost evidence with block-bootstrap intervals;
 * 8. archive: immutable first-shown records, persisted by the caller.
 *
 * For every closed bar t the engine uses only bars 0..t. A swing pivot at p is
 * usable only on bar p + lookback. Cycle context is rebuilt on a fixed stride
 * that depends only on t. The same scan produces the same records for a prefix
 * and for the full series, for every bar inside the prefix.
 *
 * Same-bar ambiguity rule: when a later bar touches both the stop and the
 * target, the stop is taken (conservative). Expiry closes at the horizon close.
 */
object DeepNumerologyEngine {
    const val ATR_PERIOD = 14
    const val MAX_ZONES = 14
    const val MIN_ENGINES_PER_ZONE = 2
    const val MIN_CALIBRATION_SAMPLE = 10
    private const val MAX_PROJECTIONS = 260
    private const val MAX_WATCHES = 6
    private const val MAX_SESSIONS = 80
    private const val MAX_NEW_FORECASTS_PER_BAR = 2
    private const val FRACTAL_STRIDE_MULTIPLIER = 4
    private val FIB_RETRACE = doubleArrayOf(0.236, 0.382, 0.5, 0.618, 0.786)
    private val FIB_EXTEND = doubleArrayOf(1.272, 1.618, 2.0, 2.618)
    // 36, 72 and 144 cells are the same angles as Square-of-Nine 90, 180 and 360 degrees,
    // so they are excluded here to keep the two engines independent in convergence scoring.
    private val G144_CELLS = longArrayOf(12, 24, 48, 96, 120)
    private val LUCAS_VALUES = longArrayOf(4, 7, 11, 18, 29, 47)

    private enum class PivotKind { LOW, HIGH }

    private data class Anchor(val bar: Int, val timeMs: Long, val price: Double, val kind: PivotKind)

    /** Persistent zone session. Its centre is fixed at discovery so the id and level never repaint. */
    private class ZoneSession(
        override val id: String,
        val role: ZoneRole,
        val center: Double,
        halfWidth: Double,
        val firstSeenBar: Int,
        val firstSeenTimeMs: Long,
    ) : ZoneSessionView {
        var halfWidth: Double = halfWidth
        var low: Double = center - halfWidth
        var high: Double = center + halfWidth
        var lastSeenBar: Int = firstSeenBar
        var lastTouchedBar: Int = Int.MIN_VALUE
        var touches: Int = 0
        var rejections: Int = 0
        var signals: Int = 0
        var lastSignalBar: Int = Int.MIN_VALUE
        override var resetReady: Boolean = false
        var invalidated: Boolean = false
        var expired: Boolean = false
        var state: ZoneState = ZoneState.DISCOVERED
        var stateReason: String = ""
        var forecastId: String? = null
        var lastEngines: Set<NumerologyEngine> = emptySet()
        var lastProjections: List<NumerologyProjection> = emptyList()
        var lastScore: Double = 0.0
        var lastConvergence: Double = 0.0
        var lastReliability: Double = 0.0
        var lastPhaseAlignment: Double = 0.0
        var lastStability: Double = 0.0
        var lastFamilies: Int = 0
        val terminal: Boolean get() = invalidated || expired
    }

    private data class ZoneCandidate(
        val center: Double,
        val halfSpread: Double,
        val low: Double,
        val high: Double,
        val role: ZoneRole,
        val engines: Set<NumerologyEngine>,
        val families: Int,
        val projections: List<NumerologyProjection>,
        val convergence: Double,
        val reliability: Double,
        val phaseAlignment: Double,
        val stability: Double,
        val score: Double,
    )

    private class OpenSignal(val index: Int)
    private class OpenForecast(val index: Int)

    /** Online evidence counters used while the scan is still running. */
    private class ValidationCounters {
        private val n = NumerologyEngine.entries.size
        private val wins = IntArray(n)
        private val losses = IntArray(n)
        private val closed = IntArray(n)
        private val netSum = DoubleArray(n)
        private val grossProfit = DoubleArray(n)
        private val grossLoss = DoubleArray(n)
        private val netValues = Array(n) { ArrayList<Double>() }
        private val costsCovered = BooleanArray(n) { true }

        fun record(s: NumerologySignal) {
            if (s.outcome == SignalOutcome.UNRESOLVED || s.outcome == SignalOutcome.VOID) return
            val r = s.rNet ?: s.rGross ?: 0.0
            val hasCost = s.spread + s.commission + s.slippage > 0.0
            for (e in s.engines) {
                val i = e.ordinal
                closed[i]++
                netSum[i] += r
                netValues[i] += r
                if (r > 0.0) grossProfit[i] += r else if (r < 0.0) grossLoss[i] -= r
                if (s.outcome == SignalOutcome.WIN) wins[i]++
                if (s.outcome == SignalOutcome.LOSS) losses[i]++
                if (!hasCost) costsCovered[i] = false
            }
        }

        fun reliability(e: NumerologyEngine): Double =
            ResonanceScoring.reliability(wins[e.ordinal], wins[e.ordinal] + losses[e.ordinal])

        fun gate(e: NumerologyEngine, cfg: DeepNumerologySettings): EvidenceGate {
            val i = e.ordinal
            val pf = if (grossLoss[i] > 0.0) grossProfit[i] / grossLoss[i] else null
            return NumerologyStats.evaluateGate(
                NumerologyStats.GateInput(
                    engine = e,
                    enabled = e in cfg.enabledEngines,
                    resolvedCount = closed[i],
                    wins = wins[i],
                    losses = losses[i],
                    netRs = netValues[i],
                    profitFactor = pf,
                    costsCovered = closed[i] > 0 && costsCovered[i],
                    cfg = cfg,
                ),
            )
        }
    }

    /**
     * Analyses closed [candles] (oldest first) for one symbol and timeframe.
     * [barMs] is the nominal bar length in milliseconds. Set [preferLiveKind]
     * for a live feed: signals confirmed on the newest bar are tagged LIVE and
     * everything older stays HISTORICAL_BACKTEST.
     */
    fun analyse(
        symbol: String,
        timeframeLabel: String,
        provider: String,
        candles: List<Candle>,
        barMs: Long,
        settings: DeepNumerologySettings = DeepNumerologySettings(),
        previous: DeepNumerologyArchive = DeepNumerologyArchive(),
        preferLiveKind: Boolean = false,
        research: ResearchReport? = null,
    ): DeepNumerologyAnalysis {
        val cfg = settings.sanitized()
        val hash = cfg.parameterHash()
        val base = DeepNumerologyAnalysis(
            symbol = symbol,
            timeframe = timeframeLabel,
            provider = provider,
            parametersHash = hash,
            formulaVersion = cfg.formulaVersion,
        )
        val bars = candles
            .asSequence()
            .filter {
                it.timestamp >= 0L && it.open.isFinite() && it.high.isFinite() && it.low.isFinite() && it.close.isFinite() &&
                    it.close > 0.0 && it.low > 0.0 && it.high >= it.low && it.high > 0.0
            }
            .sortedBy { it.timestamp }
            .distinctBy { it.timestamp }
            .toList()
            .takeLast(NumerologySpec.MAX_BARS)
        if (bars.size < NumerologySpec.MIN_BARS || barMs <= 0L) {
            val merged = NumerologyArchive.merge(previous, DeepNumerologyArchive())
            return base.copy(
                barsAnalysed = bars.size,
                signals = merged.signals,
                forecasts = merged.forecasts,
                noSignalReason = "Need at least ${NumerologySpec.MIN_BARS} closed bars (have ${bars.size}).",
            )
        }
        val n = bars.size
        val open = DoubleArray(n) { bars[it].open }
        val high = DoubleArray(n) { bars[it].high }
        val low = DoubleArray(n) { bars[it].low }
        val close = DoubleArray(n) { bars[it].close }
        val time = LongArray(n) { bars[it].timestamp }
        val atr = DoubleArray(n)
        val logClose = DoubleArray(n) { ln(close[it]) }
        val ema20 = DoubleArray(n)
        val ema50 = DoubleArray(n)
        val atrMean100 = DoubleArray(n)
        val priorHigh20 = DoubleArray(n)
        val priorLow20 = DoubleArray(n)
        val priorHigh20Before = DoubleArray(n)
        val priorLow20Before = DoubleArray(n)
        var gaps = 0
        val k20 = 2.0 / 21.0
        val k50 = 2.0 / 51.0
        var atrWindowSum = 0.0
        for (i in 0 until n) {
            val prevClose = if (i == 0) open[0] else close[i - 1]
            val tr = max(high[i], prevClose) - min(low[i], prevClose)
            atr[i] = if (i == 0) tr else atr[i - 1] + (tr - atr[i - 1]) / ATR_PERIOD
            ema20[i] = if (i == 0) close[0] else close[i] * k20 + ema20[i - 1] * (1.0 - k20)
            ema50[i] = if (i == 0) close[0] else close[i] * k50 + ema50[i - 1] * (1.0 - k50)
            atrWindowSum += atr[i]
            if (i >= 100) atrWindowSum -= atr[i - 100]
            atrMean100[i] = if (i == 0) atr[0] else atrWindowSum / min(i + 1, 100).toDouble()
            if (i > 0) {
                val dt = time[i] - time[i - 1]
                if (dt > barMs + barMs / 2) gaps++
                var hi = Double.NEGATIVE_INFINITY
                var lo = Double.POSITIVE_INFINITY
                for (j in max(0, i - 20) until i) {
                    if (high[j] > hi) hi = high[j]
                    if (low[j] < lo) lo = low[j]
                }
                priorHigh20[i] = hi
                priorLow20[i] = lo
                var hiB = Double.NaN
                var loB = Double.NaN
                val fromB = max(0, i - 40)
                val toB = i - 20
                if (toB > fromB) {
                    var h2 = Double.NEGATIVE_INFINITY
                    var l2 = Double.POSITIVE_INFINITY
                    for (j in fromB until toB) {
                        if (high[j] > h2) h2 = high[j]
                        if (low[j] < l2) l2 = low[j]
                    }
                    hiB = h2
                    loB = l2
                }
                priorHigh20Before[i] = hiB
                priorLow20Before[i] = loB
            } else {
                priorHigh20[i] = high[0]
                priorLow20[i] = low[0]
                priorHigh20Before[i] = Double.NaN
                priorLow20Before[i] = Double.NaN
            }
        }
        val enabled = cfg.enabledEngines
        val lookback = cfg.swingLookback
        val horizonMs = cfg.horizonBars * barMs
        val lastBarCloseMs = time[n - 1] + barMs
        val scope = "$symbol|$timeframeLabel"

        val anchors = ArrayList<Anchor>()
        val counters = ValidationCounters()
        val signals = ArrayList<NumerologySignal>()
        val forecasts = ArrayList<NumerologyForecast>()
        val signalKeys = HashSet<String>()
        val forecastKeys = HashSet<String>()
        val openSignals = ArrayList<OpenSignal>()
        val openForecasts = ArrayList<OpenForecast>()
        val sessions = LinkedHashMap<String, ZoneSession>()
        val governor = SignalGovernor(cfg)

        var ctx = CycleContext()
        var ctxBar = -1_000_000
        var lastFractal: FractalMath.Result? = null
        var ctxStep = 0
        var lastZones: List<ResonanceZone> = emptyList()
        var lastProjections: List<NumerologyProjection> = emptyList()
        var barSnap: Probabilities? = null

        for (t in 0 until n) {
            // Probabilities are computed at most once per bar and only when a record needs them.
            barSnap = null
            // 1. A swing pivot at p becomes known only on bar p + lookback.
            if (t >= 2 * lookback) {
                val p = t - lookback
                if (isPivotLow(low, p, lookback)) anchors += Anchor(p, time[p], low[p], PivotKind.LOW)
                if (isPivotHigh(high, p, lookback)) anchors += Anchor(p, time[p], high[p], PivotKind.HIGH)
                while (anchors.size > cfg.maxAnchors) anchors.removeAt(0)
            }

            // 2. Causal cycle context, refreshed on a fixed stride that depends only on t.
            // The fractal block is heavier, so it is refreshed every fourth context step.
            // All conditions depend only on t, never on where the data ends.
            if (t >= 63 && t - ctxBar >= cfg.contextStride) {
                val needFractal = lastFractal == null || ctxStep % FRACTAL_STRIDE_MULTIPLIER == 0
                val built = computeContextInternal(logClose, close, atr, t, if (needFractal) null else lastFractal)
                ctx = built.first
                lastFractal = built.second
                ctxBar = t
                ctxStep++
            }

            // 3. Projections and adaptive clusters from anchors confirmed at or before bar t.
            val price = close[t]
            val barAtr = atr[t]
            val tick = if (t >= 1 && barAtr > 0.0 && price > 0.0) {
                if (cfg.tickSize > 0.0) cfg.tickSize else max(barAtr / 144.0, price * 1e-7)
            } else 0.0
            if (t >= 1 && barAtr > 0.0 && tick > 0.0) {
                lastProjections = buildProjections(anchors, t, price, barAtr, tick, cfg, enabled)
                val candidates = clusterCandidates(lastProjections, t, price, barAtr, tick, ctx, cfg, counters)
                matchSessions(candidates, sessions, t, time[t], barAtr, tick, cfg, scope)
            } else {
                lastProjections = emptyList()
            }

            // 4. Resolve forecasts and signals that were created on an earlier bar.
            // Only open records are visited, so the scan stays linear in the number of records.
            val closeTime = time[t] + barMs
            var fi = 0
            while (fi < openForecasts.size) {
                val idx = openForecasts[fi].index
                val f = forecasts[idx]
                if (!f.resolved && f.barIndex < t) {
                    val r = resolveForecast(f, t, closeTime, high[t], low[t], close[t])
                    if (r.resolved) {
                        forecasts[idx] = r
                        openForecasts.removeAt(fi)
                        continue
                    }
                }
                fi++
            }
            var si = 0
            while (si < openSignals.size) {
                val idx = openSignals[si].index
                val s = signals[idx]
                if (s.isOpen && s.barOpenTimeMs < time[t]) {
                    val r = resolveSignal(s, time[t], closeTime, high[t], low[t], open[t], close[t])
                    if (!r.isOpen) {
                        signals[idx] = r
                        counters.record(r)
                        governor.onResolved(r, t)
                        openSignals.removeAt(si)
                        continue
                    }
                }
                si++
            }

            // 5. Zone lifecycle on bar t: touch, rejection, reset, invalidation and expiry.
            val prevHigh = if (t > 0) high[t - 1] else high[t]
            val prevLow = if (t > 0) low[t - 1] else low[t]
            val invBuf = cfg.invalidateBufferAtr * barAtr
            val resetDist = cfg.resetDistanceAtr * barAtr
            val iterator = sessions.values.iterator()
            while (iterator.hasNext()) {
                val s = iterator.next()
                if (s.terminal) {
                    iterator.remove()
                    continue
                }
                // A zone discovered on this bar starts at DISCOVERED/WATCHING: the discovery bar
                // is not counted as a touch, so a touch always happens on a later closed bar.
                if (s.firstSeenBar == t) {
                    if (barAtr > 0.0 && abs(price - s.center) / barAtr <= 1.0) s.state = ZoneState.WATCHING
                    continue
                }
                val touched = low[t] <= s.high && high[t] >= s.low
                val closedBack = if (s.role == ZoneRole.SUPPORT) close[t] > s.high else close[t] < s.low
                if (touched) {
                    s.touches++
                    s.lastTouchedBar = t
                    if (closedBack) s.rejections++
                    if (s.state.ordinal <= ZoneState.TOUCHED.ordinal) s.state = ZoneState.TOUCHED
                }
                if (s.signals > 0 && (close[t] > s.high + resetDist || close[t] < s.low - resetDist)) {
                    s.resetReady = true
                }
                val broken = if (s.role == ZoneRole.SUPPORT) close[t] < s.low - invBuf else close[t] > s.high + invBuf
                if (broken) {
                    s.invalidated = true
                    s.state = ZoneState.INVALIDATED
                    s.stateReason = "closed beyond zone by ${"%.2f".format(cfg.invalidateBufferAtr)} ATR"
                    iterator.remove()
                    continue
                }
                val age = t - s.firstSeenBar
                val untouchedTooLong = s.touches == 0 && age > cfg.zoneExpiryBars
                val touchedTooLong = s.touches > 0 && t - s.lastTouchedBar > cfg.zoneExpiryBars
                if (age > cfg.maxZoneAgeBars || untouchedTooLong || touchedTooLong) {
                    s.expired = true
                    s.state = ZoneState.EXPIRED
                    s.stateReason = if (untouchedTooLong) "expired without a touch" else "expired after last touch"
                    iterator.remove()
                    continue
                }
                if (s.touches == 0 && s.state == ZoneState.DISCOVERED) {
                    val dist = abs(price - s.center) / barAtr
                    if (dist <= 1.0) s.state = ZoneState.WATCHING
                }
            }
            while (sessions.size > MAX_SESSIONS) {
                val oldest = sessions.values.minByOrNull { it.lastSeenBar } ?: break
                oldest.expired = true
                oldest.state = ZoneState.EXPIRED
                oldest.stateReason = "session cap"
                sessions.remove(oldest.id)
            }

            // 6. Signal confirmation and zone forecasts on bar t.
            val ordered = sessions.values.filter { !it.terminal && it.lastEngines.isNotEmpty() }
                .sortedByDescending { it.lastScore }
                .take(MAX_ZONES)
            val signaledDirections = HashSet<SignalDirection>()
            var newForecasts = 0
            val activeOpen = openSignals.mapTo(ArrayList()) { signals[it.index] }
            for (s in ordered) {
                val direction = when (s.role) {
                    ZoneRole.SUPPORT -> SignalDirection.BUY
                    ZoneRole.RESISTANCE -> SignalDirection.SELL
                    ZoneRole.NEUTRAL -> null
                } ?: continue
                val qualifying = s.lastScore >= cfg.minResonanceScore && s.touches >= 1
                if (qualifying && t > s.firstSeenBar && direction !in signaledDirections) {
                    val confirmed = PriceReaction.confirmed(
                        rule = cfg.confirmationRule,
                        direction = direction,
                        zoneLow = s.low,
                        zoneHigh = s.high,
                        open = open[t],
                        high = high[t],
                        low = low[t],
                        close = close[t],
                        prevHigh = prevHigh,
                        prevLow = prevLow,
                        atr = barAtr,
                    )
                    if (confirmed) {
                        val buffer = cfg.stopBufferAtr * barAtr
                        val entry = close[t]
                        val stop = if (direction == SignalDirection.BUY) min(s.low, low[t]) - buffer else max(s.high, high[t]) + buffer
                        val risk = if (direction == SignalDirection.BUY) entry - stop else stop - entry
                        if (risk > 0.0 && risk.isFinite()) {
                            val sessionView: ZoneSessionView = s
                            val decision = governor.decide(sessionView, direction, t, barAtr, entry, activeOpen)
                            if (decision.allowed && signalIdFor(symbol, timeframeLabel, closeTime, direction) !in signalKeys) {
                                val target = entry + direction.sign * cfg.targetR * risk
                                val confirmationTimeMs = closeTime
                                val expiry = confirmationTimeMs + horizonMs
                                val validated = s.lastEngines.all { counters.gate(it, cfg).validated }
                                val phase = if (validated) NumerologyPhase.VALIDATED_SIGNAL else NumerologyPhase.CONFIRMATION
                                val signalId = signalIdFor(symbol, timeframeLabel, confirmationTimeMs, direction)
                                val kind = if (preferLiveKind && confirmationTimeMs >= lastBarCloseMs) RecordKind.LIVE else RecordKind.HISTORICAL_BACKTEST
                                val snap = barSnap ?: probabilities(forecasts, signals).also { barSnap = it }
                                val uncertainty = (s.high - s.low) / (2.0 * barAtr) + 0.25
                                val forecastId = "fs|$signalId"
                                if (forecastId !in forecastKeys) {
                                    forecastKeys += forecastId
                                    val paired = NumerologyForecast(
                                        id = forecastId,
                                        symbol = symbol,
                                        timeframe = timeframeLabel,
                                        provider = provider,
                                        createdAtMs = confirmationTimeMs,
                                        dataCutoffMs = time[t],
                                        barIndex = t,
                                        zoneLow = min(entry, target),
                                        zoneHigh = max(entry, target),
                                        zoneCenter = target,
                                        zoneScore = s.lastScore,
                                        engines = s.lastEngines,
                                        directionBias = direction,
                                        intervalLow = min(entry, target),
                                        intervalHigh = max(entry, target),
                                        earliestInteractionMs = confirmationTimeMs,
                                        latestInteractionMs = expiry,
                                        interactionProbability = snap.interaction,
                                        upReactionProbability = snap.up,
                                        downReactionProbability = snap.down,
                                        continuationProbability = snap.continuation(direction),
                                        uncertaintyAtr = uncertainty,
                                        supportingSample = snap.sample(),
                                        formulaVersion = cfg.formulaVersion,
                                        parameterHash = hash,
                                        recordKind = kind,
                                    )
                                    forecasts += paired
                                    openForecasts += OpenForecast(forecasts.lastIndex)
                                }
                                signalKeys += signalId
                                val context = marketContext(t, high, low, close, time, barAtr, ema20, ema50, atrMean100, priorHigh20, priorLow20, priorHigh20Before, priorLow20Before)
                                val features = LinkedHashMap<String, Double>()
                                features.putAll(context.features())
                                features["zoneScore"] = s.lastScore
                                features["convergence"] = s.lastConvergence
                                features["reliability"] = s.lastReliability
                                features["phaseAlignment"] = s.lastPhaseAlignment
                                features["stability"] = s.lastStability
                                features["engines"] = s.lastEngines.size.toDouble()
                                features["families"] = s.lastFamilies.toDouble()
                                features["touches"] = s.touches.toDouble()
                                features["rejections"] = s.rejections.toDouble()
                                features["zoneAgeBars"] = (t - s.firstSeenBar).toDouble()
                                features["atr"] = barAtr
                                features["riskAtr"] = risk / barAtr
                                features["costAtr"] = (cfg.spread + cfg.commission + cfg.slippage) / barAtr
                                features["confirmationRule"] = cfg.confirmationRule.ordinal.toDouble()
                                features["cycleLocking"] = ctx.cycleLocking
                                features["scaleLocking"] = ctx.scaleLocking
                                features["harmonicPeriod"] = ctx.harmonicPeriodBars ?: 0.0
                                features["hurst"] = ctx.hurst ?: 0.0
                                val created = NumerologySignal(
                                    id = signalId,
                                    symbol = symbol,
                                    timeframe = timeframeLabel,
                                    provider = provider,
                                    direction = direction,
                                    zoneId = s.id,
                                    barOpenTimeMs = time[t],
                                    confirmationTimeMs = confirmationTimeMs,
                                    dataCutoffMs = time[t],
                                    anchorTimeUtcMs = s.lastProjections.maxOfOrNull { it.anchorTimeUtcMs } ?: s.firstSeenTimeMs,
                                    zoneLow = s.low,
                                    zoneHigh = s.high,
                                    zoneCenter = s.center,
                                    zoneScore = s.lastScore,
                                    engines = s.lastEngines,
                                    entry = entry,
                                    stop = stop,
                                    target = target,
                                    horizonBars = cfg.horizonBars,
                                    expiryTimeMs = expiry,
                                    spread = cfg.spread,
                                    commission = cfg.commission,
                                    phaseAtCreation = phase,
                                    validatedAtCreation = validated,
                                    formulaVersion = cfg.formulaVersion,
                                    parameterHash = hash,
                                    forecastId = forecastId,
                                    featureSnapshot = features,
                                    recordKind = kind,
                                    dataQuality = "gaps=$gaps;context=${context.trend.label}/${context.volatility.label}/${context.session.label}",
                                    outcome = SignalOutcome.UNRESOLVED,
                                    phase = phase,
                                    discoveryTimeMs = s.firstSeenTimeMs,
                                    slippage = cfg.slippage,
                                )
                                signals += created
                                openSignals += OpenSignal(signals.lastIndex)
                                activeOpen += created
                                signaledDirections += direction
                                s.signals++
                                s.lastSignalBar = t
                                s.resetReady = false
                                s.state = if (validated) ZoneState.VALIDATED else ZoneState.TRIGGERED
                                s.stateReason = "signal emitted"
                            } else if (!decision.allowed) {
                                s.state = if (decision.reason == "opposing_open") ZoneState.CONFLICTED else ZoneState.REJECTED
                                s.stateReason = decision.reason
                            }
                        }
                    }
                }
                // Zone forecasts before confirmation: one per zone session, near price, bounded per bar.
                if (qualifying && s.forecastId == null && newForecasts < MAX_NEW_FORECASTS_PER_BAR &&
                    t > s.firstSeenBar && abs(price - s.center) <= 2.0 * barAtr
                ) {
                    val id = "f|$symbol|$timeframeLabel|${s.id}|$closeTime"
                    if (id !in forecastKeys) {
                        val kind = if (preferLiveKind && closeTime >= lastBarCloseMs) RecordKind.LIVE else RecordKind.HISTORICAL_BACKTEST
                        val snap = barSnap ?: probabilities(forecasts, signals).also { barSnap = it }
                        forecastKeys += id
                        forecasts += NumerologyForecast(
                            id = id,
                            symbol = symbol,
                            timeframe = timeframeLabel,
                            provider = provider,
                            createdAtMs = closeTime,
                            dataCutoffMs = time[t],
                            barIndex = t,
                            zoneLow = s.low,
                            zoneHigh = s.high,
                            zoneCenter = s.center,
                            zoneScore = s.lastScore,
                            engines = s.lastEngines,
                            directionBias = direction,
                            intervalLow = s.low,
                            intervalHigh = s.high,
                            earliestInteractionMs = closeTime,
                            latestInteractionMs = closeTime + horizonMs,
                            interactionProbability = snap.interaction,
                            upReactionProbability = snap.up,
                            downReactionProbability = snap.down,
                            continuationProbability = snap.continuation(direction),
                            uncertaintyAtr = (s.high - s.low) / (2.0 * barAtr) + 0.25,
                            supportingSample = snap.sample(),
                            formulaVersion = cfg.formulaVersion,
                            parameterHash = hash,
                            recordKind = kind,
                        )
                        openForecasts += OpenForecast(forecasts.lastIndex)
                        s.forecastId = id
                        newForecasts++
                    }
                }
            }

            // 7. Reporting zones at bar t.
            lastZones = sessions.values
                .filter { !it.terminal && it.lastEngines.isNotEmpty() }
                .sortedByDescending { it.lastScore }
                .take(MAX_ZONES)
                .map { s ->
                val age = t - s.firstSeenBar
                val freshness = ResonanceScoring.freshness(if (s.touches > 0) t - s.lastTouchedBar else age)
                ResonanceZone(
                    id = s.id,
                    low = s.low,
                    high = s.high,
                    center = s.center,
                    role = s.role,
                    projections = s.lastProjections,
                    engines = s.lastEngines,
                    score = s.lastScore,
                    convergence = s.lastConvergence,
                    reliability = s.lastReliability,
                    phaseAlignment = s.lastPhaseAlignment,
                    stability = s.lastStability,
                    firstSeenBar = s.firstSeenBar,
                    active = !s.terminal,
                    independentFamilies = s.lastFamilies,
                    freshness = freshness,
                    ageBars = age,
                    touches = s.touches,
                    rejections = s.rejections,
                    state = s.state,
                    stateReason = s.stateReason,
                )
            }
        }

        // 8. Live state, gates and archive at the newest bar.
        val outCtx = if (ctxBar == n - 1) ctx else computeContext(logClose, close, atr, n - 1)
        val lastPrice = close[n - 1]
        val lastAtr = atr[n - 1].takeIf { it > 0.0 } ?: 1e-12
        val watches = lastZones
            .filter { it.active && it.score >= cfg.minResonanceScore && it.role != ZoneRole.NEUTRAL }
            .take(MAX_WATCHES)
            .map { zone ->
                val overlaps = low[n - 1] <= zone.high && high[n - 1] >= zone.low
                val dist = abs(lastPrice - zone.center) / lastAtr
                val phase = when {
                    overlaps -> NumerologyPhase.INTERACTION
                    dist <= 1.0 -> NumerologyPhase.WATCHING
                    else -> NumerologyPhase.PROJECTED
                }
                val session = sessions[zone.id]
                val left = if (session != null && session.touches > 0) {
                    (cfg.zoneExpiryBars - (n - 1 - session.lastTouchedBar)).coerceAtLeast(1)
                } else cfg.zoneExpiryBars
                ZoneWatch(
                    zoneId = zone.id,
                    role = zone.role,
                    phase = phase,
                    low = zone.low,
                    high = zone.high,
                    center = zone.center,
                    score = zone.score,
                    engines = zone.engines,
                    confirmAbove = if (zone.role == ZoneRole.SUPPORT) zone.high else null,
                    confirmBelow = if (zone.role == ZoneRole.RESISTANCE) zone.low else null,
                    candlesLeft = left,
                )
            }
        val cycleWindows = cycleWindows(outCtx, n - 1)
        val freshArchive = DeepNumerologyArchive(signals, forecasts)
        val merged = NumerologyArchive.merge(previous, freshArchive)
        val gates = NumerologyStats.gates(merged.signals, cfg)
        val contributions = NumerologyEngine.entries.map { engine ->
            val readiness = when {
                engine.isResearch -> if (cfg.researchEnabled) EngineReadiness.EXPERIMENTAL else EngineReadiness.DISABLED
                engine !in enabled -> EngineReadiness.DISABLED
                gates[engine]?.validated == true -> EngineReadiness.VALIDATED
                else -> EngineReadiness.EXPERIMENTAL
            }
            val proj = lastProjections.filter { it.engine == engine }
            EngineContribution(
                engine = engine,
                readiness = readiness,
                projectionCount = proj.size,
                nearestDistanceAtr = proj.minOfOrNull { abs(it.price - lastPrice) / lastAtr },
                inZones = lastZones.count { engine in it.engines },
                note = contextNote(engine, outCtx) ?: gates[engine]?.reason ?: researchNote(engine, cfg, research),
            )
        }
        val ablation = lastZones.firstOrNull()?.let { NumerologyValidation.ablation(it) }.orEmpty()
        val validatedAtLast = signals.any { it.confirmationTimeMs == lastBarCloseMs && it.validatedAtCreation }
        val bestGate = gates.values.maxByOrNull { it.resolved }
        val noSignalReason = when {
            validatedAtLast -> ""
            lastZones.none { it.score >= cfg.minResonanceScore && it.role != ZoneRole.NEUTRAL } ->
                "No qualifying resonance zone at the last closed bar."
            else -> "No validated signal now: ${bestGate?.reason ?: "evidence insufficient"}. " +
                "Confirmed research signals stay visible with their results."
        }
        return base.copy(
            barsAnalysed = n,
            fromTimeMs = time[0],
            toTimeMs = lastBarCloseMs,
            dataGaps = gaps,
            context = outCtx,
            zones = lastZones,
            signals = merged.signals,
            forecasts = merged.forecasts,
            cycleWindows = cycleWindows,
            watches = watches,
            contributions = contributions,
            ablation = ablation,
            research = research,
            noSignalReason = noSignalReason,
            governor = governor.stats(),
        )
    }

    private fun signalIdFor(symbol: String, timeframeLabel: String, confirmationTimeMs: Long, direction: SignalDirection): String =
        "s|$symbol|$timeframeLabel|$confirmationTimeMs|${direction.name}"

    // ---- Causal state helpers ----

    private fun isPivotLow(low: DoubleArray, p: Int, lookback: Int): Boolean {
        val v = low[p]
        for (k in 1..lookback) {
            if (low[p - k] <= v) return false
            if (p + k < low.size && low[p + k] < v) return false
        }
        return true
    }

    private fun isPivotHigh(high: DoubleArray, p: Int, lookback: Int): Boolean {
        val v = high[p]
        for (k in 1..lookback) {
            if (high[p - k] >= v) return false
            if (p + k < high.size && high[p + k] > v) return false
        }
        return true
    }

    private fun marketContext(
        t: Int,
        high: DoubleArray,
        low: DoubleArray,
        close: DoubleArray,
        time: LongArray,
        atr: Double,
        ema20: DoubleArray,
        ema50: DoubleArray,
        atrMean100: DoubleArray,
        priorHigh20: DoubleArray,
        priorLow20: DoubleArray,
        priorHigh20Before: DoubleArray,
        priorLow20Before: DoubleArray,
    ): MarketContext {
        val hour = floor((time[t] % 86_400_000L) / 3_600_000.0).toInt().coerceIn(0, 23)
        return MarketContext(
            trend = MarketContextEngine.trend(ema20[t], ema50[t], ema20[(t - 5).coerceAtLeast(0)], atr),
            volatility = MarketContextEngine.volatility(atr, atrMean100[t]),
            structure = MarketContextEngine.structure(close[t], priorHigh20[t], priorLow20[t], priorHigh20Before[t], priorLow20Before[t]),
            liquiditySweep = MarketContextEngine.sweep(high[t], low[t], close[t], priorHigh20[t], priorLow20[t]),
            session = MarketContextEngine.session(hour),
            htfAligned = null,
            atrToPrice = if (close[t] > 0.0) atr / close[t] else 0.0,
        )
    }

    internal fun resolveSignal(
        s: NumerologySignal,
        barTimestamp: Long,
        barCloseMs: Long,
        hi: Double,
        lo: Double,
        openPrice: Double,
        closePrice: Double,
    ): NumerologySignal {
        if (!s.isOpen || s.barOpenTimeMs >= barTimestamp) return s
        val sign = s.direction.sign
        val risk = s.risk
        if (!risk.isFinite() || risk <= 0.0) {
            return s.copy(outcome = SignalOutcome.VOID, phase = NumerologyPhase.RESOLVED, resolvedAtMs = barCloseMs, rGross = 0.0, rNet = 0.0)
        }
        val costR = s.costPerUnit / risk
        fun closeAt(price: Double, outcome: SignalOutcome): NumerologySignal {
            val rGross = sign * (price - s.entry) / risk
            return s.copy(
                outcome = outcome,
                phase = NumerologyPhase.RESOLVED,
                resolvedAtMs = barCloseMs,
                exitPrice = price,
                rGross = rGross,
                rNet = rGross - costR,
            )
        }
        // Conservative same-bar rule: the stop is checked before the target.
        val hitStop = sign * ((if (sign > 0) lo else hi) - s.stop) <= 0.0
        if (hitStop) {
            val gapped = sign * (openPrice - s.stop) < 0.0
            return closeAt(if (gapped) openPrice else s.stop, SignalOutcome.LOSS)
        }
        val hitTarget = sign * ((if (sign > 0) hi else lo) - s.target) >= 0.0
        if (hitTarget) return closeAt(s.target, SignalOutcome.WIN)
        if (barCloseMs >= s.expiryTimeMs) {
            val rNet = sign * (closePrice - s.entry) / risk - costR
            val outcome = when {
                rNet > 1e-12 -> SignalOutcome.EXPIRED_PROFIT
                rNet < -1e-12 -> SignalOutcome.EXPIRED_LOSS
                else -> SignalOutcome.EXPIRED_FLAT
            }
            return closeAt(closePrice, outcome)
        }
        return s
    }

    private fun resolveForecast(f: NumerologyForecast, barIndex: Int, closeTimeMs: Long, hi: Double, lo: Double, close: Double): NumerologyForecast {
        if (f.resolved || barIndex <= f.barIndex) return f
        val touched = hi >= f.intervalLow && lo <= f.intervalHigh
        return when {
            touched -> f.copy(
                resolved = true,
                interacted = true,
                interactionTimeMs = closeTimeMs,
                reactionDirection = if (close >= f.zoneCenter) SignalDirection.BUY else SignalDirection.SELL,
                resolutionNote = "interacted",
            )
            closeTimeMs >= f.latestInteractionMs -> f.copy(resolved = true, interacted = false, resolutionNote = "expired without interaction")
            else -> f
        }
    }

    // ---- Probabilities from resolved records only ----

    private class Probabilities(
        val interaction: Double?,
        val up: Double?,
        val down: Double?,
        val resolvedForecasts: Int,
        private val continuationByDirection: Map<SignalDirection, Double?>,
        private val closedSignalsByDirection: Map<SignalDirection, Int>,
    ) {
        fun continuation(dir: SignalDirection): Double? = continuationByDirection[dir]

        /**
         * The sample that supports the displayed probability. It is the number
         * of resolved forecasts for interaction/up/down, and the number of
         * closed signals for the direction for continuation. Never a sum of
         * overlapping sets.
         */
        fun sample(): Int {
            val cont = closedSignalsByDirection.values.maxOrNull() ?: 0
            return max(resolvedForecasts, cont)
        }
    }

    private fun probabilities(forecasts: List<NumerologyForecast>, signals: List<NumerologySignal>): Probabilities {
        val resolved = forecasts.filter { it.resolved && it.interacted != null }
        val n = resolved.size
        val interaction = if (n >= MIN_CALIBRATION_SAMPLE) resolved.count { it.interacted == true }.toDouble() / n else null
        val reacted = resolved.filter { it.interacted == true && it.reactionDirection != null }
        val up = if (reacted.size >= MIN_CALIBRATION_SAMPLE) reacted.count { it.reactionDirection == SignalDirection.BUY }.toDouble() / reacted.size else null
        val closed = signals.filter { it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
        val cont = SignalDirection.entries.associateWith { dir ->
            val rows = closed.filter { it.direction == dir }
            if (rows.size >= MIN_CALIBRATION_SAMPLE) rows.count { (it.rNet ?: it.rGross ?: 0.0) > 0.0 }.toDouble() / rows.size else null
        }
        val counts = SignalDirection.entries.associateWith { dir -> closed.count { it.direction == dir } }
        return Probabilities(interaction, up, if (up != null) 1.0 - up else null, n, cont, counts)
    }

    // ---- Level projections from enabled engines ----

    private fun buildProjections(
        anchors: List<Anchor>,
        t: Int,
        price: Double,
        atr: Double,
        tick: Double,
        cfg: DeepNumerologySettings,
        enabled: Set<NumerologyEngine>,
    ): List<NumerologyProjection> {
        if (anchors.isEmpty() || atr <= 0.0 || tick <= 0.0) return emptyList()
        val out = ArrayList<NumerologyProjection>()
        // Long key (tick bucket << 6 | engine ordinal) avoids a String allocation per projection.
        val seen = HashSet<Long>()
        fun add(raw: Double?, engine: NumerologyEngine, anchorTimeMs: Long, label: String) {
            if (raw == null || !raw.isFinite() || raw <= 0.0) return
            val p = roundToTick(raw, tick)
            if (!p.isFinite() || p <= 0.0) return
            val key = (Math.round(p / tick) shl 6) or engine.ordinal.toLong()
            if (!seen.add(key)) return
            if (out.size < MAX_PROJECTIONS) out += NumerologyProjection(p, engine, anchorTimeMs, label, p > price)
        }

        val latestLow = anchors.lastOrNull { it.kind == PivotKind.LOW }
        val latestHigh = anchors.lastOrNull { it.kind == PivotKind.HIGH }
        val swingValid = latestLow != null && latestHigh != null && latestHigh.price > latestLow.price && latestHigh.bar != latestLow.bar
        val swingLow = latestLow?.price ?: 0.0
        val swingHigh = latestHigh?.price ?: 0.0
        val swingDuration = if (swingValid) abs(latestHigh!!.bar - latestLow!!.bar) else 0
        val swingTime = max(latestLow?.timeMs ?: 0L, latestHigh?.timeMs ?: 0L)
        val swingRange = (swingHigh - swingLow).takeIf { swingValid && it > 0.0 } ?: atr
        val unit = atr * 0.25

        // Fibonacci projections of the latest confirmed swing leg.
        if (NumerologyEngine.FIBONACCI in enabled && swingValid) {
            for (r in FIB_RETRACE) add(Sequences.retracement(swingLow, swingHigh, r), NumerologyEngine.FIBONACCI, swingTime, "Fib ${r}")
            for (r in FIB_EXTEND) {
                add(Sequences.extension(swingLow, swingHigh, r), NumerologyEngine.FIBONACCI, swingTime, "Fib ↑$r")
                add(Sequences.extension(swingHigh, swingLow, r), NumerologyEngine.FIBONACCI, swingTime, "Fib ↓$r")
            }
        }

        for (a in anchors) {
            val up = a.kind == PivotKind.LOW
            val sign = if (up) 1.0 else -1.0
            if (NumerologyEngine.GANN_SQUARE_OF_NINE in enabled) {
                for (angle in GannSquareOfNine.angles) {
                    add(GannSquareOfNine.project(a.price, angle, up), NumerologyEngine.GANN_SQUARE_OF_NINE, a.timeMs, "G9 ${angleLabel(angle)}°")
                }
            }
            if (NumerologyEngine.GANN_SQUARE_OF_144 in enabled) {
                for (cells in G144_CELLS) {
                    add(GannSquareOf144.projectCells(a.price, cells.toDouble(), up), NumerologyEngine.GANN_SQUARE_OF_144, a.timeMs, "G144 ${cells}c")
                }
            }
            if (NumerologyEngine.HEXAGONAL in enabled) {
                HexagonalGeometry.numberLevels(a.price, unit, 4, up).forEachIndexed { i, p -> add(p, NumerologyEngine.HEXAGONAL, a.timeMs, "Hex H${i + 1}") }
                for (angle in doubleArrayOf(60.0, 120.0)) {
                    add(GannSquareOfNine.project(a.price, angle, up), NumerologyEngine.HEXAGONAL, a.timeMs, "Hex ${angleLabel(angle)}°")
                }
            }
            if (NumerologyEngine.LUCAS in enabled) {
                val levels = Sequences.priceLevels(a.price, unit, LUCAS_VALUES, up)
                levels.forEachIndexed { i, p -> add(p, NumerologyEngine.LUCAS, a.timeMs, "Lucas ${LUCAS_VALUES[i]}") }
            }
            if (NumerologyEngine.DIGITAL_ROOT in enabled) {
                val baseIndex = DigitalRoot.tickIndex(a.price, tick) ?: 0L
                val step = if (up) 1L else -1L
                var k = baseIndex
                var found = 0
                var scanned = 0
                while (found < 4 && scanned < 400) {
                    k += step
                    scanned++
                    if (k <= 0L) break
                    // Digital root in {3, 6, 9} is exactly a positive multiple of 3.
                    if (k % 3L != 0L) continue
                    val dr = DigitalRoot.of(k)
                    if (dr == 3 || dr == 6 || dr == 9) {
                        add(k * tick, NumerologyEngine.DIGITAL_ROOT, a.timeMs, "DR $dr")
                        found++
                    }
                }
            }
            if (NumerologyEngine.MODULAR in enabled) {
                ModularArithmetic.levels(a.price, tick, 144, 2, up).forEach { add(it, NumerologyEngine.MODULAR, a.timeMs, "Mod 144") }
            }
            if (NumerologyEngine.THREE_SIX_NINE in enabled) {
                ThreeSixNine.priceLevels(a.price, tick, setOf(9), 3, up).forEach { add(it, NumerologyEngine.THREE_SIX_NINE, a.timeMs, "369 ×9") }
            }
            if (NumerologyEngine.PRIMES in enabled) {
                Primes.priceLevels(a.price, atr * 0.125, 4, up).forEach { add(it, NumerologyEngine.PRIMES, a.timeMs, "Prime") }
            }
            if (NumerologyEngine.GOLDEN_RATIO in enabled) {
                val kMin = if (up) 1 else -3
                val kMax = if (up) 3 else -1
                for (k in kMin..kMax) add(a.price * GoldenRatio.power(k), NumerologyEngine.GOLDEN_RATIO, a.timeMs, "φ^$k")
            }
            if (NumerologyEngine.DEEP_GEOMETRY in enabled) {
                val spiralRatios = DeepGeometry.spiralLevels(1.0, turns = 1.0, stepsPerTurn = 4)
                for (i in 1 until spiralRatios.size) {
                    val level = if (up) a.price * spiralRatios[i] else a.price / spiralRatios[i]
                    add(level, NumerologyEngine.DEEP_GEOMETRY, a.timeMs, "Spiral φ^$i")
                }
                Sequences.priceLevels(a.price, unit, Sequences.polygonal(3, 4), up)
                    .forEachIndexed { i, p -> add(p, NumerologyEngine.DEEP_GEOMETRY, a.timeMs, "Tri ${i + 1}") }
                Sequences.priceLevels(a.price, unit, Sequences.polygonal(5, 4), up)
                    .forEachIndexed { i, p -> add(p, NumerologyEngine.DEEP_GEOMETRY, a.timeMs, "Pent ${i + 1}") }
            }
            if (NumerologyEngine.PRICE_TIME_SQUARING in enabled && swingValid && swingDuration > 0) {
                PriceTimeSquaring.diagonalPrice(a.price, swingRange, a.bar, swingDuration, t, up)
                    ?.let { add(it, NumerologyEngine.PRICE_TIME_SQUARING, a.timeMs, "PTS diag") }
                add(a.price + sign * swingRange, NumerologyEngine.PRICE_TIME_SQUARING, a.timeMs, "PTS 1×")
            }
            if (NumerologyEngine.NUMERICAL_SYMMETRY in enabled) {
                if (swingValid) {
                    val axis = (swingLow + swingHigh) / 2.0
                    add(NumericalSymmetry.reflect(axis, a.price), NumerologyEngine.NUMERICAL_SYMMETRY, a.timeMs, "Sym refl")
                }
                val idx = anchors.indexOf(a)
                if (idx > 0) {
                    val prev = anchors[idx - 1]
                    val leg = abs(a.price - prev.price)
                    add(NumericalSymmetry.repeatDistance(a.price, leg, up), NumerologyEngine.NUMERICAL_SYMMETRY, a.timeMs, "Sym leg")
                }
            }
        }
        return out
    }

    private fun angleLabel(angle: Double): String =
        if (angle == Math.rint(angle)) angle.toInt().toString() else angle.toString()

    /**
     * Adaptive clustering. The tolerance is ATR-normalised, never smaller than
     * two ticks, and projections join a cluster while the whole cluster stays
     * within twice the tolerance. A cluster needs [MIN_ENGINES_PER_ZONE] engines
     * and [DeepNumerologySettings.minFamiliesPerZone] independent families.
     */
    private fun clusterCandidates(
        projections: List<NumerologyProjection>,
        t: Int,
        price: Double,
        atr: Double,
        tick: Double,
        ctx: CycleContext,
        cfg: DeepNumerologySettings,
        counters: ValidationCounters,
    ): List<ZoneCandidate> {
        if (projections.size < MIN_ENGINES_PER_ZONE || atr <= 0.0 || tick <= 0.0) return emptyList()
        val tol = max(cfg.zoneToleranceAtr * atr, tick * 2.0)
        if (!tol.isFinite() || tol <= 0.0) return emptyList()
        val sorted = projections.sortedBy { it.price }
        val clusters = ArrayList<MutableList<NumerologyProjection>>()
        for (p in sorted) {
            val last = clusters.lastOrNull()
            if (last != null && p.price - last.first().price <= 2.0 * tol) last += p else clusters += mutableListOf(p)
        }
        val phase = ResonanceScoring.phaseAlignment(ctx.phaseAligned, ctx.cycleLocking, ctx.scaleLocking)
        val out = ArrayList<ZoneCandidate>()
        for (cluster in clusters) {
            val engines = cluster.map { it.engine }.toSet()
            if (engines.size < MIN_ENGINES_PER_ZONE) continue
            val families = independentFamilies(engines)
            if (families < cfg.minFamiliesPerZone) continue
            val minP = cluster.first().price
            val maxP = cluster.last().price
            val center = (minP + maxP) / 2.0
            val halfSpread = (maxP - minP) / 2.0
            val role = when {
                center < price - tol * 0.25 -> ZoneRole.SUPPORT
                center > price + tol * 0.25 -> ZoneRole.RESISTANCE
                else -> ZoneRole.NEUTRAL
            }
            val convergence = ResonanceScoring.convergenceFamilies(families)
            val reliability = engines.map { counters.reliability(it) }.average().coerceIn(0.0, 1.0)
            val stability = ResonanceScoring.clusterStability(halfSpread / atr, cfg.zoneToleranceAtr)
            val score = ResonanceScoring.score(convergence, reliability, phase, stability)
            val half = max(tol, halfSpread)
            val low = center - half
            val high = center + half
            if (low <= 0.0 || high <= low) continue
            out += ZoneCandidate(
                center = center,
                halfSpread = halfSpread,
                low = low,
                high = high,
                role = role,
                engines = engines,
                families = families,
                projections = cluster,
                convergence = convergence,
                reliability = reliability,
                phaseAlignment = phase,
                stability = stability,
                score = score,
            )
        }
        return out.sortedByDescending { it.score }.take(MAX_ZONES)
    }

    /** Matches clusters to persistent sessions or opens a new one with a deterministic id. */
    private fun matchSessions(
        candidates: List<ZoneCandidate>,
        sessions: LinkedHashMap<String, ZoneSession>,
        t: Int,
        firstSeenTimeMs: Long,
        atr: Double,
        tick: Double,
        cfg: DeepNumerologySettings,
        scope: String,
    ) {
        val tol = max(cfg.zoneToleranceAtr * atr, tick * 2.0)
        val matched = HashSet<String>()
        for (c in candidates) {
            val match = sessions.values
                .filter { !it.terminal && it.id !in matched && it.role == c.role && abs(c.center - it.center) <= max(tol, it.halfWidth + 2.0 * tick) }
                .minByOrNull { abs(c.center - it.center) }
            val session = if (match != null) {
                matched += match.id
                match
            } else {
                var id = "z" + DeepNumerologySettings.fnvHex("$scope|${c.role.name}|$t|${Math.round(c.center / (2.0 * tol))}")
                var k = 1
                while (sessions.containsKey(id)) {
                    id = "z" + DeepNumerologySettings.fnvHex("$scope|${c.role.name}|$t|${Math.round(c.center / (2.0 * tol))}|$k")
                    k++
                }
                ZoneSession(id, c.role, c.center, max(tol, c.halfSpread), t, firstSeenTimeMs).also { sessions[id] = it }
            }
            val newHalf = max(session.halfWidth, max(tol, c.halfSpread))
            session.halfWidth = newHalf
            session.low = session.center - newHalf
            session.high = session.center + newHalf
            session.lastSeenBar = t
            session.lastEngines = c.engines
            session.lastProjections = c.projections
            session.lastFamilies = c.families
            session.lastConvergence = c.convergence
            session.lastReliability = c.reliability
            session.lastPhaseAlignment = c.phaseAlignment
            session.lastStability = c.stability
            session.lastScore = c.score
        }
    }

    // ---- Cycle context ----

    internal fun computeContext(logClose: DoubleArray, close: DoubleArray, atr: DoubleArray, t: Int): CycleContext =
        computeContextInternal(logClose, close, atr, t, null).first

    private fun computeContextInternal(
        logClose: DoubleArray,
        close: DoubleArray,
        atr: DoubleArray,
        t: Int,
        cachedFractal: FractalMath.Result?,
    ): Pair<CycleContext, FractalMath.Result?> {
        val from = max(0, t - 511)
        val len = t - from + 1
        if (len < 64) return CycleContext(atr = atr.getOrElse(t) { 0.0 }) to cachedFractal
        val logs = DoubleArray(len) { logClose[from + it] }
        val rets = DoubleArray(len - 1) { i ->
            val a = close[from + i]
            val b = close[from + i + 1]
            if (a > 0.0) b / a - 1.0 else 0.0
        }
        val harmonic = HarmonicResonance.analyse(logs)
        val spectrum = FourierEngine.spectrum(logs)
        val wavelet = WaveletEngine.analyse(rets, 4)
        val fractal = if (len >= 64) cachedFractal ?: FractalMath.analyse(logs, rets) else FractalMath.Result(null, null, null, null, 0.0)
        val period = harmonic?.fundamentalPeriodBars ?: spectrum?.dominantPeriodBars
        val phase = PhaseSync.analyse(logs, period)
        return CycleContext(
            harmonicPeriodBars = harmonic?.fundamentalPeriodBars,
            harmonicCoherence = harmonic?.coherence ?: 0.0,
            harmonicStability = harmonic?.stability ?: 0.0,
            fundamentalPhaseRad = harmonic?.phaseRad,
            spectralEntropy = spectrum?.spectralEntropy,
            dominantFourierPeriod = spectrum?.dominantPeriodBars,
            fourierPeaks = spectrum?.peaks.orEmpty(),
            waveletCrossScale = wavelet?.crossScaleResonance ?: 0.0,
            waveletTransient = wavelet?.transient ?: false,
            waveletDetailZ = wavelet?.levels?.map { it.latestEnergyZ }.orEmpty(),
            hurst = fractal.varianceHurst?.hurst,
            hurstCiLow = fractal.varianceHurst?.ciLow,
            hurstCiHigh = fractal.varianceHurst?.ciHigh,
            rsHurst = fractal.rsHurst?.hurst,
            fractalDimension = fractal.fractalDimension,
            multifractalWidth = fractal.multifractalWidth,
            recurrenceRate = fractal.recurrenceRate,
            phaseAligned = phase.aligned,
            cycleLocking = phase.cycleLocking,
            scaleLocking = phase.scaleLocking,
            pricePhaseRad = phase.pricePhaseRad,
            cyclePhaseRad = phase.cyclePhaseRad,
            atr = atr.getOrElse(t) { 0.0 },
        ) to fractal
    }

    private fun cycleWindows(ctx: CycleContext, lastBar: Int): List<CycleWindow> {
        val out = ArrayList<CycleWindow>()
        val period = ctx.harmonicPeriodBars
        if (period != null && period >= 3.0) {
            val center = lastBar + period / 2.0
            out += CycleWindow(
                NumerologyEngine.HARMONIC,
                floor(center - period / 4.0).toInt().coerceAtLeast(lastBar + 1),
                ceil(center + period / 4.0).toInt(),
                "Harmonic turn",
            )
        }
        val fp = ctx.dominantFourierPeriod
        if (fp != null && fp >= 3.0 && (period == null || abs(fp - period) > 0.5)) {
            val center = lastBar + fp / 2.0
            out += CycleWindow(
                NumerologyEngine.FOURIER,
                floor(center - fp / 4.0).toInt().coerceAtLeast(lastBar + 1),
                ceil(center + fp / 4.0).toInt(),
                "Fourier turn",
            )
        }
        if (ctx.phaseAligned && period != null && period >= 3.0) {
            val center = lastBar + period / 2.0
            out += CycleWindow(
                NumerologyEngine.PHASE_SYNC,
                floor(center - 1.0).toInt().coerceAtLeast(lastBar + 1),
                ceil(center + 1.0).toInt(),
                "Phase-locked turn",
            )
        }
        if (ctx.waveletTransient) {
            out += CycleWindow(NumerologyEngine.WAVELET, lastBar + 1, lastBar + 3, "Wavelet transient follow-through")
        }
        return out.sortedBy { it.earliestBar }
    }

    private fun contextNote(engine: NumerologyEngine, ctx: CycleContext): String? = when (engine) {
        NumerologyEngine.HARMONIC -> ctx.harmonicPeriodBars?.let {
            "period ${"%.1f".format(it)} bars, coherence ${"%.2f".format(ctx.harmonicCoherence)}, stability ${"%.2f".format(ctx.harmonicStability)}"
        }
        NumerologyEngine.FOURIER -> ctx.dominantFourierPeriod?.let {
            "dominant ${"%.1f".format(it)} bars, entropy ${"%.2f".format(ctx.spectralEntropy ?: 0.0)}"
        }
        NumerologyEngine.WAVELET -> "cross-scale ${"%.2f".format(ctx.waveletCrossScale)}" + if (ctx.waveletTransient) ", transient" else ""
        NumerologyEngine.FRACTAL -> ctx.hurst?.let { h ->
            val lo = ctx.hurstCiLow ?: h
            val hi = ctx.hurstCiHigh ?: h
            "H ${"%.2f".format(h)} [${"%.2f".format(lo)}–${"%.2f".format(hi)}], D ${"%.2f".format(ctx.fractalDimension ?: 0.0)}"
        }
        NumerologyEngine.PHASE_SYNC -> "cycle lock ${"%.2f".format(ctx.cycleLocking)}, scale lock ${"%.2f".format(ctx.scaleLocking)}" +
            if (ctx.phaseAligned) ", aligned" else ""
        else -> null
    }

    private fun researchNote(engine: NumerologyEngine, cfg: DeepNumerologySettings, research: ResearchReport?): String = when {
        !engine.isResearch -> ""
        !cfg.researchEnabled -> "Research off"
        research == null -> "Research idle"
        engine == NumerologyEngine.SYMBOLIC_REGRESSION -> research.note
        else -> "${research.evaluations} evaluations, stopped by ${research.stoppedBy}, champion ${if (research.promoted) "promoted" else "not promoted"}"
    }

    /** Automatic tick grid when the instrument tick size is unknown. */
    fun autoTick(atr: Double, price: Double): Double = when {
        atr.isFinite() && atr > 0.0 && price.isFinite() && price > 0.0 -> max(atr / 144.0, price * 1e-7)
        price.isFinite() && price > 0.0 -> price * 1e-5
        else -> 0.0
    }
}
