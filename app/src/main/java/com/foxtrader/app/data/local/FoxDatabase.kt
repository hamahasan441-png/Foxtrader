package com.foxtrader.app.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.foxtrader.app.data.local.dao.AlertDao
import com.foxtrader.app.data.local.dao.CandleDao
import com.foxtrader.app.data.local.dao.DrawingDao
import com.foxtrader.app.data.local.dao.ExecutionAuditLogDao
import com.foxtrader.app.data.local.dao.JournalDao
import com.foxtrader.app.data.local.dao.LitXSignalDao
import com.foxtrader.app.data.local.dao.SnrOmegaDao
import com.foxtrader.app.data.local.dao.WatchlistDao
import com.foxtrader.app.data.local.entity.AlertEntity
import com.foxtrader.app.data.local.entity.CandleEntity
import com.foxtrader.app.data.local.entity.DrawingEntity
import com.foxtrader.app.data.local.entity.ExecutionAuditLogEntity
import com.foxtrader.app.data.local.entity.JournalEntity
import com.foxtrader.app.data.local.entity.LitXSignalEntity
import com.foxtrader.app.data.local.entity.SnrEncounterEntity
import com.foxtrader.app.data.local.entity.SnrOutcomeEntity
import com.foxtrader.app.data.local.entity.SnrReportEntity
import com.foxtrader.app.data.local.entity.SnrSignalEntity
import com.foxtrader.app.data.local.entity.SnrSignalResultEntity
import com.foxtrader.app.data.local.entity.SnrSnapshotEntity
import com.foxtrader.app.data.local.entity.SnrVersionEntity
import com.foxtrader.app.data.local.entity.SnrZoneEntity
import com.foxtrader.app.data.local.entity.WatchlistEntity
import com.foxtrader.app.data.local.entity.WatchlistSymbolEntity

/**
 * The FoxTrader local database (Room).
 * Single source of truth for the market data cache and user-authored data
 * (trade journal; drawings; settings to follow).
 *
 * Version history:
 * - v1: candles table only.
 * - v2: adds journal_entries table (user-authored, syncable).
 * - v3: adds chart_drawings table (user-authored, syncable).
 * - v4: adds candles.source (provenance — real vs synthetic bars).
 * - v5: adds alerts table (dispatched alert history + acknowledgement).
 * - v6: adds watchlists + watchlist_symbols (user-authored, must persist).
 * - v7: adds litx_signals (validated LIT X institutional signal history).
 * - v8: adds execution_audit_log (append-only record of live order attempts).
 * - v9: adds execution_audit_log.realizedProfit (daily loss gate needs close P&L).
 * - v10: scopes execution audit rows to a broker account to prevent cross-account collisions.
 * - v11: adds the snr_* tables (SNR OMEGA zones, predictions, signals, versions, reports).
 *
 * `exportSchema = true` writes the schema JSON to app/schemas/, which is what
 * makes MigrationTestHelper possible. Destructive fallback is deliberately NOT
 * enabled: journal entries and drawings are user-authored data, and a missing
 * migration must fail loudly in CI rather than silently wipe them on a user's
 * device.
 */
@Database(
    entities = [
        CandleEntity::class,
        JournalEntity::class,
        DrawingEntity::class,
        AlertEntity::class,
        WatchlistEntity::class,
        WatchlistSymbolEntity::class,
        LitXSignalEntity::class,
        ExecutionAuditLogEntity::class,
        SnrZoneEntity::class,
        SnrEncounterEntity::class,
        SnrSnapshotEntity::class,
        SnrOutcomeEntity::class,
        SnrSignalEntity::class,
        SnrSignalResultEntity::class,
        SnrVersionEntity::class,
        SnrReportEntity::class,
    ],
    version = 11,
    exportSchema = true,
)
abstract class FoxDatabase : RoomDatabase() {
    abstract fun candleDao(): CandleDao
    abstract fun journalDao(): JournalDao
    abstract fun drawingDao(): DrawingDao
    abstract fun alertDao(): AlertDao
    abstract fun watchlistDao(): WatchlistDao
    abstract fun litXSignalDao(): LitXSignalDao
    abstract fun executionAuditLogDao(): ExecutionAuditLogDao
    abstract fun snrOmegaDao(): SnrOmegaDao

