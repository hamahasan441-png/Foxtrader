package com.foxtrader.app.data.repository

import com.foxtrader.app.data.local.dao.SnrOmegaBatch
import com.foxtrader.app.data.local.dao.SnrOmegaDao
import com.foxtrader.app.data.local.entity.SnrVersionEntity
import com.foxtrader.app.data.mapper.signalKey
import com.foxtrader.app.data.mapper.toEntity
import com.foxtrader.app.data.mapper.toLiveRecord
import com.foxtrader.app.data.mapper.toReport
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.SnrLiveRecord
import com.foxtrader.app.domain.repository.SnrOmegaRepository
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SnrOmegaRepositoryImpl @Inject constructor(
    private val dao: SnrOmegaDao,
) : SnrOmegaRepository {

    private val lock = Mutex()

    /** Newest bar already stored per series, so an unchanged past is not written again. */
    private val savedThrough = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > MAX_SERIES
    }
    private var savesSincePrune = PRUNE_EVERY

    override suspend fun save(
        analysis: SnrOmegaAnalysis,
        config: SnrOmegaConfig,
        liveSignal: SnrSignal?,
        nowMillis: Long,
    ) = lock.withLock {
        val last = analysis.lastBarTimestamp ?: return@withLock
        val series = listOf(
            analysis.provider, analysis.symbol, analysis.timeframe.name,
            analysis.engineVersion, analysis.modelVersion, analysis.configVersion,
        ).joinToString("|")
        val known = savedThrough[series]
        if (known != null && known >= last) return@withLock
        val since = known ?: Long.MIN_VALUE

        dao.save(
            SnrOmegaBatch(
                version = SnrVersionEntity(
                    analysis.configVersion, analysis.engineVersion, analysis.modelVersion,
                    json.encodeToString(config.engineKey()), nowMillis,
                ),
                zones = (analysis.zones + analysis.archivedZones).filter { it.updatedTimestamp > since }
                    .map { it.toEntity() },
                // An encounter keeps changing until its reaction window closes.
                encounters = analysis.encounters
                    .filter { it.reactionAtr == null || it.endTimestamp == null || it.endTimestamp > since - settling(analysis, config) }
                    .map { it.toEntity(analysis.configVersion) },
                snapshots = analysis.snapshots.filter { it.timestamp > since }.map { it.toEntity() },
                outcomes = analysis.outcomes.filter { it.resolvedTimestamp > since }
                    .map { it.toEntity(analysis.configVersion) },
                signals = analysis.signals.filter { it.timestamp > since }
                    .map { it.toEntity(live = it.id == liveSignal?.id, recordedAt = nowMillis) },
                results = analysis.signals.mapNotNull { signal ->
                    val result = analysis.results[signal.id] ?: return@mapNotNull null
                    val exit = result.exitTimestamp ?: return@mapNotNull null
                    result.takeIf { it.exit != SnrExit.OPEN && exit > since }?.toEntity(signal.signalKey())
                },
            ),
        )
        savedThrough[series] = last
        if (++savesSincePrune > PRUNE_EVERY) {
            savesSincePrune = 0
            dao.prune(MAX_ZONES, MAX_ENCOUNTERS, MAX_SNAPSHOTS, MAX_HISTORICAL_SIGNALS)
        }
    }

    override suspend fun claimAlert(signal: SnrSignal, repeatAfterMillis: Long, nowMillis: Long): Boolean =
        dao.claimAlert(signal.signalKey(), signal.timestamp - repeatAfterMillis, nowMillis) == 1

    override suspend fun liveSignals(
        provider: String,
        symbol: String,
        timeframe: Timeframe,
        since: Long,
    ): List<SnrLiveRecord> {
        val rows = dao.liveSignals(provider, symbol, timeframe.name, since, MAX_LIVE_SHOWN)
        if (rows.isEmpty()) return emptyList()
        val results = dao.resultsFor(rows.map { it.signalKey }).associateBy { it.signalKey }
        return rows.mapNotNull { it.toLiveRecord(results[it.signalKey]) }
    }

    override suspend fun addReport(report: SnrReport) = dao.addReport(report.toEntity())

    override suspend fun reports(limit: Int): List<SnrReport> = dao.reports(limit).mapNotNull { it.toReport() }

    private fun settling(analysis: SnrOmegaAnalysis, config: SnrOmegaConfig): Long =
        2L * config.sanitized().reactionWindowBars * analysis.timeframe.minutes * 60_000L

    private companion object {
        val json = Json { encodeDefaults = true }
        const val MAX_SERIES = 64
        const val MAX_LIVE_SHOWN = 200
        const val PRUNE_EVERY = 100
        const val MAX_ZONES = 5_000
        const val MAX_ENCOUNTERS = 10_000
        const val MAX_SNAPSHOTS = 12_000
        const val MAX_HISTORICAL_SIGNALS = 5_000
    }
}
