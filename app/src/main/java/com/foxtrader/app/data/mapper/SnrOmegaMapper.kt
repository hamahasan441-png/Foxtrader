package com.foxtrader.app.data.mapper

import com.foxtrader.app.data.local.entity.SnrEncounterEntity
import com.foxtrader.app.data.local.entity.SnrOutcomeEntity
import com.foxtrader.app.data.local.entity.SnrReportEntity
import com.foxtrader.app.data.local.entity.SnrSignalEntity
import com.foxtrader.app.data.local.entity.SnrSignalResultEntity
import com.foxtrader.app.data.local.entity.SnrSnapshotEntity
import com.foxtrader.app.data.local.entity.SnrZoneEntity
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.repository.SnrLiveRecord
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.repository.SnrReportKind
import com.foxtrader.app.domain.usecase.snromega.model.SnrEncounter
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrOutcomeRecord
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignalResult
import com.foxtrader.app.domain.usecase.snromega.model.SnrSnapshot
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/** Identity of a signal in storage. See [SnrSignalEntity]. */
fun SnrSignal.signalKey(): String =
    listOf(provider, symbol, timeframe.name, timestamp, direction.name, modelVersion, configVersion).joinToString("|")

fun SnrZone.toEntity() = SnrZoneEntity(
    id = id,
    configVersion = configVersion,
    engineVersion = engineVersion,
    provider = provider,
    symbol = symbol,
    timeframe = timeframe.name,
    originTimeframe = originTimeframe.name,
    role = role.name,
    pattern = pattern.name,
    lower = lower,
    upper = upper,
    originTimestamp = originTimestamp,
    confirmedTimestamp = confirmedTimestamp,
    updatedTimestamp = updatedTimestamp,
    atrAtCreation = atrAtCreation,
    touchCount = touchCount,
    encounterCount = encounterCount,
    reactionsAtr = reactionsAtr.joinToString(","),
    strength = strength,
    lifecycle = lifecycle.name,
    breakoutPressure = breakoutPressure,
    reversalEvidence = reversalEvidence,
    invalidation = invalidation?.name,
    parentId = parentId,
    transitions = transitions.joinToString(",") { "${it.from.name}>${it.to.name}@${it.timestamp}" },
)

fun SnrEncounter.toEntity(configVersion: String) = SnrEncounterEntity(
    id = id,
    configVersion = configVersion,
    zoneId = zoneId,
    ordinal = ordinal,
    startTimestamp = startTimestamp,
    endTimestamp = endTimestamp,
    bars = bars,
    maxPenetrationAtr = maxPenetrationAtr,
    swept = swept,
    reclaimed = reclaimed,
    result = result.name,
    reactionAtr = reactionAtr,
)

fun SnrSnapshot.toEntity(): SnrSnapshotEntity {
    val probability = prediction.probability
    return SnrSnapshotEntity(
        id = id,
        configVersion = configVersion,
        engineVersion = engineVersion,
        modelVersion = prediction.modelVersion,
        zoneId = zoneId,
        stage = stage.name,
        episode = episode,
        timestamp = timestamp,
        price = price,
        atr = atr,
        breakoutPressure = prediction.breakoutPressure,
        reversalEvidence = prediction.reversalEvidence,
        evidenceStatus = prediction.status.name,
        reachProbability = probability?.reach,
        breakoutProbability = probability?.breakout,
        reversalProbability = probability?.reversal,
        unresolvedProbability = probability?.unresolved,
        chanceReversal = probability?.chanceReversal,
        samples = probability?.samples,
        features = featureText(),
    )
}

private val featureJson = Json { allowSpecialFloatingPointValues = true }

