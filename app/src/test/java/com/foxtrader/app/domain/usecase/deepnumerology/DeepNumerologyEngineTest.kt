package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DeepNumerologyEngineTest {
    private val barMs = 15 * 60_000L
    private val start = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    /** Oscillating market with wicks, so swing pivots confirm in both directions. */
    private fun candles(count: Int, period: Double = 44.0, amplitude: Double = 5.0, base: Double = 100.0): List<Candle> =
        List(count) { i ->
            val center = base + 0.015 * i + amplitude * sin(2.0 * PI * i / period)
            val open = base + 0.015 * i + amplitude * sin(2.0 * PI * (i - 1) / period)
            val wiggle = 0.35 + 0.1 * sin(i * 1.7)
            Candle(
                timestamp = start + i * barMs,
                open = open,
                high = maxOf(open, center) + wiggle,
                low = minOf(open, center) - wiggle,
                close = center,
                volume = 1000.0 + i,
            )
        }

    private fun settings(
        threshold: Double = 0.0,
        horizon: Int = 12,
        spread: Double = 0.0,
        commission: Double = 0.0,
        enabled: Set<NumerologyEngine> = NumerologyEngine.defaultEnabled,
    ) = DeepNumerologySettings(
        minResonanceScore = threshold,
        horizonBars = horizon,
        targetR = 1.0,
        stopBufferAtr = 0.2,
        zoneToleranceAtr = 0.25,
        swingLookback = 4,
        maxAnchors = 6,
        contextStride = 16,
        spread = spread,
        commission = commission,
        enabledEngines = enabled,
    )

    private fun analyse(candles: List<Candle>, cfg: DeepNumerologySettings = settings(), previous: DeepNumerologyArchive = DeepNumerologyArchive()): DeepNumerologyAnalysis =
        DeepNumerologyEngine.analyse("TEST", "M15", "FIXTURE", candles, barMs, cfg, previous)

    /** Projection fields that must never change after confirmation. */
    private fun NumerologySignal.projectionOnly(): NumerologySignal = copy(
        outcome = SignalOutcome.UNRESOLVED,
        phase = phaseAtCreation,
        resolvedAtMs = null,
        exitPrice = null,
        rGross = null,
        rNet = null,
    )

    // ---- End-to-end causal scan ----

    @Test
    fun scanProducesConfirmedSignalsWithValidBracketsAndUniqueIds() {
        val analysis = analyse(candles(620))
        assertTrue("expected confirmed signals", analysis.signals.size >= 5)
        assertTrue(analysis.barsAnalysed == 620)
        assertEquals(620, analysis.barsAnalysed)
        assertEquals(start + 620 * barMs, analysis.toTimeMs)
        assertEquals(start, analysis.fromTimeMs)
        val ids = analysis.signals.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(analysis.signals.sortedBy { it.confirmationTimeMs }, analysis.signals)
        for (s in analysis.signals) {
            assertTrue(s.engines.size >= 2)
            assertTrue(s.zoneScore >= 0.0 && s.zoneScore <= 100.0)
            assertTrue(s.risk > 0.0 && s.entry.isFinite() && s.stop.isFinite() && s.target.isFinite())
            assertEquals(s.barOpenTimeMs + barMs, s.confirmationTimeMs)
            assertEquals(s.dataCutoffMs, s.barOpenTimeMs)
            assertEquals(s.expiryTimeMs, s.confirmationTimeMs + s.horizonBars * barMs)
            if (s.direction == SignalDirection.BUY) {
                assertTrue(s.stop < s.entry)
                assertTrue(s.target > s.entry)
            } else {
                assertTrue(s.stop > s.entry)
                assertTrue(s.target < s.entry)
            }
            assertEquals(s.formulaVersion, NumerologySpec.FORMULA_VERSION)
            assertTrue(s.parameterHash.isNotBlank())
        }
        // Every signal older than the horizon must have a resolved outcome.
        val cutoff = analysis.toTimeMs - analysis.signals.last().let { (it.horizonBars + 1) * barMs }
        val old = analysis.signals.filter { it.confirmationTimeMs <= cutoff }
        assertTrue(old.isNotEmpty())
        assertTrue(old.all { !it.isOpen })
    }

    @Test
    fun confirmedSignalsAndOutcomesFollowClosedBarTimestamps() {
        val analysis = analyse(candles(620), settings(spread = 0.02, commission = 0.01))
        for (s in analysis.signals.filter { !it.isOpen }) {
            assertNotNull(s.resolvedAtMs)
            assertTrue(s.resolvedAtMs!! > s.confirmationTimeMs)
            assertTrue(s.resolvedAtMs!! <= s.expiryTimeMs + barMs)
            val exit = s.exitPrice!!
            val expectedGross = s.direction.sign * (exit - s.entry) / s.risk
            assertEquals(expectedGross, s.rGross!!, 1e-9)
            assertEquals(expectedGross - (s.spread + s.commission) / s.risk, s.rNet!!, 1e-9)
            when (s.outcome) {
                SignalOutcome.WIN -> assertEquals(s.target, exit, 1e-9)
                SignalOutcome.LOSS -> assertTrue(
                    abs(exit - s.stop) < 1e-9 || (s.direction == SignalDirection.BUY && exit <= s.stop) ||
                        (s.direction == SignalDirection.SELL && exit >= s.stop),
                )
                SignalOutcome.EXPIRED_PROFIT -> assertTrue(s.rNet!! > 0.0)
                SignalOutcome.EXPIRED_LOSS -> assertTrue(s.rNet!! < 0.0)
                else -> Unit
            }
        }
    }

    // ---- Non-repaint: prefix invariance ----

    @Test
    fun prefixInvarianceAppendingFutureBarsNeverChangesConfirmedSignals() {
        val full = candles(620)
        val cut = 480
        val prefix = full.take(cut)
        val fullAnalysis = analyse(full)
        val prefixAnalysis = analyse(prefix)
        val prefixLastClose = start + cut * barMs
        val fullConfirmed = fullAnalysis.signals.filter { it.confirmationTimeMs <= prefixLastClose }
        val prefixConfirmed = prefixAnalysis.signals.filter { it.confirmationTimeMs <= prefixLastClose }
        assertTrue("need signals inside the prefix", prefixConfirmed.isNotEmpty())
        assertEquals(prefixConfirmed.map { it.id }, fullConfirmed.map { it.id })
        assertEquals(prefixConfirmed.map { it.projectionOnly() }, fullConfirmed.map { it.projectionOnly() })
        // Later bars can only add outcomes or new signals, never remove or rewrite one.
        fullAnalysis.signals.forEach { s ->
            val inPrefix = prefixConfirmed.firstOrNull { it.id == s.id }
            if (inPrefix != null) assertEquals(inPrefix.projectionOnly(), s.projectionOnly())
        }
    }

    @Test
    fun truncatingTheEndLeavesOpenSignalsUnresolvedInsteadOfGuessing() {
        val full = candles(620)
        val cfg = settings()
        val fullAnalysis = analyse(full, cfg)
        val newest = fullAnalysis.signals.maxByOrNull { it.confirmationTimeMs }!!
        val truncated = full.takeWhile { it.timestamp <= newest.barOpenTimeMs }
        val cut = analyse(truncated, cfg)
        val same = cut.signals.firstOrNull { it.id == newest.id }!!
        assertEquals(newest.projectionOnly(), same.projectionOnly())
        assertTrue(same.isOpen)
        assertEquals(SignalOutcome.UNRESOLVED, same.outcome)
    }

    // ---- Archive immutability ----

    @Test
    fun archiveMergePreservesFirstShownRecordAndOnlyFillsOpenOutcomes() {
        val analysis = analyse(candles(620))
        val first = analysis.signals.first { !it.isOpen }
        // The newest closed bar does not always confirm a signal in V3, so build an open record explicitly.
        val open = analysis.signals.last().copy(
            outcome = SignalOutcome.UNRESOLVED,
            phase = NumerologyPhase.CONFIRMATION,
            resolvedAtMs = null,
            exitPrice = null,
            rGross = null,
            rNet = null,
        )
        val resolved = first.copy(outcome = SignalOutcome.WIN, phase = NumerologyPhase.RESOLVED, rGross = 1.0, rNet = 0.9, exitPrice = first.target, resolvedAtMs = first.expiryTimeMs)

        val previous = DeepNumerologyArchive(signals = listOf(resolved, open), forecasts = analysis.forecasts.take(1))
        val forged = resolved.copy(outcome = SignalOutcome.LOSS, rGross = -1.0, rNet = -1.0, exitPrice = resolved.stop)
        val freshOpen = open.copy(outcome = SignalOutcome.LOSS, phase = NumerologyPhase.RESOLVED, rGross = -1.0, rNet = -1.0, exitPrice = open.stop, resolvedAtMs = open.expiryTimeMs)
        val fresh = DeepNumerologyArchive(signals = listOf(forged, freshOpen), forecasts = emptyList())
        val merged = NumerologyArchive.merge(previous, fresh)
        assertEquals(2, merged.signals.size)
        val mergedResolved = merged.signals.first { it.id == resolved.id }
        assertEquals(SignalOutcome.WIN, mergedResolved.outcome)
        assertEquals(0.9, mergedResolved.rNet!!, 0.0)
        val mergedOpen = merged.signals.first { it.id == open.id }
        assertEquals(SignalOutcome.LOSS, mergedOpen.outcome)
        assertEquals(NumerologyPhase.RESOLVED, mergedOpen.phase)
        assertEquals(open.entry, mergedOpen.entry, 0.0)
        assertEquals(open.target, mergedOpen.target, 0.0)
        assertEquals(2, merged.signals.size)
    }

    @Test
    fun passingPreviousArchiveKeepsRecordsThatAreNoLongerInTheScan() {
        val analysis = analyse(candles(620))
        val oldSignal = analysis.signals.first { it.id == analysis.signals.first().id }
        val oldForecast = analysis.forecasts.first()
        val earlier = DeepNumerologyArchive(signals = listOf(oldSignal.copy(recordKind = RecordKind.LIVE)), forecasts = listOf(oldForecast))
        val again = analyse(candles(620), previous = earlier)
        val preserved = again.signals.first { it.id == oldSignal.id }
        assertEquals(RecordKind.LIVE, preserved.recordKind)
        assertTrue(again.forecasts.any { it.id == oldForecast.id })
    }

    // ---- Outcome resolution rules ----

    private fun signal(
        direction: SignalDirection = SignalDirection.BUY,
        entry: Double = 100.0,
        stop: Double = 98.0,
        target: Double = 103.0,
        horizon: Int = 4,
        spread: Double = 0.0,
        commission: Double = 0.0,
    ) = NumerologySignal(
        id = "test",
        symbol = "TEST",
        timeframe = "M15",
        provider = "FIXTURE",
        direction = direction,
        zoneId = "z",
        barOpenTimeMs = 0L,
        confirmationTimeMs = barMs,
        dataCutoffMs = 0L,
        anchorTimeUtcMs = 0L,
        zoneLow = 99.0,
        zoneHigh = 99.5,
        zoneCenter = 99.25,
        zoneScore = 60.0,
        engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GOLDEN_RATIO),
        entry = entry,
        stop = stop,
        target = target,
        horizonBars = horizon,
        expiryTimeMs = barMs + horizon * barMs,
        spread = spread,
        commission = commission,
        phaseAtCreation = NumerologyPhase.CONFIRMATION,
        validatedAtCreation = false,
        formulaVersion = NumerologySpec.FORMULA_VERSION,
        parameterHash = "h",
        forecastId = "f",
        featureSnapshot = emptyMap(),
        recordKind = RecordKind.HISTORICAL_BACKTEST,
        dataQuality = "test",
    )

    @Test
    fun sameBarStopAndTargetTakesTheStopConservatively() {
        val s = signal()
        val resolved = DeepNumerologyEngine.resolveSignal(s, barTimestamp = barMs, barCloseMs = 2 * barMs, hi = 104.0, lo = 97.0, openPrice = 100.0, closePrice = 103.5)
        assertEquals(SignalOutcome.LOSS, resolved.outcome)
        assertEquals(98.0, resolved.exitPrice!!, 0.0)
        assertEquals(-1.0, resolved.rGross!!, 1e-12)
        assertEquals(NumerologyPhase.RESOLVED, resolved.phase)
        assertEquals(2 * barMs, resolved.resolvedAtMs)
    }

    @Test
    fun stopGapFillsAtTheOpenAndTargetPaysAtTheTarget() {
        val gap = DeepNumerologyEngine.resolveSignal(signal(), barMs, 2 * barMs, hi = 99.0, lo = 96.0, openPrice = 97.0, closePrice = 97.5)
        assertEquals(SignalOutcome.LOSS, gap.outcome)
        assertEquals(97.0, gap.exitPrice!!, 0.0)
        assertEquals(-1.5, gap.rGross!!, 1e-12)
        val win = DeepNumerologyEngine.resolveSignal(signal(direction = SignalDirection.SELL, entry = 100.0, stop = 102.0, target = 97.0), barMs, 2 * barMs, hi = 100.5, lo = 96.0, openPrice = 100.0, closePrice = 96.5)
        assertEquals(SignalOutcome.WIN, win.outcome)
        assertEquals(97.0, win.exitPrice!!, 0.0)
        assertEquals(1.5, win.rGross!!, 1e-12)
    }

    @Test
    fun expiryClosesAtTheHorizonAndCostsReduceNetR() {
        val s = signal(spread = 0.05, commission = 0.05)
        val held = DeepNumerologyEngine.resolveSignal(s, barMs, 2 * barMs, hi = 100.5, lo = 99.5, openPrice = 100.0, closePrice = 100.4)
        assertTrue(held.isOpen)
        val expiryClose = s.expiryTimeMs
        val expired = DeepNumerologyEngine.resolveSignal(s, barTimestamp = expiryClose - barMs, barCloseMs = expiryClose, hi = 100.6, lo = 99.7, openPrice = 100.0, closePrice = 100.4)
        assertEquals(SignalOutcome.EXPIRED_PROFIT, expired.outcome)
        assertEquals(0.2, expired.rGross!!, 1e-12)
        assertEquals(0.2 - 0.1 / 2.0, expired.rNet!!, 1e-12)
        val flat = DeepNumerologyEngine.resolveSignal(s.copy(spread = 0.0, commission = 0.0), barTimestamp = expiryClose - barMs, barCloseMs = expiryClose, hi = 100.6, lo = 99.7, openPrice = 100.0, closePrice = 100.0)
        assertEquals(SignalOutcome.EXPIRED_FLAT, flat.outcome)
        val loss = DeepNumerologyEngine.resolveSignal(s.copy(spread = 0.0, commission = 0.0), barTimestamp = expiryClose - barMs, barCloseMs = expiryClose, hi = 100.6, lo = 99.7, openPrice = 100.0, closePrice = 99.6)
        assertEquals(SignalOutcome.EXPIRED_LOSS, loss.outcome)
    }

    @Test
    fun resolutionNeverRunsOnTheConfirmationBarAndZeroRiskIsVoid() {
        val s = signal()
        val sameBar = DeepNumerologyEngine.resolveSignal(s, barTimestamp = 0L, barCloseMs = barMs, hi = 104.0, lo = 97.0, openPrice = 100.0, closePrice = 100.0)
        assertTrue(sameBar.isOpen)
        val void = DeepNumerologyEngine.resolveSignal(signal(stop = 100.0), barMs, 2 * barMs, hi = 104.0, lo = 97.0, openPrice = 100.0, closePrice = 100.0)
        assertEquals(SignalOutcome.VOID, void.outcome)
        assertEquals(NumerologyPhase.RESOLVED, void.phase)
    }

    // ---- Forecasts ----

    @Test
    fun forecastsAreStoredBeforeOutcomesAndResolveAfterwards() {
        val analysis = analyse(candles(620))
        assertTrue(analysis.forecasts.isNotEmpty())
        val resolved = analysis.forecasts.filter { it.resolved }
        assertTrue(resolved.isNotEmpty())
        for (f in analysis.forecasts) {
            assertTrue(f.intervalLow <= f.intervalHigh)
            assertTrue(f.createdAtMs <= f.earliestInteractionMs)
            assertTrue(f.earliestInteractionMs <= f.latestInteractionMs)
            if (f.resolved) {
                assertNotNull(f.interacted)
                if (f.interacted == true) {
                    assertNotNull(f.interactionTimeMs)
                    assertTrue(f.interactionTimeMs!! > f.createdAtMs)
                    assertTrue(f.interactionTimeMs!! <= f.latestInteractionMs + barMs)
                    assertTrue(f.supportingSample >= 0)
                } else {
                    assertTrue(f.resolutionNote.contains("expired"))
                }
            }
        }
        // With fewer than the calibration sample resolved forecasts, no probability may be invented.
        val early = analysis.forecasts.first()
        assertNull(early.interactionProbability)
        assertNull(early.upReactionProbability)
        assertNull(early.continuationProbability)
    }

    // ---- Settings, gating, diagnostic output ----

    @Test
    fun settingsAreSanitisedAndHashChangesWithParameters() {
        val wild = DeepNumerologySettings(
            horizonBars = -5,
            targetR = Double.NaN,
            stopBufferAtr = 99.0,
            zoneToleranceAtr = -1.0,
            minResonanceScore = 900.0,
            swingLookback = 0,
            maxAnchors = 500,
            minSamplesForValidation = 1,
            contextStride = 0,
            spread = -3.0,
            commission = Double.POSITIVE_INFINITY,
            enabledEngines = setOf(NumerologyEngine.SYMBOLIC_REGRESSION),
            budget = ResearchBudget(maxPopulation = 1000, maxGenerations = 0, maxEvaluations = 1, maxTimeMs = 1_000_000L, maxDatasetBars = 1),
        ).sanitized()
        assertTrue(wild.horizonBars in 4..500)
        assertEquals(1.5, wild.targetR, 0.0)
        assertTrue(wild.stopBufferAtr in 0.0..3.0)
        assertTrue(wild.zoneToleranceAtr in 0.02..2.0)
        assertTrue(wild.minResonanceScore in 0.0..100.0)
        assertTrue(wild.swingLookback >= 2)
        assertTrue(wild.maxAnchors <= 12)
        assertTrue(wild.minSamplesForValidation >= 5)
        assertTrue(wild.contextStride >= 1)
        assertEquals(0.0, wild.spread, 0.0)
        assertEquals(0.0, wild.commission, 0.0)
        assertTrue(wild.enabledEngines.none { it.isResearch })
        assertTrue(wild.budget.maxPopulation <= 64 && wild.budget.maxGenerations >= 1 && wild.budget.maxTimeMs <= 10_000L)
        val a = DeepNumerologySettings(horizonBars = 20).parameterHash()
        val b = DeepNumerologySettings(horizonBars = 21).parameterHash()
        assertFalse(a == b)
        assertEquals(a, DeepNumerologySettings(horizonBars = 20).parameterHash())
        assertFalse(DeepNumerologySettings().researchEnabled)
        assertEquals(NumerologyDisplayMode.SMART, DeepNumerologySettings().displayMode)
    }

    @Test
    fun diagnosticOutputsCoverAllTwentyEnginesAndStayExperimentalWithoutEvidence() {
        val analysis = analyse(candles(620))
        assertEquals(20, analysis.contributions.size)
        val research = analysis.contributions.filter { it.engine.isResearch }
        assertTrue(research.all { it.readiness == EngineReadiness.DISABLED })
        assertTrue(analysis.zones.isNotEmpty())
        assertTrue(analysis.zones.all { it.engines.size >= 2 })
        assertTrue(analysis.zones.all { it.low < it.center && it.center < it.high })
        assertTrue(analysis.ablation.isNotEmpty())
        assertTrue(analysis.ablation.all { it.delta >= 0.0 })
        assertTrue(analysis.watches.all { it.score >= 0.0 })
        // Without enough resolved records no engine may be called validated.
        val strict = analyse(candles(620), settings().copy(minSamplesForValidation = 500))
        val inference = strict.contributions.filter { !it.engine.isResearch }
        assertTrue(inference.none { it.readiness == EngineReadiness.VALIDATED })
        assertFalse(strict.signals.any { it.validatedAtCreation })
        assertTrue(strict.noSignalReason.isNotBlank())
        val gate = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, strict.signals, settings().copy(minSamplesForValidation = 500))
        assertFalse(gate.validated)
        assertTrue(gate.reason.startsWith("Experimental") || gate.reason.startsWith("Disabled"))
        // A readiness value is always consistent with the gate on the same records.
        analysis.contributions.filter { !it.engine.isResearch }.forEach { c ->
            val g = NumerologyStats.evidenceGate(c.engine, analysis.signals, settings())
            assertEquals(g.validated, c.readiness == EngineReadiness.VALIDATED)
        }
    }

    @Test
    fun thresholdFiltersWeakZonesAndOnlyEnabledEnginesContribute() {
        val strong = analyse(candles(620), settings(threshold = 90.0))
        val weak = analyse(candles(620), settings(threshold = 0.0))
        assertTrue(strong.signals.size <= weak.signals.size)
        assertTrue(strong.signals.all { it.zoneScore >= 90.0 })
        val onlyTwo = NumerologyEngine.defaultEnabled - setOf(
            NumerologyEngine.HEXAGONAL, NumerologyEngine.GANN_SQUARE_OF_144, NumerologyEngine.LUCAS,
            NumerologyEngine.MODULAR, NumerologyEngine.THREE_SIX_NINE, NumerologyEngine.PRIMES,
            NumerologyEngine.DIGITAL_ROOT, NumerologyEngine.DEEP_GEOMETRY, NumerologyEngine.NUMERICAL_SYMMETRY,
            NumerologyEngine.PRICE_TIME_SQUARING,
        )
        val restricted = analyse(candles(620), settings(enabled = onlyTwo))
        restricted.signals.forEach { s -> assertTrue(onlyTwo.containsAll(s.engines)) }
        restricted.zones.forEach { z -> assertTrue(onlyTwo.containsAll(z.engines)) }
        val none = NumerologyEngine.inferenceEngines - enabled(onlyTwo)
        assertTrue(none.isNotEmpty())
        assertTrue(restricted.contributions.filter { it.engine in none }.all { it.projectionCount == 0 })
    }

    private fun enabled(set: Set<NumerologyEngine>): Set<NumerologyEngine> = set

    @Test
    fun insufficientHistoryReturnsNoSignalInsteadOfCrashing() {
        val analysis = analyse(candles(40))
        assertEquals(40, analysis.barsAnalysed)
        assertTrue(analysis.signals.isEmpty())
        assertTrue(analysis.noSignalReason.contains("Need at least"))
        val messy = candles(200).mapIndexed { i, c ->
            when (i % 7) {
                0 -> c.copy(close = Double.NaN)
                1 -> c.copy(high = c.low - 1.0)
                else -> c
            }
        } + candles(1)
        val analysed = analyse(messy)
        assertTrue(analysed.barsAnalysed > 0)
        assertTrue(analysed.signals.all { it.entry.isFinite() && it.stop.isFinite() && it.target.isFinite() })
    }

    // ---- Performance/cross-check of stats on engine output ----

    @Test
    fun performanceRecomputedFromEngineSignalsMatchesDirectCount() {
        val analysis = analyse(candles(620), settings(spread = 0.02))
        val stats = NumerologyStats.performance(analysis.signals, minSamples = 30)
        assertEquals(analysis.signals.size, stats.total)
        assertEquals(analysis.signals.count { it.outcome == SignalOutcome.WIN }, stats.wins)
        assertEquals(analysis.signals.count { it.outcome == SignalOutcome.LOSS }, stats.losses)
        assertEquals(analysis.signals.count { it.outcome == SignalOutcome.UNRESOLVED }, stats.unresolved)
        val binary = stats.wins + stats.losses
        if (binary > 0) assertEquals(stats.wins * 100.0 / binary, stats.winRatePercent!!, 1e-9)
        assertEquals(binary >= 30, stats.sampleSufficient)
        assertTrue(stats.denominatorNote.contains("Win rate"))
    }

    // ---- Zone clustering & scoring contract ----

    @Test
    fun resonanceScoreIsBoundedAndNotAProbability() {
        val zone = ResonanceZone(
            id = "z",
            low = 99.0,
            high = 101.0,
            center = 100.0,
            role = ZoneRole.SUPPORT,
            projections = emptyList(),
            engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE, NumerologyEngine.GOLDEN_RATIO),
            score = ResonanceScoring.score(
                ResonanceScoring.convergence(3),
                ResonanceScoring.reliability(0, 0),
                ResonanceScoring.phaseAlignment(true, 0.0, 0.0),
                ResonanceScoring.clusterStability(0.0, 0.25),
            ),
            convergence = ResonanceScoring.convergence(3),
            reliability = 0.5,
            phaseAlignment = 1.0,
            stability = 1.0,
            firstSeenBar = 10,
        )
        assertTrue(zone.score in 0.0..100.0)
        assertEquals(100.0, ResonanceScoring.score(1.0, 1.0, 1.0, 1.0), 1e-9)
        assertEquals(0.5, ResonanceScoring.reliability(0, 0), 1e-12)
        assertEquals(0.0, ResonanceScoring.clusterStability(1.0, 0.25), 1e-12)
        val high = zone.copy(score = 95.0, engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GOLDEN_RATIO))
        val stats = NumerologyStats.performance(emptyList())
        assertNull(stats.winRatePercent)
        assertFalse(stats.sampleSufficient)
        assertTrue(high.score == 95.0)
    }
}
