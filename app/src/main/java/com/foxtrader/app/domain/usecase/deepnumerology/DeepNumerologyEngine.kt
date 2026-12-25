package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import kotlin.math.abs
import kotlin.math.ceil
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
 * forecasts; the original forecast is preserved.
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
        val forecasts = forecastIds.mapNotNull { id ->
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
        return DeepNumerologyArchive(signals, forecasts)
    }
}

/**
 * Deep Numerology: a standalone, causal, non-repainting numerical study.
 *
 * For every closed bar t the engine may use only bars 0..t:
 * - swing anchors become usable only on the bar that confirms them (lookback bars later);
 * - cycle context uses trailing windows ending at t;
 * - zones are clustered from the projections of enabled engines;
 * - a signal is confirmed at the close of bar t when price trades into a
 *   qualifying zone and closes back on the origin side;
 * - outcome resolution reads bars after t and never alters a confirmed signal.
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
    private val FIB_RETRACE = doubleArrayOf(0.236, 0.382, 0.5, 0.618, 0.786)
    private val FIB_EXTEND = doubleArrayOf(1.272, 1.618, 2.0, 2.618)
    // 36, 72 and 144 cells are the same angles as Square-of-Nine 90, 180 and 360 degrees,
    // so they are excluded here to keep the two engines independent in convergence scoring.
    private val G144_CELLS = longArrayOf(12, 24, 48, 96, 120)
    private val LUCAS_VALUES = longArrayOf(4, 7, 11, 18, 29, 47)

    private enum class PivotKind { LOW, HIGH }

    private data class Anchor(val bar: Int, val timeMs: Long, val price: Double, val kind: PivotKind)

    private class ZoneSession(val zoneId: String, val firstBar: Int, var lastSeenBar: Int = firstBar, var forecastId: String? = null)

    private class ValidationCounters {
        private val n = NumerologyEngine.entries.size
        private val wins = IntArray(n)
        private val losses = IntArray(n)
        private val closed = IntArray(n)
        private val netSum = DoubleArray(n)
        private val grossProfit = DoubleArray(n)
        private val grossLoss = DoubleArray(n)

        fun record(s: NumerologySignal) {
            if (s.outcome == SignalOutcome.UNRESOLVED || s.outcome == SignalOutcome.VOID) return
            val r = s.rNet ?: s.rGross ?: 0.0
            for (e in s.engines) {
                val i = e.ordinal
                closed[i]++
                netSum[i] += r
                if (r > 0.0) grossProfit[i] += r else if (r < 0.0) grossLoss[i] -= r
                if (s.outcome == SignalOutcome.WIN) wins[i]++
                if (s.outcome == SignalOutcome.LOSS) losses[i]++
            }
        }

        fun reliability(e: NumerologyEngine): Double =
            ResonanceScoring.reliability(wins[e.ordinal], wins[e.ordinal] + losses[e.ordinal])

        fun gate(e: NumerologyEngine, cfg: DeepNumerologySettings): EvidenceGate {
            val i = e.ordinal
            val binary = wins[i] + losses[i]
            val w = NumerologyStats.wilson(wins[i], binary)
            val meanNet = if (closed[i] > 0) netSum[i] / closed[i] else null
            val pf = if (grossLoss[i] > 0.0) grossProfit[i] / grossLoss[i] else null
            val enabled = e in cfg.enabledEngines
            val enough = closed[i] >= cfg.minSamplesForValidation && binary >= cfg.minSamplesForValidation
            val validated = enabled && enough && w != null && w.first >= cfg.minWinRateLowerBound &&
                meanNet != null && meanNet >= cfg.minExpectancyR
            val reason = when {
                !enabled -> "Disabled in settings"
                closed[i] == 0 -> "Experimental: no resolved record yet (needs ${cfg.minSamplesForValidation})"
                !enough -> "Experimental: ${closed[i]} resolved, needs ${cfg.minSamplesForValidation}"
                w == null || w.first < cfg.minWinRateLowerBound ->
                    "Experimental: win-rate lower bound ${"%.0f".format((w?.first ?: 0.0) * 100)}% below ${"%.0f".format(cfg.minWinRateLowerBound * 100)}%"
                meanNet == null || meanNet < cfg.minExpectancyR -> "Experimental: net expectancy below threshold"
                else -> "Validated on ${closed[i]} resolved records"
            }
            return EvidenceGate(
                engine = e,
                resolved = closed[i],
                wins = wins[i],
                losses = losses[i],
                winRate = if (binary > 0) wins[i].toDouble() / binary else null,
                wilsonLow = w?.first,
                wilsonHigh = w?.second,
                expectancyR = meanNet,
                profitFactor = pf,
                requiredSamples = cfg.minSamplesForValidation,
                validated = validated,
                reason = reason,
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
        var gaps = 0
        for (i in 0 until n) {
            val prevClose = if (i == 0) open[0] else close[i - 1]
            val tr = max(high[i], prevClose) - min(low[i], prevClose)
            atr[i] = if (i == 0) tr else atr[i - 1] + (tr - atr[i - 1]) / ATR_PERIOD
            if (i > 0) {
                val dt = time[i] - time[i - 1]
                if (dt > barMs + barMs / 2) gaps++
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
        val lastSignalBarByZone = HashMap<String, Int>()
        val zoneFirstSeen = HashMap<String, Int>()
        val sessions = HashMap<String, ZoneSession>()

        var ctx = CycleContext()
        var ctxBar = -1_000_000
        var lastZones: List<ResonanceZone> = emptyList()
        var lastProjections: List<NumerologyProjection> = emptyList()

        for (t in 0 until n) {
            // 1. A swing pivot at p becomes known only on bar p + lookback.
            if (t >= 2 * lookback) {
                val p = t - lookback
                if (isPivotLow(low, p, lookback)) anchors += Anchor(p, time[p], low[p], PivotKind.LOW)
                if (isPivotHigh(high, p, lookback)) anchors += Anchor(p, time[p], high[p], PivotKind.HIGH)
                while (anchors.size > cfg.maxAnchors) anchors.removeAt(0)
            }

            // 2. Causal cycle context, refreshed on a fixed stride that depends only on t.
            // The condition must not know where the data ends, or a prefix of the series
            // would rebuild zones on its last bar and could confirm a different signal.
            if (t >= 63 && t - ctxBar >= cfg.contextStride) {
                ctx = computeContext(logClose, close, atr, t)
                ctxBar = t
            }

            // 3. Zones from anchors that are already confirmed at bar t.
            val price = close[t]
            val barAtr = atr[t]
            if (t >= 1 && barAtr > 0.0 && price > 0.0) {
                val tick = if (cfg.tickSize > 0.0) cfg.tickSize else max(barAtr / 144.0, price * 1e-7)
                lastProjections = buildProjections(anchors, t, price, barAtr, tick, cfg, enabled)
                lastZones = clusterZones(lastProjections, t, price, barAtr, ctx, cfg, counters, zoneFirstSeen, scope)
            } else {
                lastProjections = emptyList()
                lastZones = emptyList()
            }

            // 4. Resolve forecasts and signals that were created on an earlier bar.
            val closeTime = time[t] + barMs
            for (i in forecasts.indices) {
                val f = forecasts[i]
                if (!f.resolved && f.barIndex < t) {
                    forecasts[i] = resolveForecast(f, t, closeTime, high[t], low[t], close[t])
                }
            }
            for (i in signals.indices) {
                val s = signals[i]
                if (s.isOpen && s.barOpenTimeMs < time[t]) {
                    val r = resolveSignal(s, time[t], closeTime, high[t], low[t], open[t], close[t])
                    if (!r.isOpen) {
                        signals[i] = r
                        counters.record(r)
                    }
                }
            }

            // 5. Interactions, confirmations and zone forecasts on bar t.
            val activeIds = lastZones.map { it.id }.toSet()
            sessions.keys.retainAll(activeIds)
            val signaledDirections = HashSet<SignalDirection>()
            for (zone in lastZones) {
                if (zone.score < cfg.minResonanceScore || zone.role == ZoneRole.NEUTRAL || zone.engines.isEmpty()) continue
                val session = sessions.getOrPut(zone.id) { ZoneSession(zone.id, t) }
                session.lastSeenBar = t
                val touched = low[t] <= zone.high && high[t] >= zone.low
                val direction = if (zone.role == ZoneRole.SUPPORT) SignalDirection.BUY else SignalDirection.SELL
                val confirmed = if (direction == SignalDirection.BUY) touched && close[t] > zone.high else touched && close[t] < zone.low
                if (confirmed && direction !in signaledDirections) {
                    val lastBar = lastSignalBarByZone[zone.id]
                    val cooling = lastBar != null && t - lastBar <= cfg.horizonBars
                    val isOpen = signals.any { it.isOpen && it.zoneId == zone.id }
                    if (!cooling && !isOpen) {
                        val buffer = cfg.stopBufferAtr * barAtr
                        val entry = close[t]
                        val stop = if (direction == SignalDirection.BUY) min(zone.low, low[t]) - buffer else max(zone.high, high[t]) + buffer
                        val risk = if (direction == SignalDirection.BUY) entry - stop else stop - entry
                        if (risk > 0.0 && risk.isFinite()) {
                            val target = entry + direction.sign * cfg.targetR * risk
                            val confirmationTimeMs = closeTime
                            val expiry = confirmationTimeMs + horizonMs
                            val validated = zone.engines.all { counters.gate(it, cfg).validated }
                            val phase = if (validated) NumerologyPhase.VALIDATED_SIGNAL else NumerologyPhase.CONFIRMATION
                            val signalId = "s|$symbol|$timeframeLabel|$confirmationTimeMs|${direction.name}"
                            val kind = if (preferLiveKind && confirmationTimeMs >= lastBarCloseMs) RecordKind.LIVE else RecordKind.HISTORICAL_BACKTEST
                            val snap = probabilities(forecasts, signals)
                            val uncertainty = (zone.high - zone.low) / (2.0 * barAtr) + 0.25
                            val forecastId = "fs|$signalId"
                            if (signalId !in signalKeys) {
                                if (forecastId !in forecastKeys) {
                                    forecastKeys += forecastId
                                    forecasts += NumerologyForecast(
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
                                        zoneScore = zone.score,
                                        engines = zone.engines,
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
                                        supportingSample = snap.sample(direction, signals),
                                        formulaVersion = cfg.formulaVersion,
                                        parameterHash = hash,
                                        recordKind = kind,
                                    )
                                }
                                signalKeys += signalId
                                signals += NumerologySignal(
                                    id = signalId,
                                    symbol = symbol,
                                    timeframe = timeframeLabel,
                                    provider = provider,
                                    direction = direction,
                                    zoneId = zone.id,
                                    barOpenTimeMs = time[t],
                                    confirmationTimeMs = confirmationTimeMs,
                                    dataCutoffMs = time[t],
                                    anchorTimeUtcMs = zone.projections.maxOfOrNull { it.anchorTimeUtcMs } ?: 0L,
                                    zoneLow = zone.low,
                                    zoneHigh = zone.high,
                                    zoneCenter = zone.center,
                                    zoneScore = zone.score,
                                    engines = zone.engines,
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
                                    featureSnapshot = mapOf(
                                        "zoneScore" to zone.score,
                                        "convergence" to zone.convergence,
                                        "reliability" to zone.reliability,
                                        "phaseAlignment" to zone.phaseAlignment,
                                        "stability" to zone.stability,
                                        "engines" to zone.engines.size.toDouble(),
                                        "atr" to barAtr,
                                        "riskAtr" to risk / barAtr,
                                        "cycleLocking" to ctx.cycleLocking,
                                        "scaleLocking" to ctx.scaleLocking,
                                        "harmonicPeriod" to (ctx.harmonicPeriodBars ?: 0.0),
                                        "hurst" to (ctx.hurst ?: 0.0),
                                    ),
                                    recordKind = kind,
                                    dataQuality = "gaps=$gaps",
                                    outcome = SignalOutcome.UNRESOLVED,
                                    phase = phase,
                                )
                                signaledDirections += direction
                                lastSignalBarByZone[zone.id] = t
                            }
                        }
                    }
                }
            }
            // Zone forecasts before confirmation: one per zone session, only while price is near.
            for (zone in lastZones) {
                if (zone.score < cfg.minResonanceScore || zone.role == ZoneRole.NEUTRAL) continue
                val session = sessions[zone.id] ?: continue
                if (session.forecastId != null) continue
                if (abs(price - zone.center) > 2.0 * barAtr) continue
                val direction = if (zone.role == ZoneRole.SUPPORT) SignalDirection.BUY else SignalDirection.SELL
                val id = "f|$symbol|$timeframeLabel|${zone.id}|$closeTime"
                if (id in forecastKeys) continue
                val kind = if (preferLiveKind && closeTime >= lastBarCloseMs) RecordKind.LIVE else RecordKind.HISTORICAL_BACKTEST
                val snap = probabilities(forecasts, signals)
                forecastKeys += id
                forecasts += NumerologyForecast(
                    id = id,
                    symbol = symbol,
                    timeframe = timeframeLabel,
                    provider = provider,
                    createdAtMs = closeTime,
                    dataCutoffMs = time[t],
                    barIndex = t,
                    zoneLow = zone.low,
                    zoneHigh = zone.high,
                    zoneCenter = zone.center,
                    zoneScore = zone.score,
                    engines = zone.engines,
                    directionBias = direction,
                    intervalLow = zone.low,
                    intervalHigh = zone.high,
                    earliestInteractionMs = closeTime,
                    latestInteractionMs = closeTime + horizonMs,
                    interactionProbability = snap.interaction,
                    upReactionProbability = snap.up,
                    downReactionProbability = snap.down,
                    continuationProbability = snap.continuation(direction),
                    uncertaintyAtr = (zone.high - zone.low) / (2.0 * barAtr) + 0.25,
                    supportingSample = snap.sample(direction, signals),
                    formulaVersion = cfg.formulaVersion,
                    parameterHash = hash,
                    recordKind = kind,
                )
                session.forecastId = id
            }
        }

        // 6. Live watches, cycle windows, engine contributions and gate status at the newest bar.
        // Reporting uses a fresh context at the newest bar; it does not change any scan decision.
        val outCtx = if (ctxBar == n - 1) ctx else computeContext(logClose, close, atr, n - 1)
        val lastPrice = close[n - 1]
        val lastAtr = atr[n - 1].takeIf { it > 0.0 } ?: 1e-12
        val watches = lastZones
            .filter { it.score >= cfg.minResonanceScore && it.role != ZoneRole.NEUTRAL }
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
                val left = if (session != null) (cfg.horizonBars - (n - 1 - session.firstBar)).coerceAtLeast(1) else cfg.horizonBars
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
        val gates = NumerologyEngine.inferenceEngines.associateWith { counters.gate(it, cfg) }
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
        val freshArchive = DeepNumerologyArchive(signals, forecasts)
        val merged = NumerologyArchive.merge(previous, freshArchive)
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
        )
    }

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
        fun sample(dir: SignalDirection, all: List<NumerologySignal>): Int {
            val closedAll = all.count { it.outcome != SignalOutcome.UNRESOLVED && it.outcome != SignalOutcome.VOID }
            return resolvedForecasts + (closedSignalsByDirection[dir] ?: 0) + closedAll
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
        val seen = HashSet<String>()
        fun add(raw: Double?, engine: NumerologyEngine, anchorTimeMs: Long, label: String) {
            if (raw == null || !raw.isFinite() || raw <= 0.0) return
            val p = roundToTick(raw, tick)
            if (!p.isFinite() || p <= 0.0) return
            val key = "${engine.id}|${Math.round(p / tick)}"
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

    private fun clusterZones(
        projections: List<NumerologyProjection>,
        t: Int,
        price: Double,
        atr: Double,
        ctx: CycleContext,
        cfg: DeepNumerologySettings,
        counters: ValidationCounters,
        firstSeen: MutableMap<String, Int>,
        scope: String,
    ): List<ResonanceZone> {
        if (projections.size < MIN_ENGINES_PER_ZONE || atr <= 0.0) return emptyList()
        val tol = cfg.zoneToleranceAtr * atr
        if (!tol.isFinite() || tol <= 0.0) return emptyList()
        val sorted = projections.sortedBy { it.price }
        val clusters = ArrayList<MutableList<NumerologyProjection>>()
        for (p in sorted) {
            val last = clusters.lastOrNull()
            if (last != null && p.price - last.first().price <= 2.0 * tol) last += p else clusters += mutableListOf(p)
        }
        val phase = ResonanceScoring.phaseAlignment(ctx.phaseAligned, ctx.cycleLocking, ctx.scaleLocking)
        val out = ArrayList<ResonanceZone>()
        for (cluster in clusters) {
            val engines = cluster.map { it.engine }.toSet()
            if (engines.size < MIN_ENGINES_PER_ZONE) continue
            val minP = cluster.first().price
            val maxP = cluster.last().price
            val center = (minP + maxP) / 2.0
            val halfSpread = (maxP - minP) / 2.0
            val role = when {
                center < price - tol * 0.25 -> ZoneRole.SUPPORT
                center > price + tol * 0.25 -> ZoneRole.RESISTANCE
                else -> ZoneRole.NEUTRAL
            }
            val convergence = ResonanceScoring.convergence(engines.size)
            val reliability = engines.map { counters.reliability(it) }.average().coerceIn(0.0, 1.0)
            val stability = ResonanceScoring.clusterStability(halfSpread / atr, cfg.zoneToleranceAtr)
            val score = ResonanceScoring.score(convergence, reliability, phase, stability)
            val half = max(tol, halfSpread)
            val low = center - half
            val high = center + half
            if (low <= 0.0 || high <= low) continue
            val q = Math.round(center / tol)
            val id = "z" + DeepNumerologySettings.fnvHex("$scope|${role.name}|$q")
            val first = firstSeen.getOrPut(id) { t }
            out += ResonanceZone(
                id = id,
                low = low,
                high = high,
                center = center,
                role = role,
                projections = cluster,
                engines = engines,
                score = score,
                convergence = convergence,
                reliability = reliability,
                phaseAlignment = phase,
                stability = stability,
                firstSeenBar = first,
                active = true,
            )
        }
        return out.sortedByDescending { it.score }.take(MAX_ZONES)
    }

    // ---- Cycle context ----

    internal fun computeContext(logClose: DoubleArray, close: DoubleArray, atr: DoubleArray, t: Int): CycleContext {
        val from = max(0, t - 511)
        val len = t - from + 1
        if (len < 64) return CycleContext(atr = atr.getOrElse(t) { 0.0 })
        val logs = DoubleArray(len) { logClose[from + it] }
        val rets = DoubleArray(len - 1) { i ->
            val a = close[from + i]
            val b = close[from + i + 1]
            if (a > 0.0) b / a - 1.0 else 0.0
        }
        val harmonic = HarmonicResonance.analyse(logs)
        val spectrum = FourierEngine.spectrum(logs)
        val wavelet = WaveletEngine.analyse(rets, 4)
        val fractal = if (len >= 64) FractalMath.analyse(logs, rets) else FractalMath.Result(null, null, null, null, 0.0)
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
        )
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
