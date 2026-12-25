package com.foxtrader.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.foxtrader.app.data.local.entity.SnrEncounterEntity
import com.foxtrader.app.data.local.entity.SnrOutcomeEntity
import com.foxtrader.app.data.local.entity.SnrReportEntity
import com.foxtrader.app.data.local.entity.SnrSignalEntity
import com.foxtrader.app.data.local.entity.SnrSignalResultEntity
import com.foxtrader.app.data.local.entity.SnrSnapshotEntity
import com.foxtrader.app.data.local.entity.SnrVersionEntity
import com.foxtrader.app.data.local.entity.SnrZoneEntity

/** Everything one analysis adds, written in a single transaction. */
data class SnrOmegaBatch(
    val version: SnrVersionEntity,
    val zones: List<SnrZoneEntity>,
    val encounters: List<SnrEncounterEntity>,
    val snapshots: List<SnrSnapshotEntity>,
    val outcomes: List<SnrOutcomeEntity>,
    val signals: List<SnrSignalEntity>,
    val results: List<SnrSignalResultEntity>,
)

@Dao
interface SnrOmegaDao {

    @Transaction
    suspend fun save(batch: SnrOmegaBatch) {
        addVersion(batch.version)
        replaceZones(batch.zones)
        replaceEncounters(batch.encounters)
        addSnapshots(batch.snapshots)
        addOutcomes(batch.outcomes)
        addSignals(batch.signals)
        addResults(batch.results)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replaceZones(rows: List<SnrZoneEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replaceEncounters(rows: List<SnrEncounterEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addSnapshots(rows: List<SnrSnapshotEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addOutcomes(rows: List<SnrOutcomeEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addSignals(rows: List<SnrSignalEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addResults(rows: List<SnrSignalResultEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addVersion(row: SnrVersionEntity)

    /** Experiments are never overwritten: a failed one must stay on record. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addReport(row: SnrReportEntity)

    @Query("SELECT * FROM snr_reports ORDER BY createdAt DESC LIMIT :limit")
    suspend fun reports(limit: Int): List<SnrReportEntity>

    /** Signals this app announced when they happened, whatever the settings were then. */
    @Query(
        "SELECT * FROM snr_signals WHERE provider = :provider AND symbol = :symbol AND timeframe = :timeframe " +
            "AND origin = 'LIVE' AND timestamp >= :since ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun liveSignals(
        provider: String,
        symbol: String,
        timeframe: String,
        since: Long,
        limit: Int,
    ): List<SnrSignalEntity>

    @Query("SELECT * FROM snr_signal_results WHERE signalKey IN (:keys)")
    suspend fun resultsFor(keys: List<String>): List<SnrSignalResultEntity>

    /**
     * Take the right to announce a signal. Returns 1 for exactly one caller, ever.
     *
     * Refused for reconstructed signals, and when the same zone was already
     * announced in that direction after [since], even under other settings.
     */
    @Query(
        "UPDATE snr_signals SET alertedAt = :now WHERE signalKey = :key AND origin = 'LIVE' AND NOT EXISTS (" +
            "SELECT 1 FROM snr_signals AS told WHERE told.alertedAt IS NOT NULL " +
            "AND told.zoneId = snr_signals.zoneId AND told.direction = snr_signals.direction " +
            "AND told.timestamp >= :since)"
    )
    suspend fun claimAlert(key: String, since: Long, now: Long): Int

    /**
     * Keep the tables bounded. Signals announced live and research reports are
     * never deleted here.
     */
    @Transaction
    suspend fun prune(zones: Int, encounters: Int, snapshots: Int, signals: Int) {
        pruneZones(zones)
        pruneEncounters(encounters)
        pruneSnapshots(snapshots)
        pruneOutcomes()
        pruneSignals(signals)
        pruneResults()
    }

    @Query(
        "DELETE FROM snr_zones WHERE updatedTimestamp < " +
            "(SELECT updatedTimestamp FROM snr_zones ORDER BY updatedTimestamp DESC LIMIT 1 OFFSET :keep)"
    )
    suspend fun pruneZones(keep: Int)

    @Query(
        "DELETE FROM snr_encounters WHERE startTimestamp < " +
            "(SELECT startTimestamp FROM snr_encounters ORDER BY startTimestamp DESC LIMIT 1 OFFSET :keep)"
    )
    suspend fun pruneEncounters(keep: Int)

    @Query(
        "DELETE FROM snr_snapshots WHERE timestamp < " +
            "(SELECT timestamp FROM snr_snapshots ORDER BY timestamp DESC LIMIT 1 OFFSET :keep)"
    )
    suspend fun pruneSnapshots(keep: Int)

    @Query(
        "DELETE FROM snr_outcomes WHERE NOT EXISTS (SELECT 1 FROM snr_snapshots WHERE " +
            "snr_snapshots.id = snr_outcomes.snapshotId AND snr_snapshots.configVersion = snr_outcomes.configVersion)"
    )
    suspend fun pruneOutcomes()

    @Query(
        "DELETE FROM snr_signals WHERE origin = 'HISTORICAL' AND timestamp < " +
            "(SELECT timestamp FROM snr_signals WHERE origin = 'HISTORICAL' " +
            "ORDER BY timestamp DESC LIMIT 1 OFFSET :keep)"
    )
    suspend fun pruneSignals(keep: Int)

    @Query("DELETE FROM snr_signal_results WHERE signalKey NOT IN (SELECT signalKey FROM snr_signals)")
    suspend fun pruneResults()
}
