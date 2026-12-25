package com.foxtrader.app.domain.usecase.deepnumerology

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Text codec for Deep Numerology records. One record per line, fields separated
 * by '|', user text percent-encoded. Decoding is tolerant: a damaged line is
 * skipped and never corrupts the remaining archive.
 */
object DeepNumerologyCodec {
    private const val ARCHIVE_HEADER = "DN1"
    private const val RESEARCH_HEADER = "R1"
    private const val SETTINGS_HEADER = "S1"

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
    private fun dec(v: String): String = URLDecoder.decode(v, "UTF-8")

    // ---- Signals ----

    fun encodeSignal(s: NumerologySignal): String = listOf(
        "S",
        enc(s.id), enc(s.symbol), enc(s.timeframe), enc(s.provider), s.direction.name, enc(s.zoneId),
        s.barOpenTimeMs.toString(), s.confirmationTimeMs.toString(), s.dataCutoffMs.toString(), s.anchorTimeUtcMs.toString(),
        s.zoneLow.toString(), s.zoneHigh.toString(), s.zoneCenter.toString(), s.zoneScore.toString(),
        s.engines.joinToString(",") { it.name },
        s.entry.toString(), s.stop.toString(), s.target.toString(), s.horizonBars.toString(), s.expiryTimeMs.toString(),
        s.spread.toString(), s.commission.toString(), s.phaseAtCreation.name, s.validatedAtCreation.toString(),
        enc(s.formulaVersion), enc(s.parameterHash), enc(s.forecastId),
        s.outcome.name, s.phase.name, s.resolvedAtMs?.toString().orEmpty(), s.exitPrice?.toString().orEmpty(),
        s.rGross?.toString().orEmpty(), s.rNet?.toString().orEmpty(), enc(s.recordKind.name), enc(s.dataQuality),
        encodeMap(s.featureSnapshot), s.discoveryTimeMs.toString(), s.slippage.toString(),
    ).joinToString("|")

    fun decodeSignal(line: String): NumerologySignal? = runCatching {
        val p = line.split("|")
        if (p.size < 36 || p[0] != "S") return null
        var i = 1
        fun next(): String = p[i++]
        val id = dec(next())
        val symbol = dec(next())
        val timeframe = dec(next())
        val provider = dec(next())
        val direction = SignalDirection.valueOf(next())
        val zoneId = dec(next())
        val barOpen = next().toLong()
        val confirmation = next().toLong()
        val cutoff = next().toLong()
        val anchor = next().toLong()
        val zoneLow = next().toDouble()
        val zoneHigh = next().toDouble()
        val zoneCenter = next().toDouble()
        val zoneScore = next().toDouble()
        val engines = next().split(",").filter { it.isNotBlank() }.map { NumerologyEngine.valueOf(it) }.toSet()
        val entry = next().toDouble()
        val stop = next().toDouble()
        val target = next().toDouble()
        val horizon = next().toInt()
        val expiry = next().toLong()
        val spread = next().toDouble()
        val commission = next().toDouble()
        val phaseAtCreation = NumerologyPhase.valueOf(next())
        val validatedAtCreation = next().toBoolean()
        val formulaVersion = dec(next())
        val hash = dec(next())
        val forecastId = dec(next())
        val outcome = SignalOutcome.valueOf(next())
        val phase = NumerologyPhase.valueOf(next())
        val resolvedAt = next().toLongOrNull()
        val exit = next().toDoubleOrNull()
        val rGross = next().toDoubleOrNull()
        val rNet = next().toDoubleOrNull()
        val recordKind = RecordKind.valueOf(dec(next()))
        val quality = dec(next())
        val features = decodeMap(next())
        val discoveryTimeMs = if (i < p.size) next().toLongOrNull() ?: 0L else 0L
        val slippage = if (i < p.size) next().toDoubleOrNull() ?: 0.0 else 0.0
        NumerologySignal(
            id = id,
            symbol = symbol,
            timeframe = timeframe,
            provider = provider,
            direction = direction,
            zoneId = zoneId,
            barOpenTimeMs = barOpen,
            confirmationTimeMs = confirmation,
            dataCutoffMs = cutoff,
            anchorTimeUtcMs = anchor,
            zoneLow = zoneLow,
            zoneHigh = zoneHigh,
            zoneCenter = zoneCenter,
            zoneScore = zoneScore,
            engines = engines,
            entry = entry,
            stop = stop,
            target = target,
            horizonBars = horizon,
            expiryTimeMs = expiry,
            spread = spread,
            commission = commission,
            phaseAtCreation = phaseAtCreation,
            validatedAtCreation = validatedAtCreation,
            formulaVersion = formulaVersion,
            parameterHash = hash,
            forecastId = forecastId,
            featureSnapshot = features,
            recordKind = recordKind,
            dataQuality = quality,
            outcome = outcome,
            phase = phase,
            resolvedAtMs = resolvedAt,
            exitPrice = exit,
            rGross = rGross,
            rNet = rNet,
            discoveryTimeMs = discoveryTimeMs,
            slippage = slippage,
        )
    }.getOrNull()

