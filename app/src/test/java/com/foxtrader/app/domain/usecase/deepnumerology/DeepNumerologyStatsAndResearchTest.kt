package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class DeepNumerologyStatsAndResearchTest {
    private val barMs = 15 * 60_000L
    private val start = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli()

    private fun sig(
        id: String,
        outcome: SignalOutcome = SignalOutcome.WIN,
        rNet: Double? = 1.0,
        rGross: Double? = rNet,
        direction: SignalDirection = SignalDirection.BUY,
        engines: Set<NumerologyEngine> = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE),
        recordKind: RecordKind = RecordKind.HISTORICAL_BACKTEST,
        confirmationTimeMs: Long = 1_000L,
        resolvedAtMs: Long? = confirmationTimeMs + 500L,
        horizonBars: Int = 12,
        entry: Double = 100.0,
        zoneCenter: Double = 99.0,
    ) = NumerologySignal(
        id = id,
        symbol = "TEST",
        timeframe = "M15",
        provider = "FIXTURE",
        direction = direction,
        zoneId = "z",
        barOpenTimeMs = confirmationTimeMs - barMs,
        confirmationTimeMs = confirmationTimeMs,
        dataCutoffMs = confirmationTimeMs - barMs,
        anchorTimeUtcMs = confirmationTimeMs - 10 * barMs,
        zoneLow = 98.5,
        zoneHigh = 99.5,
        zoneCenter = zoneCenter,
        zoneScore = 60.0,
        engines = engines,
        entry = entry,
        stop = 98.0,
        target = 103.0,
        horizonBars = horizonBars,
        expiryTimeMs = confirmationTimeMs + horizonBars * barMs,
        // V3 gate: evidence needs recorded trading costs, so fixtures carry a spread.
        spread = 0.05,
        commission = 0.0,
        phaseAtCreation = NumerologyPhase.CONFIRMATION,
        validatedAtCreation = false,
        formulaVersion = NumerologySpec.FORMULA_VERSION,
        parameterHash = "hash",
        forecastId = "f-$id",
        featureSnapshot = emptyMap(),
        recordKind = recordKind,
        dataQuality = "fixture",
        outcome = outcome,
        phase = if (outcome == SignalOutcome.UNRESOLVED) NumerologyPhase.CONFIRMATION else NumerologyPhase.RESOLVED,
        resolvedAtMs = if (outcome == SignalOutcome.UNRESOLVED) null else resolvedAtMs,
        exitPrice = if (outcome == SignalOutcome.UNRESOLVED) null else 101.0,
        rGross = if (outcome == SignalOutcome.UNRESOLVED) null else rGross,
        rNet = if (outcome == SignalOutcome.UNRESOLVED) null else rNet,
    )

    // ---- Performance statistics ----

    @Test
    fun winRateUsesOnlyBinaryOutcomesAndDisclosesOtherOutcomes() {
        val signals = listOf(
            sig("w1", SignalOutcome.WIN, 1.5, confirmationTimeMs = 100, resolvedAtMs = 200),
            sig("w2", SignalOutcome.WIN, 1.0, direction = SignalDirection.SELL, engines = setOf(NumerologyEngine.FIBONACCI), confirmationTimeMs = 200, resolvedAtMs = 300),
            sig("l1", SignalOutcome.LOSS, -1.0, confirmationTimeMs = 300, resolvedAtMs = 400),
            sig("l2", SignalOutcome.LOSS, -1.0, direction = SignalDirection.SELL, engines = setOf(NumerologyEngine.GANN_SQUARE_OF_NINE), confirmationTimeMs = 400, resolvedAtMs = 500),
            sig("e1", SignalOutcome.EXPIRED_PROFIT, 0.3, confirmationTimeMs = 500, resolvedAtMs = 510),
            sig("u1", SignalOutcome.UNRESOLVED, null, confirmationTimeMs = 600),
            sig("v1", SignalOutcome.VOID, 0.0, confirmationTimeMs = 700, resolvedAtMs = 710),
            sig("e2", SignalOutcome.EXPIRED_FLAT, 0.0, engines = setOf(NumerologyEngine.GANN_SQUARE_OF_NINE), confirmationTimeMs = 800, resolvedAtMs = 820),
        )
        val stats = NumerologyStats.performance(signals, minSamples = 4)
        assertEquals(8, stats.total)
        assertEquals(2, stats.wins)
        assertEquals(2, stats.losses)
        assertEquals(1, stats.expiredProfit)
        assertEquals(0, stats.expiredLoss)
        assertEquals(1, stats.expiredFlat)
        assertEquals(1, stats.voids)
        assertEquals(1, stats.unresolved)
        assertEquals(4, stats.resolved)
        assertEquals(50.0, stats.winRatePercent!!, 1e-9)
        assertTrue(stats.wilsonLowPercent!! < 50.0 && stats.wilsonHighPercent!! > 50.0)
        assertEquals(2.8 / 2.0, stats.profitFactor!!, 1e-9)
        assertEquals(0.8 / 6.0, stats.expectancyR!!, 1e-9)
        assertEquals(0.8, stats.totalNetR, 1e-9)
        assertEquals(2.0, stats.maxDrawdownR, 1e-9)
        assertEquals(2, stats.longestLosingRun)
        assertEquals((1.5 + 1.0 + 0.3) / 3.0, stats.averageWinR!!, 1e-9)
        assertTrue(stats.sampleSufficient)
        assertTrue(stats.denominatorNote.contains("2 TP wins"))
        assertTrue(stats.denominatorNote.contains("2 SL losses"))
        assertEquals(100L, stats.firstTimeMs)
        assertEquals(800L, stats.lastTimeMs)
    }

    @Test
    fun unresolvedAndVoidNeverBecomeWinsAndEmptyStatsAreNull() {
        val stats = NumerologyStats.performance(listOf(sig("u", SignalOutcome.UNRESOLVED, null), sig("v", SignalOutcome.VOID, 0.0)))
        assertEquals(2, stats.total)
        assertEquals(0, stats.wins)
        assertEquals(0, stats.losses)
        assertNull(stats.winRatePercent)
        assertNull(stats.profitFactor)
        assertNull(stats.expectancyR)
        assertFalse(stats.sampleSufficient)
        val empty = NumerologyStats.performance(emptyList())
        assertEquals(0, empty.total)
        assertNull(empty.winRatePercent)
        assertEquals("", "")
    }

    @Test
    fun wilsonFixtureAndFilters() {
        val w = NumerologyStats.wilson(10, 20)!!
        assertEquals(0.2993, w.first, 0.005)
        assertEquals(0.7007, w.second, 0.005)
        assertEquals(0.0, NumerologyStats.wilson(0, 0)?.first ?: 0.0, 0.0)
        assertNull(NumerologyStats.wilson(0, 0))
        assertNull(NumerologyStats.wilson(5, 0))
        val zero = NumerologyStats.wilson(0, 10)!!
        assertEquals(0.0, zero.first, 1e-12)
        assertTrue(zero.second > 0.2 && zero.second < 0.35)
        val ci = NumerologyStats.meanCi(listOf(1.0, 2.0, 3.0, 4.0))!!
        assertEquals(2.5, ci.first, 1e-12)
        assertTrue(ci.second < 2.5 && ci.third > 2.5)
        assertNull(NumerologyStats.meanCi(emptyList()))

        val signals = listOf(
            sig("a", SignalOutcome.WIN, 1.0, direction = SignalDirection.BUY, engines = setOf(NumerologyEngine.FIBONACCI), recordKind = RecordKind.LIVE, confirmationTimeMs = 1_000, horizonBars = 8),
            sig("b", SignalOutcome.LOSS, -1.0, direction = SignalDirection.SELL, engines = setOf(NumerologyEngine.GOLDEN_RATIO), recordKind = RecordKind.HISTORICAL_BACKTEST, confirmationTimeMs = 2_000, horizonBars = 20),
            sig("c", SignalOutcome.WIN, 1.0, direction = SignalDirection.BUY, engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GOLDEN_RATIO), recordKind = RecordKind.HISTORICAL_BACKTEST, confirmationTimeMs = 3_000, horizonBars = 12),
        )
        assertEquals(2, NumerologyStats.performance(signals, filter = SignalFilter(engine = NumerologyEngine.FIBONACCI)).total)
        assertEquals(2, NumerologyStats.performance(signals, filter = SignalFilter(direction = SignalDirection.BUY)).total)
        assertEquals(1, NumerologyStats.performance(signals, filter = SignalFilter(direction = SignalDirection.SELL)).total)
        val lossesOnly = NumerologyStats.performance(signals, filter = SignalFilter(outcome = SignalOutcome.LOSS))
        assertEquals(1, lossesOnly.total)
        assertEquals(0, lossesOnly.wins)
        assertEquals(1, lossesOnly.losses)
        assertEquals(1, NumerologyStats.performance(signals, filter = SignalFilter(recordKind = RecordKind.LIVE)).total)
        assertEquals(2, NumerologyStats.performance(signals, filter = SignalFilter(fromMs = 2_000)).total)
        assertEquals(1, NumerologyStats.performance(signals, filter = SignalFilter(toMs = 1_000)).total)
        assertEquals(1, NumerologyStats.performance(signals, filter = SignalFilter(minHorizon = 20)).total)
        assertEquals(1, NumerologyStats.performance(signals, filter = SignalFilter(maxHorizon = 8)).total)
    }

    // ---- Calibration and forecast metrics ----

    @Test
    fun calibrationAndForecastMetricsUseImmutableRecords() {
        val pairs = List(8) { 0.9 to true } + List(2) { 0.9 to false }
        val report = NumerologyStats.calibration(pairs, bins = 5)
        assertEquals(10, report.sample)
        assertEquals(0.17, report.brierScore!!, 1e-12)
        assertEquals(0.1, report.expectedCalibrationError!!, 1e-12)
        val bin = report.bins.last()
        assertEquals(10, bin.count)
        assertEquals(0.9, bin.meanPredicted!!, 1e-12)
        assertEquals(0.8, bin.observedRate!!, 1e-12)
        assertEquals(5, report.bins.size)
        assertNull(NumerologyStats.calibration(emptyList()).brierScore)

        fun forecast(
            id: String,
            resolved: Boolean,
            interacted: Boolean?,
            bias: SignalDirection? = SignalDirection.BUY,
            reaction: SignalDirection? = null,
            p: Double? = 0.6,
            createdAt: Long = 1_000_000L,
            interactionAt: Long? = null,
            note: String = "",
        ) = NumerologyForecast(
            id = id,
            symbol = "TEST",
            timeframe = "M15",
            provider = "FIXTURE",
            createdAtMs = createdAt,
            dataCutoffMs = createdAt - barMs,
            barIndex = 10,
            zoneLow = 99.0,
            zoneHigh = 101.0,
            zoneCenter = 100.0,
            zoneScore = 60.0,
            engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GOLDEN_RATIO),
            directionBias = bias,
            intervalLow = 99.0,
            intervalHigh = 101.0,
            earliestInteractionMs = createdAt,
            latestInteractionMs = createdAt + 4 * barMs,
            interactionProbability = p,
            upReactionProbability = 0.5,
            downReactionProbability = 0.5,
            continuationProbability = null,
            uncertaintyAtr = 0.5,
            supportingSample = 10,
            formulaVersion = NumerologySpec.FORMULA_VERSION,
            parameterHash = "h",
            recordKind = RecordKind.HISTORICAL_BACKTEST,
            resolved = resolved,
            interacted = interacted,
            interactionTimeMs = interactionAt,
            reactionDirection = reaction,
            resolutionNote = note,
        )

        val forecasts = listOf(
            forecast("f1", true, true, SignalDirection.BUY, SignalDirection.BUY, interactionAt = 1_000_000L + 2 * barMs),
            forecast("f2", true, true, SignalDirection.SELL, SignalDirection.BUY, interactionAt = 1_000_000L + 3 * barMs),
            forecast("f3", true, false, SignalDirection.BUY, null, note = "expired without interaction"),
            forecast("f4", false, null),
        )
        val signals = listOf(
            sig("s1", SignalOutcome.WIN, 1.0, entry = 101.0, zoneCenter = 100.0),
            sig("s2", SignalOutcome.LOSS, -1.0, entry = 100.0, zoneCenter = 100.0),
            sig("s3", SignalOutcome.UNRESOLVED, null, entry = 102.0, zoneCenter = 100.0),
        )
        val fs = NumerologyStats.forecasts(forecasts, signals, barMs = barMs, atr = 2.0)
        assertEquals(4, fs.total)
        assertEquals(3, fs.resolved)
        assertEquals(2, fs.interacted)
        assertEquals(1, fs.missed)
        assertEquals(1, fs.missedExpired)
        assertEquals(200.0 / 3.0, fs.interactionRatePercent!!, 1e-9)
        assertEquals(2, fs.directionalTotal)
        assertEquals(1, fs.directionalCorrect)
        assertEquals(50.0, fs.directionalAccuracyPercent!!, 1e-9)
        // Brier over the three resolved forecasts with a calibrated probability.
        assertEquals((0.16 + 0.16 + 0.36) / 3.0, fs.brierScore!!, 1e-9)
        // Timing error: f1 at window centre (0), f2 one bar late (0.5 bars from centre of 4-bar window? centre=2 bars).
        val center = 2.0 * barMs
        val e1 = abs((1_000_000L + 2 * barMs) - (1_000_000L + center)) / barMs
        val e2 = abs((1_000_000L + 3 * barMs) - (1_000_000L + center)) / barMs
        assertEquals((e1 + e2) / 2.0, fs.averageTimingErrorBars!!, 1e-9)
        assertEquals(0.25, fs.averageProjectionErrorAtr!!, 1e-9)
        // Two closed signals, one non-profitable.
        assertEquals(50.0, fs.falsePositiveRatePercent!!, 1e-9)
        assertEquals(0, NumerologyStats.forecasts(emptyList()).total)
    }

    // ---- Validation helpers ----

    @Test
    fun walkForwardSeparatesInSampleAndOutOfSampleAndFlagsFragileResults() {
        val losing = List(4) { i -> sig("l$i", SignalOutcome.LOSS, -1.0, confirmationTimeMs = 700 + i * 100L, resolvedAtMs = 800 + i * 100L) }
        val winners = List(6) { i -> sig("w$i", SignalOutcome.WIN, 1.0, confirmationTimeMs = 100 + i * 100L, resolvedAtMs = 200 + i * 100L) }
        val fragile = NumerologyValidation.walkForward(winners + losing, minSamples = 2)!!
        assertEquals(6, fragile.inSample.total)
        assertEquals(4, fragile.outOfSample.total)
        assertEquals(700L, fragile.splitTimeMs)
        assertTrue(fragile.inSample.expectancyR!! > 0.0)
        assertFalse(fragile.robust)
        assertTrue(fragile.note.contains("provisional"))
        val losingFirst = List(4) { i -> sig("rl$i", SignalOutcome.LOSS, -1.0, confirmationTimeMs = 100 + i * 100L, resolvedAtMs = 200 + i * 100L) }
        val winningRun = List(8) { i -> sig("rw$i", SignalOutcome.WIN, 1.0, confirmationTimeMs = 500 + i * 100L, resolvedAtMs = 600 + i * 100L) }
        val robust = NumerologyValidation.walkForward(losingFirst + winningRun, minSamples = 2)!!
        assertTrue(robust.robust)
        assertEquals(5, robust.outOfSample.wins)
        assertEquals(0, robust.outOfSample.losses)
        assertTrue(robust.note.contains("holds up"))
        assertNull(NumerologyValidation.walkForward(winners.take(2), minSamples = 2))
    }

    @Test
    fun multipleTestingCorrectionsAndAblation() {
        val q = NumerologyValidation.benjaminiHochberg(listOf(0.01, 0.04, 0.03, 0.005))
        assertEquals(4, q.size)
        assertEquals(0.02, q[0], 1e-12)
        assertEquals(0.04, q[1], 1e-12)
        assertEquals(0.04, q[2], 1e-12)
        assertEquals(0.02, q[3], 1e-12)
        assertTrue(q.all { it in 0.0..1.0 })
        assertEquals(0.0025, NumerologyValidation.bonferroniAlpha(20), 1e-12)
        assertEquals(0.05, NumerologyValidation.bonferroniAlpha(0), 1e-12)
        assertTrue(NumerologyValidation.benjaminiHochberg(emptyList()).isEmpty())

        val convergence = ResonanceScoring.convergence(3)
        val zone = ResonanceZone(
            id = "z",
            low = 99.0,
            high = 101.0,
            center = 100.0,
            role = ZoneRole.SUPPORT,
            projections = emptyList(),
            engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GANN_SQUARE_OF_NINE, NumerologyEngine.GOLDEN_RATIO),
            score = ResonanceScoring.score(convergence, 0.6, 0.5, 0.8),
            convergence = convergence,
            reliability = 0.6,
            phaseAlignment = 0.5,
            stability = 0.8,
            firstSeenBar = 5,
        )
        val listed = NumerologyValidation.ablation(zone)
        assertEquals(3, listed.size)
        assertTrue(listed.zipWithNext().all { it.first.delta >= it.second.delta })
        assertTrue(listed.all { it.scoreWithout < zone.score && it.delta > 0.0 })
        assertNull(NumerologyValidation.ablate(zone, NumerologyEngine.LUCAS))
        assertEquals(2.0 / 3.0, NumerologyValidation.unconditionalUpRate(doubleArrayOf(1.0, -1.0, 2.0, 0.0))!!, 1e-12)
        assertNull(NumerologyValidation.unconditionalUpRate(doubleArrayOf(0.0, 0.0)))
    }

    @Test
    fun evidenceGateUsesResolvedRecordsOnly() {
        val cfg = DeepNumerologySettings(minSamplesForValidation = 30, minWinRateLowerBound = 0.5, minExpectancyR = 0.0).sanitized()
        val winners = List(35) { i -> sig("w$i", SignalOutcome.WIN, 1.0, confirmationTimeMs = 1_000L + i) }
        val pass = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, winners, cfg)
        assertTrue(pass.validated)
        assertEquals(35, pass.resolved)
        assertEquals(EngineReadiness.VALIDATED, pass.readiness)
        assertTrue(pass.wilsonLow!! > 0.5)
        assertEquals(1.0, pass.expectancyR!!, 1e-9)

        val mixed = List(15) { i -> sig("w$i", SignalOutcome.WIN, 1.0, confirmationTimeMs = 1_000L + i) } +
            List(20) { i -> sig("l$i", SignalOutcome.LOSS, -1.0, confirmationTimeMs = 2_000L + i) }
        val fail = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, mixed, cfg)
        assertFalse(fail.validated)
        assertTrue(fail.reason.contains("lower bound"))
        assertEquals(EngineReadiness.EXPERIMENTAL, fail.readiness)

        val tooFew = NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, winners.take(10), cfg)
        assertFalse(tooFew.validated)
        assertTrue(tooFew.reason.contains("needs 30"))

        val expiredOnly = List(40) { i -> sig("e$i", SignalOutcome.EXPIRED_PROFIT, 0.2, confirmationTimeMs = 1_000L + i) }
        assertFalse(NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, expiredOnly, cfg).validated)
        // Unresolved records never contribute.
        val unresolved = List(40) { i -> sig("u$i", SignalOutcome.UNRESOLVED, null, confirmationTimeMs = 1_000L + i) }
        assertEquals(0, NumerologyStats.evidenceGate(NumerologyEngine.FIBONACCI, unresolved, cfg).resolved)
        val gates = NumerologyStats.gates(winners, cfg)
        assertEquals(NumerologyEngine.inferenceEngines.size, gates.size)
        assertTrue(gates[NumerologyEngine.FIBONACCI]!!.validated)
        assertFalse(gates[NumerologyEngine.LUCAS]!!.validated)
    }

    // ---- Engine 19: symbolic regression ----

    private val limits = ExprLimits()

    private fun variable(i: Int) = NumExpr.Variable(i)
    private fun const(v: Double) = NumExpr.Const(v)

    @Test
    fun expressionEvaluationIsSafeAndSupportsLagRollingAndProtectedOps() {
        val features = arrayOf(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0), doubleArrayOf(2.0, 2.0, 2.0, 2.0, 2.0, 2.0))
        val added = SymbolicRegression.evaluate(NumExpr.Binary(BinaryOp.ADD, variable(0), const(2.0)), features, limits)
        assertTrue(added.contentEquals(doubleArrayOf(3.0, 4.0, 5.0, 6.0, 7.0, 8.0)))
        val divided = SymbolicRegression.evaluate(NumExpr.Binary(BinaryOp.DIV, variable(0), const(0.0)), features, limits)
        assertTrue(divided.all { it.isNaN() })
        assertTrue(SymbolicRegression.applyUnary(UnaryOp.SQRT, -1.0).isNaN())
        assertTrue(SymbolicRegression.applyUnary(UnaryOp.LOG, 0.0).isNaN())
        assertTrue(SymbolicRegression.applyUnary(UnaryOp.LOG, -2.0).isNaN())
        assertTrue(SymbolicRegression.applyUnary(UnaryOp.EXP, 100.0).isNaN())
        assertTrue(SymbolicRegression.applyUnary(UnaryOp.EXP, Double.POSITIVE_INFINITY).isNaN())
        assertTrue(SymbolicRegression.applyBinary(BinaryOp.DIV, 1.0, 0.0).isNaN())
        assertTrue(SymbolicRegression.applyBinary(BinaryOp.MOD, 1.0, 0.0).isNaN())
        assertEquals(1.5, SymbolicRegression.applyBinary(BinaryOp.MOD, 7.5, 2.0), 1e-12)
        assertEquals(4.0, SymbolicRegression.applyUnary(UnaryOp.SQRT, 16.0), 1e-12)
        assertEquals(0.0, SymbolicRegression.applyUnary(UnaryOp.SIN, 0.0), 1e-12)
        val lagged = SymbolicRegression.evaluate(NumExpr.Lag(2, variable(0)), features, limits)
        assertTrue(lagged[0].isNaN() && lagged[1].isNaN())
        assertEquals(1.0, lagged[2], 1e-12)
        assertEquals(4.0, lagged[5], 1e-12)
        val mean = SymbolicRegression.evaluate(NumExpr.Rolling(RollingStat.MEAN, 3, variable(0)), features, limits)
        assertTrue(mean[0].isNaN() && mean[1].isNaN())
        assertEquals(2.0, mean[2], 1e-12)
        assertEquals(5.0, mean[5], 1e-12)
        val std = SymbolicRegression.evaluate(NumExpr.Rolling(RollingStat.STD, 2, variable(0)), features, limits)
        assertEquals(0.5, std[1], 1e-12)
        val max = SymbolicRegression.evaluate(NumExpr.Rolling(RollingStat.MAX, 2, variable(0)), features, limits)
        assertEquals(2.0, max[1], 1e-12)
        val min = SymbolicRegression.evaluate(NumExpr.Rolling(RollingStat.MIN, 2, variable(0)), features, limits)
        assertEquals(1.0, min[1], 1e-12)
        // Evaluating an invalid variable or over-long lag yields NaN instead of throwing.
        assertTrue(SymbolicRegression.evaluate(variable(9), features, limits).all { it.isNaN() })
        assertTrue(SymbolicRegression.evaluate(NumExpr.Lag(500, variable(0)), features, limits).all { it.isNaN() })
    }

    @Test
    fun simplifyCanonicalDescribeAndLimits() {
        assertEquals(variable(0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.ADD, variable(0), const(0.0))))
        assertEquals(variable(0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.MUL, variable(0), const(1.0))))
        assertEquals(const(0.0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.SUB, variable(0), variable(0))))
        assertEquals(const(0.0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.MUL, const(0.0), variable(1))))
        assertEquals(const(5.0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.ADD, const(2.0), const(3.0))))
        assertEquals(variable(0), SymbolicRegression.simplify(NumExpr.Binary(BinaryOp.DIV, variable(0), const(1.0))))
        assertEquals(const(9.0), SymbolicRegression.simplify(NumExpr.Unary(UnaryOp.SQRT, const(81.0))))
        assertEquals(const(0.0), SymbolicRegression.simplify(NumExpr.Lag(3, const(0.0))))
        assertEquals(const(0.0), SymbolicRegression.simplify(NumExpr.Rolling(RollingStat.MEAN, 4, const(0.0))))
        val treeA = NumExpr.Binary(BinaryOp.ADD, variable(0), variable(1))
        val treeB = NumExpr.Binary(BinaryOp.ADD, variable(0), variable(1))
        assertEquals(treeA, treeB)
        assertEquals(SymbolicRegression.canonical(treeA), SymbolicRegression.canonical(treeB))
        assertNotEquals(SymbolicRegression.canonical(treeA), SymbolicRegression.canonical(NumExpr.Binary(BinaryOp.ADD, variable(1), variable(0))))
        assertEquals("(close + 0.5)", SymbolicRegression.describe(NumExpr.Binary(BinaryOp.ADD, variable(0), const(0.5)), listOf("close")))
        assertEquals("mean5(close)", SymbolicRegression.describe(NumExpr.Rolling(RollingStat.MEAN, 5, variable(0)), listOf("close")))
        // Limits.
        assertFalse(SymbolicRegression.isValid(variable(6), limits))
        assertFalse(SymbolicRegression.isValid(NumExpr.Lag(33, variable(0)), limits))
        assertFalse(SymbolicRegression.isValid(NumExpr.Rolling(RollingStat.MEAN, 40, variable(0)), limits))
        var deep: NumExpr = variable(0)
        repeat(12) { deep = NumExpr.Unary(UnaryOp.SIN, deep) }
        assertFalse(SymbolicRegression.isValid(deep, limits))
        var big: NumExpr = variable(0)
        repeat(20) { big = NumExpr.Binary(BinaryOp.ADD, big, variable(1)) }
        assertFalse(SymbolicRegression.isValid(big, limits))
        val clamped = SymbolicRegression.sanitize(NumExpr.Lag(999, variable(9)), limits)!!
        assertEquals(32, (clamped as NumExpr.Lag).periods)
        assertEquals(5, (clamped.arg as NumExpr.Variable).index)
        assertNull(SymbolicRegression.sanitize(deep, limits))
        assertNull(SymbolicRegression.sanitize(big, limits))
        assertEquals(1, SymbolicRegression.subtreePaths(variable(0)).size)
        assertEquals(3, SymbolicRegression.subtreePaths(treeA).size)
        assertEquals(variable(1), SymbolicRegression.subtreeAt(treeA, listOf(1)))
        assertEquals(variable(0), SymbolicRegression.replaceAt(treeA, listOf(1), variable(0))?.let { (it as NumExpr.Binary).right })
        assertNull(SymbolicRegression.subtreeAt(treeA, listOf(2)))
    }

    @Test
    fun randomGenerationMutationAndCombinationStayInsideLimits() {
        val rng = Random(7)
        repeat(40) {
            val tree = SymbolicRegression.randomTree(rng, limits, maxDepth = 3)
            assertTrue(SymbolicRegression.isValid(tree, limits))
            val mutated = SymbolicRegression.mutate(tree, rng, limits)
            assertTrue(SymbolicRegression.isValid(mutated, limits))
            val other = SymbolicRegression.randomTree(rng, limits, maxDepth = 2)
            val combined = SymbolicRegression.combine(tree, other, rng, limits)
            assertTrue(SymbolicRegression.isValid(combined, limits))
        }
        val a = SymbolicRegression.randomTree(Random(3), limits, 3)
        val b = SymbolicRegression.randomTree(Random(3), limits, 3)
        assertEquals(SymbolicRegression.canonical(a), SymbolicRegression.canonical(b))
        val direct = NumExpr.Binary(BinaryOp.DIV, variable(0), NumExpr.Binary(BinaryOp.SUB, variable(1), variable(1)))
        assertNotNull(SymbolicRegression.sanitize(SymbolicRegression.simplify(direct), limits))
    }

    // ---- Engine 20: numerical evolution ----

    private fun dataset(shakeHoldout: Boolean = false): RegressionDataset {
        val n = 260
        val period = 12.0
        val f0 = DoubleArray(n) { i -> sin(2.0 * PI * i / period) }
        val f1 = DoubleArray(n) { i -> cos(2.0 * PI * i / period) }
        val rng = Random(99)
        val f2 = DoubleArray(n) { rng.nextDouble(-1.0, 1.0) }
        val target = DoubleArray(n) { i -> 0.8 * f0[i] + 0.05 * f2[i] }
        if (shakeHoldout) {
            for (i in 200 until n) {
                f0[i] = 500.0
                target[i] = 999.0
            }
        }
        return RegressionDataset(
            features = arrayOf(f0, f1, f2),
            target = target,
            validFrom = 20,
            validationFrom = 150,
            holdoutFrom = 200,
            purgeBars = 1,
        )
    }

    @Test
    fun evolutionIsDeterministicBoundedAndLeavesHoldoutUntouched() {
        val data = dataset()
        val budget = EvolutionBudget(maxPopulation = 14, maxGenerations = 3, maxEvaluations = 60, maxTimeMs = 20_000, seed = 42L)
        val first = NumericalEvolution.run(data, ExprLimits(featureCount = 3), budget)
        val second = NumericalEvolution.run(data, ExprLimits(featureCount = 3), budget)
        assertNotNull(first.champion)
        val champion = first.champion!!
        assertTrue(champion.valid)
        assertTrue("champion score ${champion.validationScore}", champion.validationScore > 0.0)
        assertTrue(champion.trainScore > 0.0)
        assertTrue(first.evaluations <= budget.maxEvaluations)
        assertTrue(first.generations <= budget.maxGenerations + 1)
        assertTrue(first.candidates.size <= first.evaluations)
        assertEquals(first.candidates.map { it.canonical }.size, first.candidates.map { it.canonical }.toSet().size)
        assertEquals(champion.canonical, second.champion!!.canonical)
        assertEquals(first.evaluations, second.evaluations)
        assertEquals(first.records.map { it.formula to it.reason }, second.records.map { it.formula to it.reason })
        assertEquals(first.datasetHash, second.datasetHash)
        assertTrue(first.records.any { it.accepted })
        assertTrue(first.records.any { !it.accepted })
        assertTrue(first.records.all { it.datasetHash == first.datasetHash && it.seed == budget.seed && it.reason.isNotBlank() })
        assertTrue(first.candidates.any { it.parents.isNotEmpty() })
        assertTrue(first.candidates.any { it.origin == "mutation" || it.origin == "crossover" })
        assertTrue(first.stoppedBy.isNotBlank())

        // Every candidate selection depends on train + validation only. Replacing the
        // holdout must not change the champion, its scores, the candidate list or the evaluations.
        val shaken = dataset(shakeHoldout = true)
        val forged = NumericalEvolution.run(shaken, ExprLimits(featureCount = 3), budget)
        assertNotEquals(data.hash(), shaken.hash())
        assertEquals(champion.canonical, forged.champion!!.canonical)
        assertEquals(champion.trainScore, forged.champion!!.trainScore, 0.0)
        assertEquals(champion.validationScore, forged.champion!!.validationScore, 0.0)
        assertEquals(first.evaluations, forged.evaluations)
        assertEquals(first.candidates.map { it.canonical to it.validationScore }, forged.candidates.map { it.canonical to it.validationScore })

        // The holdout is read only by the explicit final evaluation.
        val goodHoldout = NumericalEvolution.evaluateHoldout(champion, data, ExprLimits(featureCount = 3), budget.complexityPenalty)
        val badHoldout = NumericalEvolution.evaluateHoldout(forged.champion!!, shaken, ExprLimits(featureCount = 3), budget.complexityPenalty)
        assertTrue(goodHoldout.usable)
        assertTrue(goodHoldout.rSquared > 0.0)
        assertTrue(badHoldout.rSquared < 0.0)
    }

    @Test
    fun evolutionHonoursTinyBudgetsAndChampionChallengerMargin() {
        val data = dataset()
        val tiny = EvolutionBudget(maxPopulation = 4, maxGenerations = 8, maxEvaluations = 6, maxTimeMs = 20_000, seed = 5L)
        val result = NumericalEvolution.run(data, ExprLimits(featureCount = 3), tiny)
        assertTrue(result.evaluations <= 6)
        assertTrue(result.evaluations >= 1)
        assertTrue(result.stoppedBy == "max_generations" || result.stoppedBy == "stagnation" || result.stoppedBy == "max_evaluations" || result.stoppedBy == "time_budget")
        val again = NumericalEvolution.run(data, ExprLimits(featureCount = 3), tiny)
        assertEquals(result.evaluations, again.evaluations)
        assertEquals(result.champion?.canonical, again.champion?.canonical)

        val strong = EvolutionCandidate(
            id = "prev",
            generation = 0,
            expr = variable(0),
            canonical = SymbolicRegression.canonical(variable(0)),
            nodes = 1,
            trainScore = 0.99,
            validationScore = 0.99,
            directionHit = 0.9,
            coverage = 1.0,
            valid = true,
            origin = "seed",
            parents = emptyList(),
        )
        val keep = NumericalEvolution.run(data, ExprLimits(featureCount = 3), EvolutionBudget(maxEvaluations = 12, maxGenerations = 1, seed = 9L), previousChampion = strong)
        assertEquals("prev", keep.champion!!.id)
        assertFalse(keep.championChanged)
        assertTrue(keep.records.any { it.reason == NumericalEvolution.REJECT_CHAMPION || it.reason == NumericalEvolution.REJECT_BASELINE || it.reason == NumericalEvolution.ACCEPT_CHAMPION })
        assertTrue(keep.records.any { it.formula == strong.canonical && it.accepted })
    }

    @Test
    fun regressionDatasetBuildsCausalTargetsAndStableHash() {
        val closes = DoubleArray(100) { 100.0 + it }
        val features = listOf(DoubleArray(100) { 1.0 }, DoubleArray(100) { it.toDouble() })
        val ds = RegressionDataset.nextReturn(features, closes, warmup = 10)
        assertEquals(100, ds.size)
        assertEquals(10, ds.validFrom)
        assertTrue(ds.validationFrom > ds.validFrom)
        assertTrue(ds.holdoutFrom > ds.validationFrom)
        assertEquals(closes[11] / closes[10] - 1.0, ds.target[10], 1e-12)
        assertTrue(ds.target[99].isNaN())
        assertEquals(ds.hash(), RegressionDataset.nextReturn(features, closes, warmup = 10).hash())
        val score = SymbolicRegression.score(variable(1), ds, 10, 50, ExprLimits(featureCount = 2), 0.0)
        assertTrue(score.usable)
        assertTrue(score.rSquared.isFinite())
        val invalid = SymbolicRegression.score(variable(5), ds, 10, 50, ExprLimits(featureCount = 2), 0.0)
        assertFalse(invalid.usable)
        val emptyRange = SymbolicRegression.score(variable(0), ds, 50, 50, ExprLimits(featureCount = 2), 0.0)
        assertFalse(emptyRange.usable)
    }

    // ---- Random control integration with the engine ----

    @Test
    fun randomControlIsReproducibleAndBounded() {
        val barMsLocal = 15 * 60_000L
        val base = Instant.parse("2026-03-02T00:00:00Z").toEpochMilli()
        val candles = List(500) { i ->
            val center = 100.0 + 4.0 * sin(2.0 * PI * i / 40.0)
            val open = 100.0 + 4.0 * sin(2.0 * PI * (i - 1) / 40.0)
            Candle(base + i * barMsLocal, open, maxOf(open, center) + 0.3, minOf(open, center) - 0.3, center, 1.0)
        }
        val cfg = DeepNumerologySettings(minResonanceScore = 0.0, horizonBars = 12, swingLookback = 4, maxAnchors = 6, contextStride = 16).sanitized()
        val analysis = DeepNumerologyEngine.analyse("TEST", "M15", "FIXTURE", candles, barMsLocal, cfg)
        assertTrue(analysis.forecasts.isNotEmpty())
        val a = NumerologyValidation.randomControl(candles, analysis.forecasts, barMsLocal, atr = 1.2, seed = 77L, trials = 20)
        assertNotNull(a)
        val b = NumerologyValidation.randomControl(candles, analysis.forecasts, barMsLocal, atr = 1.2, seed = 77L, trials = 20)
        assertEquals(a!!.pValue, b!!.pValue, 0.0)
        assertEquals(a.actualInteractions, b.actualInteractions)
        assertTrue(a.pValue > 0.0 && a.pValue <= 1.0)
        assertTrue(a.randomRateMean in 0.0..1.0)
        assertTrue(a.matchedZoneHalfWidthAtr >= 0.0)
        assertTrue(a.matchedHorizonBars >= 1)
        assertTrue(a.note.contains("seed 77"))
        assertNull(NumerologyValidation.randomControl(emptyList(), analysis.forecasts, barMsLocal, 1.2))
        assertNull(NumerologyValidation.randomControl(candles, emptyList(), barMsLocal, 1.2))
        assertNull(NumerologyValidation.randomControl(candles, analysis.forecasts, 0L, 1.2))
    }
}
