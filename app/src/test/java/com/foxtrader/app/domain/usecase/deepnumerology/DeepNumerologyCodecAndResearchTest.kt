package com.foxtrader.app.domain.usecase.deepnumerology

import com.foxtrader.app.domain.model.Candle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class DeepNumerologyCodecAndResearchTest {

    private fun signal(id: String = "s|1", outcome: SignalOutcome = SignalOutcome.WIN): NumerologySignal =
        NumerologySignal(
            id = id,
            symbol = "XAU|USD/€",
            timeframe = "M15",
            provider = "FIX|TURE",
            direction = SignalDirection.BUY,
            zoneId = "z1",
            barOpenTimeMs = 1_000_000L,
            confirmationTimeMs = 1_100_000L,
            dataCutoffMs = 1_000_000L,
            anchorTimeUtcMs = 500_000L,
            zoneLow = 100.0,
            zoneHigh = 101.0,
            zoneCenter = 100.5,
            zoneScore = 61.5,
            engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.GOLDEN_RATIO, NumerologyEngine.NUMERICAL_SYMMETRY),
            entry = 101.0,
            stop = 99.5,
            target = 102.5,
            horizonBars = 12,
            expiryTimeMs = 1_100_000L + 12 * 900_000L,
            spread = 0.25,
            commission = 3.5,
            phaseAtCreation = NumerologyPhase.INTERACTION,
            validatedAtCreation = true,
            formulaVersion = NumerologySpec.FORMULA_VERSION,
            parameterHash = "abc123",
            forecastId = "fs|1",
            featureSnapshot = mapOf("zoneScore" to 61.5, "engines" to 3.0, "weird key=&|" to 1.25),
            recordKind = RecordKind.LIVE,
            dataQuality = "gaps=0",
            outcome = outcome,
            phase = NumerologyPhase.RESOLVED,
            resolvedAtMs = 1_300_000L,
            exitPrice = 102.5,
            rGross = 1.0,
            rNet = 0.94,
        )

    private fun forecast(): NumerologyForecast = NumerologyForecast(
        id = "fs|1",
        symbol = "XAU|USD/€",
        timeframe = "M15",
        provider = "FIX|TURE",
        createdAtMs = 1_100_000L,
        dataCutoffMs = 1_000_000L,
        barIndex = 480,
        zoneLow = 100.0,
        zoneHigh = 101.0,
        zoneCenter = 100.5,
        zoneScore = 61.5,
        engines = setOf(NumerologyEngine.FIBONACCI, NumerologyEngine.PRIMES),
        directionBias = SignalDirection.BUY,
        intervalLow = 99.0,
        intervalHigh = 102.5,
        earliestInteractionMs = 1_100_000L,
        latestInteractionMs = 1_500_000L,
        interactionProbability = 0.6,
        upReactionProbability = 0.55,
        downReactionProbability = 0.3,
        continuationProbability = 0.4,
        uncertaintyAtr = 1.2,
        supportingSample = 30,
        formulaVersion = NumerologySpec.FORMULA_VERSION,
        parameterHash = "abc123",
        recordKind = RecordKind.HISTORICAL_BACKTEST,
        resolved = true,
        interacted = true,
        interactionTimeMs = 1_190_000L,
        reactionDirection = SignalDirection.SELL,
        resolutionNote = "interacted down | note",
    )

    @Test
    fun signalAndForecastRoundTripKeepSpecialCharactersAndNulls() {
        val s = signal()
        val back = DeepNumerologyCodec.decodeSignal(DeepNumerologyCodec.encodeSignal(s))
        assertEquals(s, back)
        val open = signal(id = "s|2").copy(
            outcome = SignalOutcome.UNRESOLVED,
            phase = NumerologyPhase.WATCHING,
            resolvedAtMs = null,
            exitPrice = null,
            rGross = null,
            rNet = null,
            featureSnapshot = emptyMap(),
        )
        assertEquals(open, DeepNumerologyCodec.decodeSignal(DeepNumerologyCodec.encodeSignal(open)))
        val f = forecast()
        assertEquals(f, DeepNumerologyCodec.decodeForecast(DeepNumerologyCodec.encodeForecast(f)))
        val unresolvedForecast = f.copy(
            id = "fs|2",
            directionBias = null,
            interactionProbability = null,
            upReactionProbability = null,
            downReactionProbability = null,
            continuationProbability = null,
            resolved = false,
            interacted = null,
            interactionTimeMs = null,
            reactionDirection = null,
            resolutionNote = "",
        )
        assertEquals(unresolvedForecast, DeepNumerologyCodec.decodeForecast(DeepNumerologyCodec.encodeForecast(unresolvedForecast)))
    }

    @Test
    fun archiveRoundTripIsOrderedAndToleratesDamage() {
        val archive = DeepNumerologyArchive(
            signals = listOf(signal("s|3").copy(confirmationTimeMs = 300L, barOpenTimeMs = 200L), signal("s|1").copy(confirmationTimeMs = 100L, barOpenTimeMs = 50L)),
            forecasts = listOf(forecast().copy(id = "f|late", createdAtMs = 500L), forecast().copy(id = "f|early", createdAtMs = 200L)),
        )
        val text = DeepNumerologyCodec.encodeArchive(archive)
        val back = DeepNumerologyCodec.decodeArchive(text)
        assertEquals(archive.signals.sortedBy { it.confirmationTimeMs }, back.signals)
        assertEquals(archive.forecasts.sortedBy { it.createdAtMs }, back.forecasts)
        val damaged = text.replaceFirst("S|s%7C1", "S|BROKEN|line") + "\nS|not|enough\nF|xx\ngarbage\n"
        val tolerant = DeepNumerologyCodec.decodeArchive(damaged)
        assertEquals(1, tolerant.signals.size)
        assertEquals(2, tolerant.forecasts.size)
        assertEquals(DeepNumerologyArchive(), DeepNumerologyCodec.decodeArchive(""))
        assertEquals(DeepNumerologyArchive(), DeepNumerologyCodec.decodeArchive("WRONG\nS|1"))
        assertNull(DeepNumerologyCodec.decodeSignal("S|1|2"))
        assertNull(DeepNumerologyCodec.decodeForecast("F|oops"))
    }

    @Test
    fun settingsRoundTripAndGarbageFallsBackToSafeDefaults() {
        val custom = DeepNumerologySettings(
            enabled = true,
            displayMode = NumerologyDisplayMode.DEEP_X_RAY,
            horizonBars = 20,
            targetR = 1.5,
            stopBufferAtr = 0.25,
            zoneToleranceAtr = 0.5,
            minResonanceScore = 55.0,
            swingLookback = 6,
            maxAnchors = 4,
            researchEnabled = true,
            budget = ResearchBudget(maxPopulation = 12, maxGenerations = 4, maxEvaluations = 60, maxTimeMs = 500, maxDatasetBars = 200, maxRunsPerSession = 2, seed = 7L),
            enabledEngines = setOf(NumerologyEngine.PRIMES, NumerologyEngine.SYMBOLIC_REGRESSION),
            tickSize = 0.01,
            spread = 0.2,
            commission = 1.5,
        )
        val back = DeepNumerologyCodec.decodeSettings(DeepNumerologyCodec.encodeSettings(custom))
        assertEquals(custom.sanitized(), back)
        assertEquals(DeepNumerologySettings(), DeepNumerologyCodec.decodeSettings(null))
        assertEquals(DeepNumerologySettings(), DeepNumerologyCodec.decodeSettings("garbage|no|header"))
        assertEquals(DeepNumerologySettings(), DeepNumerologyCodec.decodeSettings("S1|true|BADMODE"))
        // Out-of-range stored values are repaired, never trusted.
        val repaired = DeepNumerologyCodec.decodeSettings("S1|true|SMART|true|true|true|99999|99.0|9.0|9.0|999.0|1|1|true|1|-5.0|-9.0|1|nan|-1.0|-1.0|9999|999|99999|999999|999999|99|-5|NOT_AN_ENGINE|")
        assertFalse(repaired.researchEnabled)
        assertTrue(repaired.enabledEngines.isNotEmpty())
        assertTrue(repaired.enabledEngines.none { it.isResearch })
        assertTrue(repaired.parameterHash().isNotBlank())
    }

    @Test
    fun researchReportRoundTripKeepsRegistryAndDropsParsedGene() {
        val record = ExperimentRecord(
            id = "e1", formula = "add(x0, x1)", generation = 1, seed = 11L, datasetHash = "hash1",
            trainScore = 0.012, validationScore = 0.008, baselineScore = 0.0, accepted = true,
            reason = "beat | baseline", evaluatedAtMs = 42L,
        )
        val report = ResearchReport(
            datasetHash = "hash1", seed = 11L, gene = NumExpr.Const(1.0), formula = "1", trainScore = 0.01,
            validationScore = 0.008, holdoutScore = 0.004, holdoutEvaluated = true, baselineScore = 0.0,
            promoted = true, evaluations = 10, generations = 2, stoppedBy = "evaluations", records = listOf(record),
            note = "Research only — never used for live signals.",
        )
        val back = DeepNumerologyCodec.decodeResearch(DeepNumerologyCodec.encodeResearch(report))!!
        assertEquals(report.datasetHash, back.datasetHash)
        assertEquals(report.seed, back.seed)
        assertEquals(report.formula, back.formula)
        assertEquals(report.trainScore, back.trainScore, 0.0)
        assertEquals(report.validationScore, back.validationScore, 0.0)
        assertEquals(report.holdoutScore, back.holdoutScore)
        assertTrue(back.holdoutEvaluated)
        assertTrue(back.promoted)
        assertEquals(report.evaluations, back.evaluations)
        assertEquals(report.generations, back.generations)
        assertEquals(report.stoppedBy, back.stoppedBy)
        assertEquals(report.note, back.note)
        assertEquals(report.records, back.records)
        assertNull(back.gene)
        assertNull(DeepNumerologyCodec.decodeResearch(""))
        assertNull(DeepNumerologyCodec.decodeResearch("bad"))
    }

    private fun candleSeries(n: Int, period: Double): List<Candle> {
        val start = 1_700_000_000_000L
        var price = 100.0
        val rnd = java.util.Random(5)
        return List(n) { i ->
            val drift = 0.0004 * sin(2.0 * PI * i / period) + 0.0002 * sin(2.0 * PI * i / 20.0) + (rnd.nextDouble() - 0.5) * 0.0006
            val open = price
            price *= (1.0 + drift)
            val high = maxOf(open, price) * (1.0 + 0.0004 + rnd.nextDouble() * 0.0006)
            val low = minOf(open, price) * (1.0 - 0.0004 - rnd.nextDouble() * 0.0006)
            Candle(start + i * 900_000L, open, high, low, price, 1000.0 + rnd.nextDouble() * 500.0)
        }
    }

    @Test
    fun researchIsDeterministicBoundedAndNeverMarksItselfAsSignalEvidence() {
        val candles = candleSeries(300, period = 44.0)
        val cfg = DeepNumerologySettings(researchEnabled = true).copy(
            budget = ResearchBudget(maxPopulation = 12, maxGenerations = 4, maxEvaluations = 80, maxTimeMs = 1_200, maxDatasetBars = 300, maxRunsPerSession = 2, seed = 99L),
        )
        val first = NumerologyResearch.run(candles, cfg)
        val second = NumerologyResearch.run(candles, cfg)
        assertTrue(first.datasetHash.isNotBlank())
        assertEquals(first.datasetHash, second.datasetHash)
        assertEquals(first.seed, 99L)
        assertEquals(first.formula, second.formula)
        assertEquals(first.validationScore, second.validationScore, 0.0)
        assertEquals(first.trainScore, second.trainScore, 0.0)
        assertEquals(first.holdoutScore, second.holdoutScore)
        assertEquals(first.evaluations, second.evaluations)
        assertEquals(first.stoppedBy, second.stoppedBy)
        assertEquals(first.records.size, second.records.size)
        assertTrue(first.evaluations <= 80)
        assertEquals(first.evaluations, first.records.size)
        assertTrue(first.note.contains("Research only"))
        assertTrue(first.records.all { it.datasetHash == first.datasetHash })
        // Research settings alone never enable the research engines in the indicator.
        val analysis = DeepNumerologyEngine.analyse("T", "M15", "FIXTURE", candles, 900_000L, cfg.copy(enabledEngines = NumerologyEngine.entries.toSet()))
        val research = analysis.contributions.filter { it.engine.isResearch }
        assertEquals(2, research.size)
        assertTrue(research.none { it.readiness == EngineReadiness.VALIDATED })
        assertTrue(research.all { it.readiness == EngineReadiness.DISABLED || it.readiness == EngineReadiness.EXPERIMENTAL })
        assertEquals(20, analysis.contributions.size)
        assertTrue(analysis.zones.none { z -> z.engines.any { it.isResearch } })
        assertTrue(analysis.watches.none { w -> w.engines.any { it.isResearch } })
        assertFalse(analysis.signals.any { s -> s.engines.any { it.isResearch } })
    }

    @Test
    fun researchNeedsEnoughBarsAndReportsWhyItStopped() {
        val report = NumerologyResearch.run(candleSeries(60, period = 30.0), DeepNumerologySettings(researchEnabled = true))
        assertEquals("insufficient_data", report.stoppedBy)
        assertTrue(report.note.contains("at least"))
        assertTrue(report.records.isEmpty())
        assertNotNull(report.datasetHash)
    }
}
