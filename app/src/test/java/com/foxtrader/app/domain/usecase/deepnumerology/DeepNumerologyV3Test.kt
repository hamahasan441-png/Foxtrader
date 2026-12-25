package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.MarketDataStateClassifier
import com.foxtrader.app.domain.model.MarketDataState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.sin

class DeepNumerologyV3Test {
    private val barMs = 15 * 60_000L
    private val start = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    private fun candles(count: Int, period: Double = 44.0, amplitude: Double = 5.0, base: Double = 100.0): List<Candle> =
        List(count) { i ->
            val center = base + 0.015 * i + amplitude * sin(2.0 * PI * i / period)
            val open = base + 0.015 * i + amplitude * sin(2.0 * PI * (i - 1) / period)
            val wiggle = 0.35 + 0.1 * sin(i * 1.7)
            Candle(start + i * barMs, open, maxOf(open, center) + wiggle, minOf(open, center) - wiggle, center, 1000.0 + i)
        }

    private fun analyse(
        list: List<Candle>,
        cfg: DeepNumerologySettings = DeepNumerologySettings(),
        previous: DeepNumerologyArchive = DeepNumerologyArchive(),
    ) = DeepNumerologyEngine.analyse("TEST", "M15", "FIXTURE", list, barMs, cfg, previous)