    // ---- Forecasts ----

    fun encodeForecast(f: NumerologyForecast): String = listOf(
        "F",
        enc(f.id), enc(f.symbol), enc(f.timeframe), enc(f.provider),
        f.createdAtMs.toString(), f.dataCutoffMs.toString(), f.barIndex.toString(),
        f.zoneLow.toString(), f.zoneHigh.toString(), f.zoneCenter.toString(), f.zoneScore.toString(),
        f.engines.joinToString(",") { it.name }, f.directionBias?.name.orEmpty(),
        f.intervalLow.toString(), f.intervalHigh.toString(), f.earliestInteractionMs.toString(), f.latestInteractionMs.toString(),
        f.interactionProbability?.toString().orEmpty(), f.upReactionProbability?.toString().orEmpty(),
        f.downReactionProbability?.toString().orEmpty(), f.continuationProbability?.toString().orEmpty(),
        f.uncertaintyAtr.toString(), f.supportingSample.toString(),
        enc(f.formulaVersion), enc(f.parameterHash), f.recordKind.name,
        f.resolved.toString(), f.interacted?.toString().orEmpty(), f.interactionTimeMs?.toString().orEmpty(),
        f.reactionDirection?.name.orEmpty(), enc(f.resolutionNote),
    ).joinToString("|")

    fun decodeForecast(line: String): NumerologyForecast? = runCatching {
        val p = line.split("|")
        if (p.size < 31 || p[0] != "F") return null
        var i = 1
        fun next(): String = p[i++]
        NumerologyForecast(
            id = dec(next()),
            symbol = dec(next()),
            timeframe = dec(next()),
            provider = dec(next()),
            createdAtMs = next().toLong(),
            dataCutoffMs = next().toLong(),
            barIndex = next().toInt(),
            zoneLow = next().toDouble(),
            zoneHigh = next().toDouble(),
            zoneCenter = next().toDouble(),
            zoneScore = next().toDouble(),
            engines = next().split(",").filter { it.isNotBlank() }.map { NumerologyEngine.valueOf(it) }.toSet(),
            directionBias = next().takeIf { it.isNotBlank() }?.let { SignalDirection.valueOf(it) },
            intervalLow = next().toDouble(),
            intervalHigh = next().toDouble(),
            earliestInteractionMs = next().toLong(),
            latestInteractionMs = next().toLong(),
            interactionProbability = next().toDoubleOrNull(),
            upReactionProbability = next().toDoubleOrNull(),
            downReactionProbability = next().toDoubleOrNull(),
            continuationProbability = next().toDoubleOrNull(),
            uncertaintyAtr = next().toDouble(),
            supportingSample = next().toInt(),
            formulaVersion = dec(next()),
            parameterHash = dec(next()),
            recordKind = RecordKind.valueOf(next()),
            resolved = next().toBoolean(),
            interacted = next().takeIf { it.isNotBlank() }?.toBoolean(),
            interactionTimeMs = next().toLongOrNull(),
            reactionDirection = next().takeIf { it.isNotBlank() }?.let { SignalDirection.valueOf(it) },
            resolutionNote = dec(next()),
        )
    }.getOrNull()

    // ---- Archive ----

    fun encodeArchive(archive: DeepNumerologyArchive): String = buildString {
        appendLine(ARCHIVE_HEADER)
        archive.signals.forEach { appendLine(encodeSignal(it)) }
        archive.forecasts.forEach { appendLine(encodeForecast(it)) }
    }