    companion object {
        const val NAME = "foxtrader.db"

        /**
         * v1 -> v2: create the journal_entries table.
         * A real (non-destructive) migration because journal entries are
         * user-authored data that must survive schema upgrades.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS journal_entries (
                        id TEXT NOT NULL PRIMARY KEY,
                        symbol TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        timeframe TEXT NOT NULL,
                        entryPrice REAL NOT NULL,
                        exitPrice REAL,
                        stopLoss REAL NOT NULL,
                        takeProfit REAL NOT NULL,
                        volume REAL NOT NULL,
                        entryTime INTEGER NOT NULL,
                        exitTime INTEGER,
                        pnl REAL,
                        rMultiple REAL,
                        setupType TEXT NOT NULL,
                        notes TEXT NOT NULL,
                        rating INTEGER NOT NULL,
                        emotionTag TEXT NOT NULL,
                        screenshot TEXT,
                        tags TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /** v2 -> v3: create the chart_drawings table. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS chart_drawings (
                        id TEXT NOT NULL PRIMARY KEY,
                        symbol TEXT NOT NULL,
                        timeframe TEXT NOT NULL,
                        type TEXT NOT NULL,
                        points TEXT NOT NULL,
                        color INTEGER NOT NULL,
                        lineWidth REAL NOT NULL,
                        isVisible INTEGER NOT NULL,
                        label TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v3 -> v4: add `candles.source` provenance.
         *
         * The cached candles are DELETED rather than backfilled. Before v4,
         * synthetic seed bars and real provider bars were written to the same
         * table with nothing to tell them apart, so any backfill value would be
         * a guess — and guessing "LIVE" would launder fabricated prices into
         * the trustworthy set, which is precisely the bug this column exists to
         * fix. Candles are a re-fetchable derived cache (the next refresh
         * repopulates them); journal entries and drawings, which are NOT
         * re-derivable, are untouched.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE candles ADD COLUMN source TEXT NOT NULL DEFAULT 'LIVE'"
                )
                // Unclassifiable legacy rows — drop rather than mislabel.
                db.execSQL("DELETE FROM candles")
            }
        }

        /**
         * v4 -> v5: create the alerts table.
         *
         * Purely additive — no existing table is touched, so user data is
         * unaffected. Alerts are a derived record of what was dispatched, but
         * they are still kept across upgrades: acknowledgement state is a small
         * piece of user intent and there is no cost to preserving it.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS alerts (
                        id TEXT NOT NULL PRIMARY KEY,
                        title TEXT NOT NULL,
                        body TEXT NOT NULL,
                        priority TEXT NOT NULL,
                        symbol TEXT,
                        timestamp INTEGER NOT NULL,
                        acknowledged INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_alerts_timestamp ON alerts (timestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_alerts_acknowledged ON alerts (acknowledged)"
                )
            }
        }

        /**
         * v5 -> v6: create the watchlist tables.
         *
         * Additive. Seeding the default watchlist is deliberately NOT done here
         * — a migration runs on a background thread with no access to app
         * defaults, and duplicating the seed list in SQL would let it drift
         * from the Kotlin source. The repository seeds on first read instead,
         * which also covers fresh installs (where no migration ever runs).
         *
         * NOTE the FK declaration must match WatchlistSymbolEntity exactly
         * (CASCADE on delete) or Room's schema validation rejects the result.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS watchlists (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        isDefault INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS watchlist_symbols (
                        watchlistId TEXT NOT NULL,
                        symbol TEXT NOT NULL,
                        assetClass TEXT NOT NULL,
                        position INTEGER NOT NULL,
                        notes TEXT NOT NULL,
                        addedAt INTEGER NOT NULL,
                        PRIMARY KEY(watchlistId, symbol),
                        FOREIGN KEY(watchlistId) REFERENCES watchlists(id)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_watchlist_symbols_watchlistId_position " +
                        "ON watchlist_symbols (watchlistId, position)"
                )
            }
        }

        /**
         * v6 -> v7: create the litx_signals table.
         *
         * Additive — no existing table is touched, so user data is unaffected.
         * The DDL must match [LitXSignalEntity] exactly (column names/types,
         * NOT NULL, and the two indices) or Room's schema validation rejects
         * the migrated database on open.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS litx_signals (
                        id TEXT NOT NULL PRIMARY KEY,
                        symbol TEXT NOT NULL,
                        timeframe TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        grade TEXT NOT NULL,
                        score INTEGER NOT NULL,
                        entry REAL NOT NULL,
                        stopLoss REAL NOT NULL,
                        takeProfit1 REAL NOT NULL,
                        takeProfit2 REAL NOT NULL,
                        riskReward REAL NOT NULL,
                        rationale TEXT NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_litx_signals_createdAt ON litx_signals (createdAt)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_litx_signals_symbol ON litx_signals (symbol)"
                )
            }
        }

        /**
         * v7 -> v8: create the execution_audit_log table.
         *
         * Additive — no existing table is touched. The DDL must match
         * [ExecutionAuditLogEntity] exactly (column names/types, NOT NULL,
         * PRIMARY KEY, and the two indices) or Room's schema validation rejects
         * the migrated database on open.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS execution_audit_log (
                        idempotencyKey TEXT NOT NULL PRIMARY KEY,
                        status TEXT NOT NULL,
                        symbol TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        volume REAL NOT NULL,
                        entryPrice REAL NOT NULL,
                        stopLoss REAL,
                        takeProfit REAL,
                        orderId TEXT,
                        reasons TEXT NOT NULL,
                        timestamp INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_execution_audit_log_timestamp " +
                        "ON execution_audit_log (timestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_execution_audit_log_status " +
                        "ON execution_audit_log (status)"
                )
            }
        }

        /**
         * v8 -> v9: add realizedProfit to execution_audit_log.
         *
         * The daily-loss safety gate needs to know the P&L of trades closed via
         * the app today. Legacy rows (pre-v9) will have NULL here, which the
         * daily-loss calculator treats as 0 (no contribution).
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE execution_audit_log ADD COLUMN realizedProfit REAL"
                )
            }
        }


        /**
         * v9 -> v10: bind execution receipts to an opaque broker-account scope.
         *
         * Legacy rows cannot be attributed safely after the fact, so they keep
         * the empty default. New live orders always write a non-empty scope.
         * Keeping legacy rows intact preserves UNKNOWN/ACCEPTED duplicate guards
         * while preventing new rows on different accounts from colliding.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE execution_audit_log ADD COLUMN executionScope TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE execution_audit_log ADD COLUMN operationTag TEXT NOT NULL DEFAULT 'OPEN'"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_execution_audit_log_executionScope " +
                        "ON execution_audit_log (executionScope)"
                )
            }
        }

        /**
         * v10 -> v11: SNR OMEGA records. Only new tables; nothing existing is
         * read, altered or copied, so user data cannot be affected.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_zones (
                        id TEXT NOT NULL, configVersion TEXT NOT NULL, engineVersion TEXT NOT NULL,
                        provider TEXT NOT NULL, symbol TEXT NOT NULL, timeframe TEXT NOT NULL,
                        originTimeframe TEXT NOT NULL, role TEXT NOT NULL, pattern TEXT NOT NULL,
                        lower REAL NOT NULL, upper REAL NOT NULL, originTimestamp INTEGER NOT NULL,
                        confirmedTimestamp INTEGER, updatedTimestamp INTEGER NOT NULL,
                        atrAtCreation REAL NOT NULL, touchCount INTEGER NOT NULL,
                        encounterCount INTEGER NOT NULL, reactionsAtr TEXT NOT NULL,
                        strength INTEGER NOT NULL, lifecycle TEXT NOT NULL,
                        breakoutPressure INTEGER NOT NULL, reversalEvidence INTEGER NOT NULL,
                        invalidation TEXT, parentId TEXT, transitions TEXT NOT NULL,
                        PRIMARY KEY(id, configVersion)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_zones_provider_symbol_timeframe_configVersion_updatedTimestamp " +
                        "ON snr_zones (provider, symbol, timeframe, configVersion, updatedTimestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_zones_updatedTimestamp " +
                        "ON snr_zones (updatedTimestamp)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_encounters (
                        id TEXT NOT NULL, configVersion TEXT NOT NULL, zoneId TEXT NOT NULL,
                        ordinal INTEGER NOT NULL, startTimestamp INTEGER NOT NULL, endTimestamp INTEGER,
                        bars INTEGER NOT NULL, maxPenetrationAtr REAL NOT NULL, swept INTEGER NOT NULL,
                        reclaimed INTEGER NOT NULL, result TEXT NOT NULL, reactionAtr REAL,
                        PRIMARY KEY(id, configVersion)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_encounters_zoneId_configVersion " +
                        "ON snr_encounters (zoneId, configVersion)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_encounters_startTimestamp " +
                        "ON snr_encounters (startTimestamp)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_snapshots (
                        id TEXT NOT NULL, configVersion TEXT NOT NULL, engineVersion TEXT NOT NULL,
                        modelVersion TEXT NOT NULL, zoneId TEXT NOT NULL, stage TEXT NOT NULL,
                        episode INTEGER NOT NULL, timestamp INTEGER NOT NULL, price REAL NOT NULL,
                        atr REAL NOT NULL, breakoutPressure INTEGER NOT NULL,
                        reversalEvidence INTEGER NOT NULL, evidenceStatus TEXT NOT NULL,
                        reachProbability REAL, breakoutProbability REAL, reversalProbability REAL,
                        unresolvedProbability REAL, chanceReversal REAL, samples INTEGER,
                        features TEXT NOT NULL, PRIMARY KEY(id, configVersion)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_snapshots_zoneId_configVersion " +
                        "ON snr_snapshots (zoneId, configVersion)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_snapshots_timestamp " +
                        "ON snr_snapshots (timestamp)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_outcomes (
                        snapshotId TEXT NOT NULL, configVersion TEXT NOT NULL, zoneId TEXT NOT NULL,
                        stage TEXT NOT NULL, reached INTEGER NOT NULL, outcome TEXT,
                        ambiguous INTEGER NOT NULL, resolvedTimestamp INTEGER NOT NULL,
                        barsToResolution INTEGER NOT NULL, PRIMARY KEY(snapshotId, configVersion)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_outcomes_resolvedTimestamp " +
                        "ON snr_outcomes (resolvedTimestamp)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_signals (
                        signalKey TEXT NOT NULL, engineId TEXT NOT NULL, engineVersion TEXT NOT NULL,
                        modelVersion TEXT NOT NULL, configVersion TEXT NOT NULL, provider TEXT NOT NULL,
                        symbol TEXT NOT NULL, timeframe TEXT NOT NULL, zoneId TEXT NOT NULL,
                        encounterId TEXT NOT NULL, setup TEXT NOT NULL, style TEXT NOT NULL,
                        direction TEXT NOT NULL, timestamp INTEGER NOT NULL, entry REAL NOT NULL,
                        stopLoss REAL NOT NULL, takeProfit REAL NOT NULL, atr REAL NOT NULL,
                        evidence INTEGER NOT NULL, zoneLower REAL NOT NULL, zoneUpper REAL NOT NULL,
                        pattern TEXT NOT NULL, originTimeframe TEXT NOT NULL, reasons TEXT NOT NULL,
                        origin TEXT NOT NULL, recordedAt INTEGER NOT NULL, alertedAt INTEGER,
                        PRIMARY KEY(signalKey)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_signals_provider_symbol_timeframe_origin_timestamp " +
                        "ON snr_signals (provider, symbol, timeframe, origin, timestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_signals_origin_timestamp " +
                        "ON snr_signals (origin, timestamp)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_signal_results (
                        signalKey TEXT NOT NULL, exit TEXT NOT NULL, fillTimestamp INTEGER, fillPrice REAL,
                        exitTimestamp INTEGER, exitPrice REAL, grossR REAL, bars INTEGER NOT NULL,
                        PRIMARY KEY(signalKey)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_versions (
                        configVersion TEXT NOT NULL, engineVersion TEXT NOT NULL,
                        modelVersion TEXT NOT NULL, configJson TEXT NOT NULL, firstUsedAt INTEGER NOT NULL,
                        PRIMARY KEY(configVersion, engineVersion, modelVersion)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snr_reports (
                        id TEXT NOT NULL, kind TEXT NOT NULL, createdAt INTEGER NOT NULL,
                        engineVersion TEXT NOT NULL, modelVersion TEXT NOT NULL,
                        configVersion TEXT NOT NULL, dataset TEXT NOT NULL, verdict TEXT NOT NULL,
                        metrics TEXT NOT NULL, PRIMARY KEY(id)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_snr_reports_createdAt " +
                        "ON snr_reports (createdAt)"
                )
            }
        }

        val MIGRATIONS = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
        )
    }
}
