package com.foxtrader.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * SNR OMEGA records (schema v11).
 *
 * Two kinds of table, with different rules. A zone and an encounter are living
 * objects: their row is replaced as they change. A prediction, its outcome, a
 * signal and its result are statements made at a point in time: they are only
 * ever inserted, and an insert that meets an existing row is ignored. That is
 * what makes the history trustworthy after a settings or model change.
 *
 * Every key carries the configuration version, so results of two settings never
 * overwrite or mix with each other.
 */
@Entity(
    tableName = "snr_zones",
    primaryKeys = ["id", "configVersion"],
    indices = [
        Index(value = ["provider", "symbol", "timeframe", "configVersion", "updatedTimestamp"]),
        Index(value = ["updatedTimestamp"]),
    ],
)
data class SnrZoneEntity(
    val id: String,
    val configVersion: String,
    val engineVersion: String,
    val provider: String,
    val symbol: String,
    val timeframe: String,
    val originTimeframe: String,
    val role: String,
    val pattern: String,
    val lower: Double,
    val upper: Double,
    val originTimestamp: Long,
    val confirmedTimestamp: Long?,
    val updatedTimestamp: Long,
    val atrAtCreation: Double,
    val touchCount: Int,
    val encounterCount: Int,
    /** Reaction sizes in ATR, comma separated, oldest first. */
    val reactionsAtr: String,
    val strength: Int,
    val lifecycle: String,
    val breakoutPressure: Int,
    val reversalEvidence: Int,
    val invalidation: String?,
    val parentId: String?,
    /** FROM>TO@timestamp, comma separated, oldest first. */
    val transitions: String,
)

@Entity(
    tableName = "snr_encounters",
    primaryKeys = ["id", "configVersion"],
    indices = [Index(value = ["zoneId", "configVersion"]), Index(value = ["startTimestamp"])],
)
data class SnrEncounterEntity(
    val id: String,
    val configVersion: String,
    val zoneId: String,
    val ordinal: Int,
    val startTimestamp: Long,
    val endTimestamp: Long?,
    val bars: Int,
    val maxPenetrationAtr: Double,
    val swept: Boolean,
    val reclaimed: Boolean,
    val result: String,
    val reactionAtr: Double?,
)

/** What was predicted, with what was known then. Never updated. */
@Entity(
    tableName = "snr_snapshots",
    primaryKeys = ["id", "configVersion"],
    indices = [Index(value = ["zoneId", "configVersion"]), Index(value = ["timestamp"])],
)
data class SnrSnapshotEntity(
    val id: String,
    val configVersion: String,
    val engineVersion: String,
    val modelVersion: String,
    val zoneId: String,
    val stage: String,
    val episode: Int,
    val timestamp: Long,
    val price: Double,
    val atr: Double,
    val breakoutPressure: Int,
    val reversalEvidence: Int,
    val evidenceStatus: String,
    val reachProbability: Double?,
    val breakoutProbability: Double?,
    val reversalProbability: Double?,
    val unresolvedProbability: Double?,
    val chanceReversal: Double?,
    val samples: Int?,
    /** name=value, comma separated. Contact values exist only from CONTACT on. */
    val features: String,
)

/** What happened afterwards. Kept apart from the prediction and written once. */
@Entity(
    tableName = "snr_outcomes",
    primaryKeys = ["snapshotId", "configVersion"],
    indices = [Index(value = ["resolvedTimestamp"])],
)
data class SnrOutcomeEntity(
    val snapshotId: String,
    val configVersion: String,
    val zoneId: String,
    val stage: String,
    val reached: Boolean,
    val outcome: String?,
    val ambiguous: Boolean,
    val resolvedTimestamp: Long,
    val barsToResolution: Int,
)

/**
 * A confirmed setup.
 *
 * [signalKey] is made of the series, both versions, the bar and the direction,
 * so one event can only be stored once. The engine's own id also counts the
 * zone's encounters, and two starts of the app can count those differently when
 * their history begins in a different week.
 */
@Entity(
    tableName = "snr_signals",
    indices = [
        Index(value = ["provider", "symbol", "timeframe", "origin", "timestamp"]),
        Index(value = ["origin", "timestamp"]),
    ],
)
data class SnrSignalEntity(
    @PrimaryKey val signalKey: String,
    val engineId: String,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
    val provider: String,
    val symbol: String,
    val timeframe: String,
    val zoneId: String,
    val encounterId: String,
    val setup: String,
    val style: String,
    val direction: String,
    val timestamp: Long,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val atr: Double,
    val evidence: Int,
    val zoneLower: Double,
    val zoneUpper: Double,
    val pattern: String,
    val originTimeframe: String,
    val reasons: String,
    /** LIVE: seen when its bar closed. HISTORICAL: reconstructed from older candles. */
    val origin: String,
    val recordedAt: Long,
    /** Set once, by the alert that announced this signal. */
    val alertedAt: Long?,
)

@Entity(tableName = "snr_signal_results")
data class SnrSignalResultEntity(
    @PrimaryKey val signalKey: String,
    val exit: String,
    val fillTimestamp: Long?,
    val fillPrice: Double?,
    val exitTimestamp: Long?,
    val exitPrice: Double?,
    /** Before spread, commission and slippage. */
    val grossR: Double?,
    val bars: Int,
)

/** Which settings a configuration version stands for. */
@Entity(tableName = "snr_versions", primaryKeys = ["configVersion", "engineVersion", "modelVersion"])
data class SnrVersionEntity(
    val configVersion: String,
    val engineVersion: String,
    val modelVersion: String,
    val configJson: String,
    val firstUsedAt: Long,
)

/** A research experiment or validation run, failed ones included. */
@Entity(tableName = "snr_reports", indices = [Index(value = ["createdAt"])])
data class SnrReportEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val createdAt: Long,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
    val dataset: String,
    val verdict: String,
    /** name=value, comma separated. */
    val metrics: String,
)