/** Values that could not be measured are left out. The rest is rounded: this is for analysis, not replay. */
private fun SnrSnapshot.featureText(): String =
    listOfNotNull(
        featureJson.encodeToJsonElement(approach),
        contact?.let { featureJson.encodeToJsonElement(it) },
    ).flatMap { it.jsonObject.entries }
        .mapNotNull { (name, value) ->
            value.jsonPrimitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
                ?.let { "$name=${String.format(Locale.ROOT, "%.4f", it)}" }
        }
        .joinToString(",")

fun SnrOutcomeRecord.toEntity(configVersion: String) = SnrOutcomeEntity(
    snapshotId = snapshotId,
    configVersion = configVersion,
    zoneId = zoneId,
    stage = stage.name,
    reached = reached,
    outcome = outcome?.name,
    ambiguous = ambiguous,
    resolvedTimestamp = resolvedTimestamp,
    barsToResolution = barsToResolution,
)

fun SnrSignal.toEntity(live: Boolean, recordedAt: Long) = SnrSignalEntity(
    signalKey = signalKey(),
    engineId = id,
    engineVersion = engineVersion,
    modelVersion = modelVersion,
    configVersion = configVersion,
    provider = provider,
    symbol = symbol,
    timeframe = timeframe.name,
    zoneId = zoneId,
    encounterId = encounterId,
    setup = setup.name,
    style = style.name,
    direction = direction.name,
    timestamp = timestamp,
    entry = entry,
    stopLoss = stopLoss,
    takeProfit = takeProfit,
    atr = atr,
    evidence = evidence,
    zoneLower = zoneLower,
    zoneUpper = zoneUpper,
    pattern = pattern.name,
    originTimeframe = originTimeframe.name,
    reasons = reasons.joinToString("\n"),
    origin = if (live) "LIVE" else "HISTORICAL",
    recordedAt = recordedAt,
    alertedAt = null,
)

fun SnrSignalResult.toEntity(signalKey: String) = SnrSignalResultEntity(
    signalKey = signalKey,
    exit = exit.name,
    fillTimestamp = fillTimestamp,
    fillPrice = fillPrice,
    exitTimestamp = exitTimestamp,
    exitPrice = exitPrice,
    grossR = grossR,
    bars = bars,
)

/** Null when a row was written by a version whose names this one does not know. */
fun SnrSignalEntity.toLiveRecord(result: SnrSignalResultEntity?): SnrLiveRecord? {
    val side = Direction.entries.firstOrNull { it.name == direction } ?: return null
    return SnrLiveRecord(
        direction = side,
        timestamp = timestamp,
        entry = entry,
        stopLoss = stopLoss,
        takeProfit = takeProfit,
        evidence = evidence,
        setup = setup,
        modelVersion = modelVersion,
        configVersion = configVersion,
        result = result?.toResult(),
    )
}

private fun SnrSignalResultEntity.toResult(): SnrSignalResult? {
    val known = SnrExit.entries.firstOrNull { it.name == exit } ?: return null
    return SnrSignalResult(signalKey, known, fillTimestamp, fillPrice, exitTimestamp, exitPrice, grossR, bars)
}

fun SnrReport.toEntity() = SnrReportEntity(
    id = id,
    kind = kind.name,
    createdAt = createdAt,
    engineVersion = engineVersion,
    modelVersion = modelVersion,
    configVersion = configVersion,
    dataset = dataset,
    verdict = verdict,
    metrics = metrics.entries.joinToString(",") { "${it.key}=${it.value}" },
)

fun SnrReportEntity.toReport(): SnrReport? {
    val known = SnrReportKind.entries.firstOrNull { it.name == kind } ?: return null
    return SnrReport(
        id = id,
        kind = known,
        createdAt = createdAt,
        engineVersion = engineVersion,
        modelVersion = modelVersion,
        configVersion = configVersion,
        dataset = dataset,
        verdict = verdict,
        metrics = metrics.split(",").mapNotNull { pair ->
            pair.substringAfter('=', "").toDoubleOrNull()?.let { pair.substringBefore('=') to it }
        }.toMap(),
    )
}