    fun decodeArchive(text: String): DeepNumerologyArchive {
        if (text.isBlank()) return DeepNumerologyArchive()
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.firstOrNull()?.trim() != ARCHIVE_HEADER) return DeepNumerologyArchive()
        val signals = ArrayList<NumerologySignal>()
        val forecasts = ArrayList<NumerologyForecast>()
        for (line in lines.drop(1)) {
            when {
                line.startsWith("S|") -> decodeSignal(line)?.let { signals += it }
                line.startsWith("F|") -> decodeForecast(line)?.let { forecasts += it }
            }
        }
        return DeepNumerologyArchive(
            signals = signals.distinctBy { it.id }.sortedBy { it.confirmationTimeMs },
            forecasts = forecasts.distinctBy { it.id }.sortedBy { it.createdAtMs },
        )
    }

    // ---- Settings ----

    fun encodeSettings(s: DeepNumerologySettings): String {
        val cfg = s.sanitized()
        val b = cfg.budget
        return listOf(
            SETTINGS_HEADER, cfg.enabled.toString(), cfg.displayMode.name, cfg.showSignals.toString(),
            cfg.showHistory.toString(), cfg.showZones.toString(), cfg.horizonBars.toString(), cfg.targetR.toString(),
            cfg.stopBufferAtr.toString(), cfg.zoneToleranceAtr.toString(), cfg.minResonanceScore.toString(),
            cfg.swingLookback.toString(), cfg.maxAnchors.toString(), cfg.researchEnabled.toString(),
            cfg.minSamplesForValidation.toString(), cfg.minWinRateLowerBound.toString(), cfg.minExpectancyR.toString(),
            cfg.contextStride.toString(), cfg.tickSize.toString(), cfg.spread.toString(), cfg.commission.toString(),
            b.maxPopulation.toString(), b.maxGenerations.toString(), b.maxEvaluations.toString(), b.maxTimeMs.toString(),
            b.maxDatasetBars.toString(), b.maxRunsPerSession.toString(), b.seed.toString(),
            cfg.enabledEngines.joinToString(",") { it.name }, enc(cfg.formulaVersion),
            cfg.slippage.toString(), cfg.confirmationRule.name, cfg.cooldownBars.toString(),
            cfg.lossCooldownMultiplier.toString(), cfg.minSignalSeparationBars.toString(),
            cfg.minSignalSeparationAtr.toString(), cfg.resetDistanceAtr.toString(), cfg.maxOpenSignals.toString(),
            cfg.allowHedge.toString(), cfg.maxZoneAgeBars.toString(), cfg.zoneExpiryBars.toString(),
            cfg.invalidateBufferAtr.toString(), cfg.minFamiliesPerZone.toString(), cfg.maxSpreadAtr.toString(),
            cfg.requireCosts.toString(),
        ).joinToString("|")
    }

    fun decodeSettings(text: String?): DeepNumerologySettings {
        if (text.isNullOrBlank()) return DeepNumerologySettings()
        return runCatching {
            val p = text.split("|")
            if (p.size < 30 || p[0] != SETTINGS_HEADER) return DeepNumerologySettings()
            var i = 1
            fun next(): String = p[i++]
            val enabled = next().toBoolean()
            val mode = NumerologyDisplayMode.valueOf(next())
            val showSignals = next().toBoolean()
            val showHistory = next().toBoolean()
            val showZones = next().toBoolean()
            val horizon = next().toInt()
            val targetR = next().toDouble()
            val stopBuffer = next().toDouble()
            val tolerance = next().toDouble()
            val minScore = next().toDouble()
            val lookback = next().toInt()
            val anchors = next().toInt()
            val research = next().toBoolean()
            val minSamples = next().toInt()
            val wilson = next().toDouble()
            val expectancy = next().toDouble()
            val stride = next().toInt()
            val tick = next().toDouble()
            val spread = next().toDouble()
            val commission = next().toDouble()
            val budget = ResearchBudget(
                maxPopulation = next().toInt(),
                maxGenerations = next().toInt(),
                maxEvaluations = next().toInt(),
                maxTimeMs = next().toLong(),
                maxDatasetBars = next().toInt(),
                maxRunsPerSession = next().toInt(),
                seed = next().toLong(),
            )
            val engines = next().split(",").filter { it.isNotBlank() }.mapNotNull { name ->
                NumerologyEngine.entries.firstOrNull { it.name == name }
            }.toSet()
            val version = dec(next())
            fun opt(offset: Int): String? = p.getOrNull(i + offset)
            val slippage = opt(0)?.toDoubleOrNull() ?: 0.0
            val confirmation = opt(1)?.let { runCatching { ConfirmationRule.valueOf(it) }.getOrNull() } ?: ConfirmationRule.REJECTION
            val cooldown = opt(2)?.toIntOrNull() ?: 0
            val lossMult = opt(3)?.toDoubleOrNull() ?: 1.5
            val sepBars = opt(4)?.toIntOrNull() ?: 2
            val sepAtr = opt(5)?.toDoubleOrNull() ?: 0.35
            val resetAtr = opt(6)?.toDoubleOrNull() ?: 0.5
            val maxOpen = opt(7)?.toIntOrNull() ?: 2
            val hedge = opt(8)?.toBoolean() ?: false
            val maxAge = opt(9)?.toIntOrNull() ?: 96
            val expiry = opt(10)?.toIntOrNull() ?: 48
            val invBuf = opt(11)?.toDoubleOrNull() ?: 0.35
            val minFam = opt(12)?.toIntOrNull() ?: 2
            val maxSpread = opt(13)?.toDoubleOrNull() ?: 0.15
            val reqCosts = opt(14)?.toBoolean() ?: true
            DeepNumerologySettings(
                enabled = enabled,
                displayMode = mode,
                showSignals = showSignals,
                showHistory = showHistory,
                showZones = showZones,
                horizonBars = horizon,
                targetR = targetR,
                stopBufferAtr = stopBuffer,
                zoneToleranceAtr = tolerance,
                minResonanceScore = minScore,
                swingLookback = lookback,
                maxAnchors = anchors,
                researchEnabled = research,
                minSamplesForValidation = minSamples,
                minWinRateLowerBound = wilson,
                minExpectancyR = expectancy,
                contextStride = stride,
                tickSize = tick,
                spread = spread,
                commission = commission,
                budget = budget,
                enabledEngines = engines.ifEmpty { NumerologyEngine.defaultEnabled },
                formulaVersion = version.ifBlank { NumerologySpec.FORMULA_VERSION },
                slippage = slippage,
                confirmationRule = confirmation,
                cooldownBars = cooldown,
                lossCooldownMultiplier = lossMult,
                minSignalSeparationBars = sepBars,
                minSignalSeparationAtr = sepAtr,
                resetDistanceAtr = resetAtr,
                maxOpenSignals = maxOpen,
                allowHedge = hedge,
                maxZoneAgeBars = maxAge,
                zoneExpiryBars = expiry,
                invalidateBufferAtr = invBuf,
                minFamiliesPerZone = minFam,
                maxSpreadAtr = maxSpread,
                requireCosts = reqCosts,
            ).sanitized()
        }.getOrElse { DeepNumerologySettings() }
    }

    // ---- Research report ----

    fun encodeResearch(r: ResearchReport): String = buildString {
        appendLine(
            listOf(
                RESEARCH_HEADER, enc(r.datasetHash), r.seed.toString(), enc(r.formula),
                r.trainScore.toString(), r.validationScore.toString(), r.holdoutScore?.toString().orEmpty(),
                r.baselineScore.toString(), r.promoted.toString(), r.evaluations.toString(), r.generations.toString(),
                enc(r.stoppedBy), enc(r.note),
            ).joinToString("|"),
        )
        r.records.forEach { e ->
            appendLine(
                listOf(
                    "E", enc(e.id), enc(e.formula), e.generation.toString(), e.seed.toString(), enc(e.datasetHash),
                    e.trainScore.toString(), e.validationScore.toString(), e.baselineScore.toString(),
                    e.accepted.toString(), enc(e.reason), e.evaluatedAtMs.toString(),
                ).joinToString("|"),
            )
        }
    }

    fun decodeResearch(text: String?): ResearchReport? {
        if (text.isNullOrBlank()) return null
        return runCatching {
            val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
            val head = lines.first().split("|")
            if (head.size < 13 || head[0] != RESEARCH_HEADER) return null
            val records = lines.drop(1).mapNotNull { line ->
                val p = line.split("|")
                if (p.size < 12 || p[0] != "E") return@mapNotNull null
                runCatching {
                    ExperimentRecord(
                        id = dec(p[1]),
                        formula = dec(p[2]),
                        generation = p[3].toInt(),
                        seed = p[4].toLong(),
                        datasetHash = dec(p[5]),
                        trainScore = p[6].toDouble(),
                        validationScore = p[7].toDouble(),
                        baselineScore = p[8].toDouble(),
                        accepted = p[9].toBoolean(),
                        reason = dec(p[10]),
                        evaluatedAtMs = p[11].toLong(),
                    )
                }.getOrNull()
            }
            ResearchReport(
                datasetHash = dec(head[1]),
                seed = head[2].toLong(),
                gene = null,
                formula = dec(head[3]),
                trainScore = head[4].toDouble(),
                validationScore = head[5].toDouble(),
                holdoutScore = head[6].toDoubleOrNull(),
                holdoutEvaluated = head[6].isNotBlank(),
                baselineScore = head[7].toDouble(),
                promoted = head[8].toBoolean(),
                evaluations = head[9].toInt(),
                generations = head[10].toInt(),
                stoppedBy = dec(head[11]),
                records = records,
                note = dec(head[12]),
            )
        }.getOrNull()
    }

    // ---- Helpers ----

    private fun encodeMap(map: Map<String, Double>): String =
        map.entries.joinToString("&") { "${enc(it.key)}=${it.value}" }

    private fun decodeMap(text: String): Map<String, Double> {
        if (text.isBlank()) return emptyMap()
        return text.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val k = runCatching { dec(pair.substring(0, idx)) }.getOrNull() ?: return@mapNotNull null
            val v = pair.substring(idx + 1).toDoubleOrNull() ?: return@mapNotNull null
            k to v
        }.toMap()
    }
}