    private fun gateSignal(
        i: Int,
        outcome: SignalOutcome,
        rGross: Double,
        rNet: Double,
        spread: Double = 0.08,
        horizonBars: Int = 4,
        engines: Set<NumerologyEngine> = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE),
    ) = NumerologySignal(
        id = "g$i",
        symbol = "TEST",
        timeframe = "M15",
        provider = "FIXTURE",
        direction = SignalDirection.BUY,
        zoneId = "z1",
        barOpenTimeMs = i * barMs,
        confirmationTimeMs = i * barMs + barMs,
        dataCutoffMs = i * barMs,
        anchorTimeUtcMs = 0L,
        zoneLow = 98.5,
        zoneHigh = 99.5,
        zoneCenter = 99.0,
        zoneScore = 60.0,
        engines = engines,
        entry = 100.0,
        stop = 98.0,
        target = 103.0,
        horizonBars = horizonBars,
        expiryTimeMs = i * barMs + (horizonBars + 1) * barMs,
        spread = spread,
        commission = 0.0,
        phaseAtCreation = NumerologyPhase.CONFIRMATION,
        validatedAtCreation = false,
        formulaVersion = NumerologySpec.FORMULA_VERSION,
        parameterHash = "h",
        forecastId = "f$i",
        featureSnapshot = emptyMap(),
        recordKind = RecordKind.HISTORICAL_BACKTEST,
        dataQuality = "test",
        outcome = outcome,
        phase = NumerologyPhase.RESOLVED,
        resolvedAtMs = i * barMs + 2 * barMs,
        exitPrice = 101.0,
        rGross = rGross,
        rNet = rNet,
    )

    // ---- 2.3 Independent evidence counting ----

    @Test
    fun correlatedEnginesCountAsOneIndependentFamily() {
        val geometry = setOf(
            NumerologyEngine.GANN_SQUARE_OF_NINE,
            NumerologyEngine.GANN_SQUARE_OF_144,
            NumerologyEngine.HEXAGONAL,
            NumerologyEngine.DEEP_GEOMETRY,
        )
        assertEquals(1, independentFamilies(geometry))
        assertEquals(1, independentFamilies(setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.LUCAS, NumerologyEngine.GOLDEN_RATIO)))
        assertEquals(2, independentFamilies(setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE)))
        assertEquals(1, independentFamilies(setOf(NumerologyEngine.DIGITAL_ROOT, NumerologyEngine.MODULAR, NumerologyEngine.THREE_SIX_NINE)))
        assertEquals(4, independentFamilies(NumerologyEngine.inferenceEngines.toSet()))
        // Cycle engines are context only and never count as price evidence.
        assertEquals(0, independentFamilies(setOf(NumerologyEngine.HARMONIC, NumerologyEngine.FOURIER, NumerologyEngine.PHASE_SYNC)))
        // A cluster of correlated geometry engines cannot form a zone when 2 families are required.
        val geomOnly = analyse(
            candles(400),
            DeepNumerologySettings(
                enabledEngines = geometry,
                minResonanceScore = 0.0,
                minFamiliesPerZone = 2,
                swingLookback = 4,
                maxAnchors = 6,
                contextStride = 16,
            ),
        )
        assertTrue(geomOnly.signals.isEmpty())
        assertTrue(geomOnly.zones.isEmpty())
        // With one family allowed, the same engines can form zones, proving the filter was the cause.
        val oneFamily = analyse(
            candles(400),
            DeepNumerologySettings(
                enabledEngines = geometry,
                minResonanceScore = 0.0,
                minFamiliesPerZone = 1,
                swingLookback = 4,
                maxAnchors = 6,
                contextStride = 16,
            ),
        )
        assertTrue(oneFamily.zones.isNotEmpty())
        assertTrue(oneFamily.zones.all { it.independentFamilies == 1 })
        // Convergence is monotone in families and bounded.
        assertTrue(ResonanceScoring.convergenceFamilies(2) > ResonanceScoring.convergenceFamilies(1))
        assertTrue(ResonanceScoring.convergenceFamilies(9) <= ResonanceScoring.convergenceFamilies(4))
    }

    // ---- 2.5 Closed-candle confirmation hypotheses ----

    @Test
    fun confirmationRulesAreIndependentClosedCandleHypotheses() {
        // SUPPORT zone [99, 100], BUY confirmation.
        fun buy(rule: ConfirmationRule, o: Double, h: Double, l: Double, c: Double, atr: Double = 1.0, prevH: Double = 100.5, prevL: Double = 99.6) =
            PriceReaction.confirmed(rule, SignalDirection.BUY, 99.0, 100.0, o, h, l, c, prevH, prevL, atr)

        // Touch + close back above 100.
        val normal = buy(ConfirmationRule.TOUCH_CLOSE, 99.8, 100.6, 99.4, 100.4)
        assertTrue(normal)
        // A bar that never touches the zone cannot confirm anything.
        assertFalse(buy(ConfirmationRule.TOUCH_CLOSE, 100.8, 101.2, 100.6, 101.0))
        // Touch but close back inside the zone: no confirmation.
        assertFalse(buy(ConfirmationRule.TOUCH_CLOSE, 99.8, 100.6, 99.4, 99.9))
        // Rejection wick rule passes on a lower-wick reversal bar, fails on a bar with a long upper wick.
        assertTrue(buy(ConfirmationRule.REJECTION, 99.8, 100.6, 99.4, 100.4))
        assertFalse(buy(ConfirmationRule.REJECTION, 100.4, 105.0, 99.6, 100.2))
        // Sweep + reclaim needs a sweep of the prior low or the zone low before the close back.
        assertTrue(buy(ConfirmationRule.SWEEP_RECLAIM, 99.9, 100.5, 98.8, 100.3, prevL = 100.2))
        assertFalse(buy(ConfirmationRule.SWEEP_RECLAIM, 99.9, 100.5, 99.5, 100.3, prevL = 98.0))
        // Displacement needs a large body and a close clearing the zone edge by 0.05 ATR.
        assertTrue(buy(ConfirmationRule.DISPLACEMENT, 99.8, 102.2, 99.6, 102.0, atr = 2.0))
        assertFalse(buy(ConfirmationRule.DISPLACEMENT, 99.9, 100.5, 99.7, 100.2, atr = 2.0))

        // SELL mirror: RESISTANCE zone [100, 101].
        fun sell(rule: ConfirmationRule, o: Double, h: Double, l: Double, c: Double, atr: Double = 1.0, prevH: Double = 100.5, prevL: Double = 99.6) =
            PriceReaction.confirmed(rule, SignalDirection.SELL, 100.0, 101.0, o, h, l, c, prevH, prevL, atr)
        assertTrue(sell(ConfirmationRule.TOUCH_CLOSE, 100.2, 100.6, 99.4, 99.6))
        assertTrue(sell(ConfirmationRule.REJECTION, 100.2, 100.6, 99.4, 99.6))
        assertTrue(sell(ConfirmationRule.SWEEP_RECLAIM, 100.1, 101.2, 99.5, 99.7, prevH = 100.8))
        assertFalse(sell(ConfirmationRule.SWEEP_RECLAIM, 100.1, 100.9, 99.5, 99.7, prevH = 102.0))
        assertTrue(sell(ConfirmationRule.DISPLACEMENT, 100.2, 100.4, 97.8, 98.0, atr = 2.0))
        // Degenerate inputs never confirm.
        assertFalse(buy(ConfirmationRule.TOUCH_CLOSE, 100.0, 100.0, 100.0, 100.0, atr = 0.0))
        assertFalse(buy(ConfirmationRule.TOUCH_CLOSE, 100.0, 99.0, 101.0, 100.5))
    }

    // ---- 2.6 Signal governor ----

    private class FakeZone(override val id: String, override var resetReady: Boolean = false) : ZoneSessionView

    private fun openSignalAt(direction: SignalDirection = SignalDirection.BUY, zoneId: String = "z1", entry: Double = 100.0): NumerologySignal =
        gateSignal(0, SignalOutcome.UNRESOLVED, 0.0, 0.0).copy(direction = direction, zoneId = zoneId, entry = entry, outcome = SignalOutcome.UNRESOLVED)

    @Test
    fun governorEnforcesLifecycleLimitsDeterministically() {
        val base = DeepNumerologySettings(
            horizonBars = 10,
            cooldownBars = 0,
            lossCooldownMultiplier = 1.5,
            minSignalSeparationBars = 2,
            minSignalSeparationAtr = 0.35,
            maxOpenSignals = 2,
            maxSpreadAtr = 0.15,
            allowHedge = false,
        ).sanitized()

        // 1. Allow, then block a second signal in the same zone while it is open.
        run {
            val g = SignalGovernor(base)
            val z = FakeZone("z1", resetReady = true)
            assertTrue(g.decide(z, SignalDirection.BUY, barIndex = 10, atr = 2.0, entry = 100.0, openSignals = emptyList()).allowed)
            val blocked = g.decide(z, SignalDirection.BUY, barIndex = 12, atr = 2.0, entry = 100.0, openSignals = listOf(openSignalAt()))
            assertFalse(blocked.allowed)
            assertEquals("open_in_zone", blocked.reason)
        }
        // 2. Opposing open signal is blocked by default and allowed only with allowHedge.
        run {
            val g = SignalGovernor(base)
            val z2 = FakeZone("z2", resetReady = true)
            val blocked = g.decide(z2, SignalDirection.SELL, barIndex = 12, atr = 2.0, entry = 100.0, openSignals = listOf(openSignalAt(SignalDirection.BUY, "z1")))
            assertEquals("opposing_open", blocked.reason)
            val hedge = SignalGovernor(base.copy(allowHedge = true).sanitized())
            assertTrue(hedge.decide(z2, SignalDirection.SELL, barIndex = 12, atr = 2.0, entry = 100.0, openSignals = listOf(openSignalAt(SignalDirection.BUY, "z1"))).allowed)
        }
        // 3. Maximum simultaneous exposure.
        run {
            val g = SignalGovernor(base)
            val blocked = g.decide(FakeZone("z3", true), SignalDirection.BUY, 20, 2.0, 100.0, listOf(openSignalAt(zoneId = "z1"), openSignalAt(zoneId = "z2")))
            assertEquals("max_open", blocked.reason)
        }
        // 4. Minimum bar separation between any two signals.
        run {
            val g = SignalGovernor(base)
            assertTrue(g.decide(FakeZone("z1", true), SignalDirection.BUY, 10, 2.0, 100.0, emptyList()).allowed)
            assertEquals("separation_bars", g.decide(FakeZone("z2", true), SignalDirection.BUY, 11, 2.0, 104.0, emptyList()).reason)
        }
        // 5. ATR-based entry separation inside the cooldown window.
        run {
            val g = SignalGovernor(base)
            assertTrue(g.decide(FakeZone("z1", true), SignalDirection.BUY, 10, 2.0, 100.0, emptyList()).allowed)
            assertEquals("separation_atr", g.decide(FakeZone("z2", true), SignalDirection.BUY, 13, 2.0, 100.5, emptyList()).reason)
            assertTrue(g.decide(FakeZone("z2", true), SignalDirection.BUY, 13, 2.0, 103.0, emptyList()).allowed)
        }
        // 6. Controlled re-entry: needs a genuine zone reset.
        run {
            val g = SignalGovernor(base)
            val z = FakeZone("z1", resetReady = true)
            assertTrue(g.decide(z, SignalDirection.BUY, 10, 2.0, 100.0, emptyList()).allowed)
            g.onResolved(gateSignal(10, SignalOutcome.WIN, 1.5, 1.45), barIndex = 20)
            z.resetReady = false
            assertEquals("no_zone_reset", g.decide(z, SignalDirection.BUY, 40, 2.0, 100.0, emptyList()).reason)
            z.resetReady = true
            assertTrue(g.decide(z, SignalDirection.BUY, 40, 2.0, 100.0, emptyList()).allowed)
        }
        // 7. Adaptive cooldown: longer after a loss, measured from resolution.
        run {
            val g = SignalGovernor(base)
            val z = FakeZone("z1", resetReady = true)
            g.decide(z, SignalDirection.BUY, 10, 2.0, 100.0, emptyList())
            g.onResolved(gateSignal(10, SignalOutcome.LOSS, -1.0, -1.04), barIndex = 20)
            assertEquals("zone_cooldown", g.decide(z, SignalDirection.BUY, 32, 2.0, 100.0, emptyList()).reason)
            z.resetReady = true
            assertTrue(g.decide(z, SignalDirection.BUY, 36, 2.0, 100.0, emptyList()).allowed)

            val win = SignalGovernor(base)
            val zw = FakeZone("zw", resetReady = true)
            win.decide(zw, SignalDirection.BUY, 10, 2.0, 100.0, emptyList())
            win.onResolved(gateSignal(10, SignalOutcome.WIN, 1.5, 1.45).copy(zoneId = "zw"), barIndex = 20)
            zw.resetReady = true
            assertEquals("zone_cooldown", win.decide(zw, SignalDirection.BUY, 29, 2.0, 100.0, emptyList()).reason)
            assertTrue(win.decide(zw, SignalDirection.BUY, 31, 2.0, 100.0, emptyList()).allowed)
        }
        // 8. Excessive spread rejection.
        run {
            val wide = SignalGovernor(base.copy(spread = 0.5).sanitized())
            assertEquals("excessive_spread", wide.decide(FakeZone("z1", true), SignalDirection.BUY, 10, 2.0, 100.0, emptyList()).reason)
        }
        // 9. Stats count every candidate exactly once.
        run {
            val g = SignalGovernor(base)
            g.decide(FakeZone("z1", true), SignalDirection.BUY, 10, 2.0, 100.0, emptyList())
            g.decide(FakeZone("z1", true), SignalDirection.BUY, 11, 2.0, 100.0, emptyList())
            val stats = g.stats()
            assertEquals(2, stats.candidates)
            assertEquals(1, stats.emitted)
            assertEquals(1, stats.blockedCount("separation_bars"))
        }
    }

    // ---- 2.7 Statistical gate ----

    @Test
    fun gateRequiresCostsAndUsesPayoffBreakEvenInsteadOfAFixedWinRate() {
        val cfg = DeepNumerologySettings().sanitized()
        assertTrue(cfg.requireCosts)
        assertEquals(0.0, cfg.minWinRateLowerBound, 0.0)

        // Winners with zero costs cannot validate: the apparent edge is gross only.
        val zeroCost = List(35) { i -> gateSignal(i, SignalOutcome.WIN, 1.0, 1.0, spread = 0.0) }
        val blocked = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, zeroCost, cfg)
        assertFalse(blocked.validated)
        assertFalse(blocked.costsCovered)
        assertTrue(blocked.reason.contains("costs"))

        // With costs recorded, the same winners validate.
        val costed = List(35) { i -> gateSignal(i, SignalOutcome.WIN, 1.0, 0.98) }
        val pass = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, costed, cfg)
        assertTrue(pass.validated)
        assertTrue(pass.costsCovered)
        assertEquals(0.0, pass.breakEvenWinRate!!, 1e-12)
        assertEquals(35.0, pass.effectiveSample, 1e-9)
        assertTrue(pass.netCiLow!! > 0.0)

        // A 45% win rate with a 2R payoff and costs is profitable and can validate.
        val payoff = List(1_000) { i ->
            val win = i % 20 < 9
            if (win) gateSignal(i, SignalOutcome.WIN, 2.0, 1.96) else gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04)
        }
        val payoffGate = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, payoff, cfg)
        assertTrue(payoffGate.winRate!! < 0.5)
        assertEquals(100.0 * 1.04 / 3.0, payoffGate.breakEvenWinRate!! * 100.0, 1e-6)
        assertEquals(payoffGate.breakEvenWinRate!!, payoffGate.requiredWinRate!!, 1e-12)
        assertTrue(payoffGate.validated)
        assertTrue(payoffGate.netCiLow!! > 0.0)
        assertTrue(payoffGate.effectiveSample <= 1_000.0 && payoffGate.effectiveSample > 0.0)
        val stats = NumerologyStats.performance(payoff, minSamples = 30)
        assertTrue(stats.winRatePercent!! < 50.0)
        assertTrue(stats.breakEvenWinRatePercent!! < stats.winRatePercent!!)
        assertTrue(stats.totalGrossR > stats.totalNetR)
        assertTrue(stats.costsCovered)
        assertTrue(stats.wilsonLowPercent!! in 30.0..50.0)
        assertTrue(stats.effectiveSample > 0.0)

        // Losing expectancy still fails even with enough samples and costs.
        val losers = List(1_000) { i ->
            if (i % 10 < 3) gateSignal(i, SignalOutcome.WIN, 1.0, 0.96) else gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04)
        }
        val fail = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, losers, cfg)
        assertFalse(fail.validated)
        assertTrue(fail.expectancyR!! < 0.0)

        // The old fixed 50% floor still applies when the user configures it.
        val withFloor = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, payoff, cfg.copy(minWinRateLowerBound = 0.5))
        assertFalse(withFloor.validated)
        assertTrue(withFloor.reason.contains("lower bound"))
        assertEquals(0.5, withFloor.requiredWinRate!!, 1e-12)

        // Turning the cost requirement off restores gross-only validation.
        val grossOnly = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, zeroCost, cfg.copy(requireCosts = false))
        assertTrue(grossOnly.validated)
    }

    @Test
    fun statisticalHelpersAreDeterministicAndAccountForSerialDependence() {
        assertEquals(0.5, NumerologyStats.payoffBreakEven(listOf(1.0, -1.0))!!, 1e-12)
        assertEquals(1.0 / 3.0, NumerologyStats.payoffBreakEven(listOf(2.0, -1.0))!!, 1e-12)
        assertEquals(0.0, NumerologyStats.payoffBreakEven(listOf(1.0, 2.0))!!, 1e-12)
        assertEquals(1.0, NumerologyStats.payoffBreakEven(listOf(-1.0, -2.0))!!, 1e-12)
        assertNull(NumerologyStats.payoffBreakEven(emptyList()))

        val iid = List(200) { if (it % 2 == 0) 1.0 else -1.0 }
        val clustered = List(200) { if (it < 100) 1.0 else -1.0 }
        assertEquals(200.0, NumerologyStats.effectiveSampleSize(iid), 1e-9)
        assertTrue(NumerologyStats.effectiveSampleSize(clustered) < 100.0)

        val a = NumerologyStats.blockBootstrapCi(List(50) { 1.0 }, trials = 60, seed = 7L)!!
        assertEquals(1.0, a.first, 0.0)
        assertEquals(1.0, a.second, 0.0)
        assertEquals(1.0, a.third, 0.0)
        val mixed = List(300) { i -> if (i % 20 < 9) 1.96 else -1.04 }
        val b1 = NumerologyStats.blockBootstrapCi(mixed, trials = 150, seed = 11L)!!
        val b2 = NumerologyStats.blockBootstrapCi(mixed, trials = 150, seed = 11L)!!
        assertEquals(b1, b2)
        assertEquals(0.31, b1.first, 1e-9)
        assertTrue(b1.second <= b1.first && b1.first <= b1.third)
        assertTrue(b1.second > 0.0)
        assertNull(NumerologyStats.blockBootstrapCi(emptyList()))
    }

    // ---- 3. Research loop ----

    @Test
    fun purgedWalkForwardExcludesOverlappingLabelsAndIsDeterministic() {
        val signals = List(100) { i ->
            if (i % 20 < 9) gateSignal(i, SignalOutcome.WIN, 2.0, 1.96, horizonBars = 10)
            else gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04, horizonBars = 10)
        }
        val report = NumerologyResearchLoop.purgedWalkForward(signals, barMs, folds = 4, embargoBars = 1, minSamples = 10)!!
        assertEquals(4, report.folds.size)
        assertEquals(0, report.folds[0].trainSignals)
        // Fold 1: 24 candidates confirmed before the embargo; labels overlapping the test start are purged.
        assertEquals(15, report.folds[1].trainSignals)
        assertEquals(9, report.folds[1].purgedSignals)
        assertEquals(24, report.folds[1].trainSignals + report.folds[1].purgedSignals)
        assertEquals(100, report.folds.sumOf { it.outOfSample.total })
        assertEquals(100, report.outOfSample.total)
        assertTrue(report.note.isNotBlank())
        val again = NumerologyResearchLoop.purgedWalkForward(signals, barMs, folds = 4, embargoBars = 1, minSamples = 10)!!
        assertEquals(report.folds.map { it.trainSignals to it.purgedSignals }, again.folds.map { it.trainSignals to it.purgedSignals })
        assertEquals(report.robust, again.robust)
        assertNull(NumerologyResearchLoop.purgedWalkForward(signals.take(4), barMs))
        assertNull(NumerologyResearchLoop.purgedWalkForward(signals, 0L))
        // A positive, stable series can be robust on out-of-sample folds.
        val strong = List(120) { i ->
            if (i % 10 < 8) gateSignal(i, SignalOutcome.WIN, 1.5, 1.46)
            else gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04)
        }
        val robust = NumerologyResearchLoop.purgedWalkForward(strong, barMs, folds = 3, embargoBars = 0, minSamples = 20)!!
        assertTrue(robust.robust)
    }

    @Test
    fun monteCarloPriceActionBaselineAndNegativeKnowledgeWork() {
        val signals = List(200) { i ->
            if (i % 20 < 9) gateSignal(i, SignalOutcome.WIN, 2.0, 1.96) else gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04)
        }
        val mc = NumerologyResearchLoop.monteCarlo(signals, trials = 120, seed = 5L)!!
        assertTrue(mc.totalRLow <= mc.totalRMedian && mc.totalRMedian <= mc.totalRHigh)
        assertTrue(mc.maxDrawdownMedian <= mc.maxDrawdownHigh)
        assertTrue(mc.probabilityOfLoss in 0.0..1.0)
        val mcAgain = NumerologyResearchLoop.monteCarlo(signals, trials = 120, seed = 5L)!!
        assertEquals(mc, mcAgain)
        assertNull(NumerologyResearchLoop.monteCarlo(signals.take(3)))
        assertNull(NumerologyResearchLoop.monteCarlo(emptyList()))

        // Price-action baseline: rising closes, BUY signal holds to the horizon close.
        val rising = List(40) { i -> Candle(start + i * barMs, 100.0 + i, 100.5 + i, 99.5 + i, 100.0 + i, 10.0) }
        val one = gateSignal(10, SignalOutcome.WIN, 2.0, 1.96, horizonBars = 5).copy(
            barOpenTimeMs = start + 10 * barMs,
            confirmationTimeMs = start + 11 * barMs,
            entry = 111.0,
            stop = 109.0,
            target = 117.0,
            rNet = 2.5,
        )
        val base = NumerologyResearchLoop.priceActionBaseline(rising, listOf(one), barMs)!!
        assertEquals(1, base.signals)
        assertEquals(2.5, base.numerologyExpectancyR!!, 1e-12)
        // Exit at bar 15 close = 115; entry 111, risk 2 -> gross 2.0 minus cost 0.08/2 = 0.04.
        assertEquals(1.96, base.baselineExpectancyR!!, 1e-9)
        assertEquals(0.54, base.incrementalR!!, 1e-9)
        assertTrue(base.note.contains("price-action"))
        assertNull(NumerologyResearchLoop.priceActionBaseline(emptyList(), listOf(one), barMs))
        assertNull(NumerologyResearchLoop.priceActionBaseline(rising, emptyList(), barMs))

        // Negative knowledge registry: rejected records are kept, deduplicated and survive a round trip.
        val record = ExperimentRecord(
            id = "e1", formula = "add(x0, x1)", generation = 1, seed = 3L, datasetHash = "hash1234567890abcdef",
            trainScore = 0.01, validationScore = -0.02, baselineScore = 0.0, accepted = false,
            reason = "did not beat baseline", evaluatedAtMs = 7L,
        )
        val report = ResearchReport(
            datasetHash = "hash1234567890abcdef", seed = 3L, formula = "", validationScore = -0.02,
            records = listOf(record, record.copy(id = "e2", formula = "mul(x0, x1)", validationScore = -0.03, reason = "overfit")),
        )
        var registry = NumerologyResearchLoop.registerRejected(report, NumerologyResearchLoop.NegativeKnowledgeRegistry())
        assertEquals(2, registry.findings.size)
        registry = NumerologyResearchLoop.registerRejected(report, registry)
        assertEquals(2, registry.findings.size)
        val back = NumerologyResearchLoop.decodeNegativeKnowledge(NumerologyResearchLoop.encodeNegativeKnowledge(registry))
        assertEquals(registry, back)
        assertEquals(NumerologyResearchLoop.NegativeKnowledgeRegistry(), NumerologyResearchLoop.decodeNegativeKnowledge("garbage"))
        assertTrue(back.findings.all { it.formulaVersion == NumerologySpec.FORMULA_VERSION && it.reason.isNotBlank() })

        // Champion / challenger promotion.
        val champion = ResearchReport(datasetHash = "h", seed = 1L, formula = "a", promoted = true, validationScore = 0.05, holdoutScore = 0.04, evaluations = 10)
        val weak = champion.copy(formula = "b", validationScore = 0.04, holdoutScore = 0.05, evaluations = 10)
        val strong = champion.copy(formula = "c", validationScore = 0.06, holdoutScore = 0.05, evaluations = 10)
        val notPromoted = champion.copy(formula = "d", promoted = false, validationScore = 0.9, holdoutScore = 0.9)
        assertFalse(NumerologyResearchLoop.shouldPromote(champion, weak))
        assertFalse(NumerologyResearchLoop.shouldPromote(champion, strong.copy(holdoutScore = 0.03)))
        assertTrue(NumerologyResearchLoop.shouldPromote(champion, strong))
        assertTrue(NumerologyResearchLoop.shouldPromote(null, strong))
        assertFalse(NumerologyResearchLoop.shouldPromote(null, notPromoted))
    }

    @Test
    fun representationSensitivityReportsWhetherAResultSurvivesAQuoteChange() {
        val list = candles(300)
        val cfg = DeepNumerologySettings(minResonanceScore = 20.0, swingLookback = 4, maxAnchors = 6, contextStride = 16, tickSize = 0.01)
        val a = NumerologyResearchLoop.representationSensitivity("TEST", "M15", "FIXTURE", list, barMs, cfg)!!
        val b = NumerologyResearchLoop.representationSensitivity("TEST", "M15", "FIXTURE", list, barMs, cfg)!!
        assertEquals(a, b)
        assertTrue(a.baseSignals >= 0 && a.rescaledSignals >= 0)
        assertTrue(a.matchedTimestamps in 0..minOf(a.baseSignals, a.rescaledSignals))
        if (a.matchedFraction != null) assertTrue(a.matchedFraction!! in 0.0..1.0)
        assertTrue(a.note.contains("Representation x100"))
        assertNull(NumerologyResearchLoop.representationSensitivity("TEST", "M15", "FIXTURE", emptyList(), barMs, cfg))
        assertNull(NumerologyResearchLoop.representationSensitivity("TEST", "M15", "FIXTURE", list, barMs, cfg, scale = 0.0))
    }

    // ---- 6. Engine V3 invariants on a full scan ----

    @Test
    fun engineV3NeverEmitsDuplicatesConflictsOrUncostedValidatedSignals() {
        val data = candles(1_500)
        val cfg = DeepNumerologySettings()
        val analysis = analyse(data, cfg)
        assertTrue("expected signals", analysis.signals.isNotEmpty())
        val ids = analysis.signals.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(analysis.signals.sortedBy { it.confirmationTimeMs }, analysis.signals)

        // At most one signal per closed bar, and at least minSignalSeparationBars between signals.
        val bars = analysis.signals.map { it.barOpenTimeMs }
        assertEquals(bars.size, bars.toSet().size)
        val sep = cfg.minSignalSeparationBars * barMs
        bars.zipWithNext().forEach { (a, b) -> assertTrue("gap ${(b - a) / barMs} bars", b - a >= sep) }

        // No opposing open signals and never more than maxOpenSignals at any moment.
        // Entry events sort before exit events on the same timestamp would understate overlap, so exits come first.
        class Event(val time: Long, val exit: Boolean, val signal: NumerologySignal)
        val events = ArrayList<Event>()
        analysis.signals.forEach { s ->
            events += Event(s.confirmationTimeMs + 1, exit = false, signal = s)
            if (s.resolvedAtMs != null) events += Event(s.resolvedAtMs!!, exit = true, signal = s)
        }
        val active = LinkedHashSet<String>()
        val byId = analysis.signals.associateBy { it.id }
        for (e in events.sortedWith(compareBy({ it.time }, { if (it.exit) 0 else 1 }))) {
            if (e.exit) {
                active.remove(e.signal.id)
            } else {
                active.add(e.signal.id)
                val open = active.mapNotNull { byId[it] }
                assertTrue("open count ${open.size}", open.size <= cfg.maxOpenSignals)
                assertEquals(1, open.map { it.direction }.toSet().size)
                assertEquals(open.size, open.map { it.zoneId }.toSet().size)
            }
        }
        // One open signal per zone at any time.
        analysis.signals.groupBy { it.zoneId }.forEach { (zone, list) ->
            val sorted = list.sortedBy { it.confirmationTimeMs }
            sorted.zipWithNext().forEach { (a, b) ->
                if (a.resolvedAtMs != null) assertTrue("zone $zone re-used while open", a.resolvedAtMs!! <= b.confirmationTimeMs)
            }
        }

        // Every signal carries at least two engines and two independent evidence families.
        analysis.signals.forEach { s ->
            assertTrue(s.engines.size >= 2)
            assertTrue((s.featureSnapshot["families"] ?: 0.0) >= cfg.minFamiliesPerZone.toDouble())
            assertEquals(s.formulaVersion, NumerologySpec.FORMULA_VERSION)
            assertTrue(s.discoveryTimeMs <= s.dataCutoffMs + barMs)
        }

        // Default scan has no costs, so no engine is validated and no signal is validated at creation.
        assertFalse(analysis.signals.any { it.validatedAtCreation })
        assertTrue(analysis.contributions.none { it.readiness == EngineReadiness.VALIDATED })
        assertTrue(analysis.governor.emitted == analysis.signals.size)
        assertTrue(analysis.governor.candidates >= analysis.governor.emitted)
        assertTrue(analysis.governor.blocked.isNotEmpty())

        // Zone invariants: only live, non-terminal zones are reported, bounded by the age rules.
        assertTrue(analysis.zones.all { it.active && !it.state.terminal })
        assertTrue(analysis.zones.all { it.ageBars <= cfg.maxZoneAgeBars })
        assertTrue(analysis.zones.all { it.touches >= 0 && it.rejections <= it.touches && it.touches <= it.ageBars })
        assertTrue(analysis.zones.all { it.freshness in 0.0..1.0 })
        assertTrue(analysis.zones.all { it.low < it.center && it.center < it.high })
        assertTrue(analysis.zones.all { it.independentFamilies >= cfg.minFamiliesPerZone })

        // A refresh with the previous archive neither duplicates one signal nor changes one.
        val again = analyse(data, cfg, DeepNumerologyArchive(analysis.signals, analysis.forecasts))
        assertEquals(analysis.signals.map { it.id }, again.signals.map { it.id })
        assertEquals(analysis.signals.map { it.entry to it.stop to it.target }, again.signals.map { it.entry to it.stop to it.target })
        assertEquals(analysis.signals.map { it.outcome }, again.signals.map { it.outcome })

        // Deterministic replay: a second fresh scan gives identical records.
        val replay = analyse(data, cfg)
        assertEquals(analysis.signals, replay.signals)
        assertEquals(analysis.zones.map { it.id to it.state }, replay.zones.map { it.id to it.state })
    }

    @Test
    fun engineReportsExplicitLifecycleAndBlockedReasons() {
        val cfg = DeepNumerologySettings(minResonanceScore = 0.0, swingLookback = 4, maxAnchors = 6, contextStride = 16)
        val analysis = analyse(candles(620), cfg)
        val reasons = analysis.governor.blocked.keys
        assertTrue(reasons.isNotEmpty())
        assertTrue(reasons.all { it in setOf("open_in_zone", "max_open", "opposing_open", "separation_bars", "zone_repeat", "zone_cooldown", "no_zone_reset", "separation_atr", "excessive_spread") })
        assertTrue(analysis.zones.all { it.state == ZoneState.DISCOVERED || it.state == ZoneState.WATCHING || it.state == ZoneState.TOUCHED || it.state == ZoneState.REJECTED || it.state == ZoneState.CONFLICTED || it.state == ZoneState.CONFIRMED || it.state == ZoneState.VALIDATED || it.state == ZoneState.TRIGGERED })
    }

    @Test
    fun forecastArchiveIsBoundedAndSignalsAreNeverDropped() {
        val forecast = NumerologyForecast(
            id = "f", symbol = "TEST", timeframe = "M15", provider = "FIXTURE", createdAtMs = 1L, dataCutoffMs = 0L,
            barIndex = 1, zoneLow = 99.0, zoneHigh = 101.0, zoneCenter = 100.0, zoneScore = 60.0,
            engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE),
            directionBias = SignalDirection.BUY, intervalLow = 99.0, intervalHigh = 101.0,
            earliestInteractionMs = 1L, latestInteractionMs = 10L, interactionProbability = null,
            upReactionProbability = null, downReactionProbability = null, continuationProbability = null,
            uncertaintyAtr = 0.5, supportingSample = 0, formulaVersion = NumerologySpec.FORMULA_VERSION,
            parameterHash = "h", recordKind = RecordKind.HISTORICAL_BACKTEST,
            resolved = true, interacted = false, resolutionNote = "expired without interaction",
        )
        val openForecast = forecast.copy(id = "f-open", resolved = false, interacted = null, resolutionNote = "")
        val many = (0 until 4_500).map { forecast.copy(id = "f$it", createdAtMs = it.toLong()) }
        val signals = List(10) { i -> gateSignal(i, SignalOutcome.WIN, 1.5, 1.46) }
        val merged = NumerologyArchive.merge(
            DeepNumerologyArchive(signals, many + openForecast),
            DeepNumerologyArchive(signals.take(5), emptyList()),
        )
        assertEquals(10, merged.signals.size)
        assertEquals(NumerologySpec.MAX_FORECASTS_RETAINED, merged.forecasts.size)
        assertTrue(merged.forecasts.any { it.id == "f-open" })
        assertTrue(merged.forecasts.any { it.id == "f4499" })
        assertFalse(merged.forecasts.any { it.id == "f0" })
    }

    // ---- P3 display filter and live-data freshness ----

    @Test
    fun smartModeShowsOnlyValidatedAndOpenSignalsAndProShowsHistory() {
        val experimental = List(50) { i -> gateSignal(i, SignalOutcome.LOSS, -1.0, -1.04).copy(validatedAtCreation = false) }
        val validated = gateSignal(100, SignalOutcome.WIN, 1.5, 1.46).copy(validatedAtCreation = true)
        val open = gateSignal(101, SignalOutcome.UNRESOLVED, 0.0, 0.0).copy(outcome = SignalOutcome.UNRESOLVED)
        val all = experimental + validated + open
        val smart = NumerologyViewFilter.smartSignals(all, showHistory = true, limit = 12)
        assertEquals(2, smart.size)
        assertTrue(smart.any { it.validatedAtCreation } && smart.any { it.isOpen })
        assertTrue(smart.none { !it.validatedAtCreation && !it.isOpen })
        val smartNoHistory = NumerologyViewFilter.smartSignals(smart, showHistory = false, limit = 12)
        assertEquals(1, smartNoHistory.size)
        assertTrue(smartNoHistory.single().isOpen)
        val pro = NumerologyViewFilter.proSignals(all, showHistory = true, limit = 30)
        assertEquals(30, pro.size)
        assertTrue(NumerologyViewFilter.proSignals(all, showHistory = false, limit = 30).single().isOpen)

        val visible = NumerologyViewFilter.visible(
            signals = all,
            visibleStartMs = validated.confirmationTimeMs,
            visibleEndMs = validated.confirmationTimeMs + barMs,
            horizonMs = Long.MAX_VALUE,
        )
        assertTrue(visible.any { it.id == validated.id })
        assertTrue(visible.none { it.id == experimental.first().id })
    }

    @Test
    fun liveDataFreshnessNeverReportsCachedOrStaleAsLive() {
        val now = 10_000_000L
        val bar = 60_000L
        fun state(ageMs: Long?, failed: Boolean = false, cached: Boolean = false, hasData: Boolean = true): MarketDataState =
            MarketDataStateClassifier.classify(
                nowMs = now,
                lastClosedBarCloseMs = ageMs?.let { now - it },
                barMs = bar,
                fetchFailed = failed,
                fromCache = cached,
                hasData = hasData,
            )
        assertEquals(MarketDataState.LIVE, state(30_000L))
        assertTrue(MarketDataState.LIVE.actionable)
        assertEquals(MarketDataState.DELAYED, state(150_000L))
        assertEquals(MarketDataState.STALE, state(600_000L))
        assertEquals(MarketDataState.CACHED, state(30_000L, cached = true))
        assertEquals(MarketDataState.STALE, state(30_000L, failed = true))
        assertEquals(MarketDataState.CACHED, state(600_000L, failed = true, cached = true))
        assertEquals(MarketDataState.ERROR, state(null, failed = true, hasData = false))
        assertEquals(MarketDataState.CONNECTING, state(null, hasData = false))
        assertFalse(MarketDataState.DELAYED.actionable)
        assertFalse(MarketDataState.STALE.actionable)
        assertFalse(MarketDataState.CACHED.actionable)
        assertFalse(MarketDataState.ERROR.actionable)
        assertEquals("12s", MarketDataStateClassifier.ageLabel(12_000L))
        assertEquals("2m", MarketDataStateClassifier.ageLabel(120_000L))
        assertEquals("2h", MarketDataStateClassifier.ageLabel(7_200_000L))
        assertEquals(0L, MarketDataStateClassifier.ageMs(100L, null))
        assertEquals(0L, MarketDataStateClassifier.ageMs(100L, 500L))
    }

    // ---- 9. Persistence of V3 fields ----

    @Test
    fun codecRoundTripsV3SignalAndSettingsFieldsAndReadsLegacyLines() {
        val signal = gateSignal(3, SignalOutcome.LOSS, -1.0, -1.04).copy(
            spread = 0.2,
            commission = 0.1,
            slippage = 0.02,
            discoveryTimeMs = 123_456L,
            phaseAtCreation = NumerologyPhase.TRIGGERED,
            validatedAtCreation = true,
            featureSnapshot = mapOf("families" to 3.0, "ctx.trend" to 1.0, "touches" to 4.0),
        )
        val back = DeepNumerologyCodec.decodeSignal(DeepNumerologyCodec.encodeSignal(signal))!!
        assertEquals(signal, back)
        assertEquals(0.32, back.costPerUnit, 1e-12)

        val custom = DeepNumerologySettings(
            slippage = 0.03,
            confirmationRule = ConfirmationRule.SWEEP_RECLAIM,
            cooldownBars = 18,
            lossCooldownMultiplier = 2.0,
            minSignalSeparationBars = 4,
            minSignalSeparationAtr = 0.6,
            resetDistanceAtr = 0.8,
            maxOpenSignals = 3,
            allowHedge = true,
            maxZoneAgeBars = 120,
            zoneExpiryBars = 60,
            invalidateBufferAtr = 0.5,
            minFamiliesPerZone = 3,
            maxSpreadAtr = 0.2,
            requireCosts = false,
            spread = 0.2,
            commission = 0.1,
        )
        val settingsBack = DeepNumerologyCodec.decodeSettings(DeepNumerologyCodec.encodeSettings(custom))
        assertEquals(custom.sanitized(), settingsBack)

        // A legacy settings line without the V3 trailing fields still decodes with safe defaults.
        val encoded = DeepNumerologyCodec.encodeSettings(DeepNumerologySettings()).split("|")
        val legacy = encoded.dropLast(15).joinToString("|")
        val decodedLegacy = DeepNumerologyCodec.decodeSettings(legacy)
        assertEquals(DeepNumerologySettings().sanitized(), decodedLegacy)

        // A legacy signal line without discovery time and slippage decodes with zero defaults.
        val signalFields = DeepNumerologyCodec.encodeSignal(signal).split("|")
        val legacySignal = signalFields.dropLast(2).joinToString("|")
        val decodedSignal = DeepNumerologyCodec.decodeSignal(legacySignal)!!
        assertEquals(0L, decodedSignal.discoveryTimeMs)
        assertEquals(0.0, decodedSignal.slippage, 0.0)
        assertEquals(signal.entry, decodedSignal.entry, 0.0)
    }
}
