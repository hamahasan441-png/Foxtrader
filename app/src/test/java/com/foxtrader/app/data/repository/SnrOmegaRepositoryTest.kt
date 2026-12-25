package com.foxtrader.app.data.repository

import com.foxtrader.app.data.local.dao.SnrOmegaDao
import com.foxtrader.app.data.local.entity.SnrEncounterEntity
import com.foxtrader.app.data.local.entity.SnrOutcomeEntity
import com.foxtrader.app.data.local.entity.SnrReportEntity
import com.foxtrader.app.data.local.entity.SnrSignalEntity
import com.foxtrader.app.data.local.entity.SnrSignalResultEntity
import com.foxtrader.app.data.local.entity.SnrSnapshotEntity
import com.foxtrader.app.data.local.entity.SnrVersionEntity
import com.foxtrader.app.data.local.entity.SnrZoneEntity
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.repository.SnrReportKind
import com.foxtrader.app.domain.usecase.snromega.SnrFixtures
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Storage rules, with a DAO that behaves like the annotated one: REPLACE for
 * zones and encounters, IGNORE for everything that is a record. The SQL itself
 * is checked by scripts/verify_room_migrations.py.
 */
class SnrOmegaRepositoryTest {

    internal class FakeDao : SnrOmegaDao {
        val zones = LinkedHashMap<Pair<String, String>, SnrZoneEntity>()
        val encounters = LinkedHashMap<Pair<String, String>, SnrEncounterEntity>()
        val snapshots = LinkedHashMap<Pair<String, String>, SnrSnapshotEntity>()
        val outcomes = LinkedHashMap<Pair<String, String>, SnrOutcomeEntity>()
        val signals = LinkedHashMap<String, SnrSignalEntity>()
        val results = LinkedHashMap<String, SnrSignalResultEntity>()
        val versions = LinkedHashMap<String, SnrVersionEntity>()
        val reports = LinkedHashMap<String, SnrReportEntity>()
        var saves = 0

        override suspend fun replaceZones(rows: List<SnrZoneEntity>) = rows.forEach { zones[it.id to it.configVersion] = it }
        override suspend fun replaceEncounters(rows: List<SnrEncounterEntity>) =
            rows.forEach { encounters[it.id to it.configVersion] = it }
        override suspend fun addSnapshots(rows: List<SnrSnapshotEntity>) =
            rows.forEach { snapshots.putIfAbsent(it.id to it.configVersion, it) }
        override suspend fun addOutcomes(rows: List<SnrOutcomeEntity>) =
            rows.forEach { outcomes.putIfAbsent(it.snapshotId to it.configVersion, it) }
        override suspend fun addSignals(rows: List<SnrSignalEntity>) = rows.forEach { signals.putIfAbsent(it.signalKey, it) }
        override suspend fun addResults(rows: List<SnrSignalResultEntity>) =
            rows.forEach { results.putIfAbsent(it.signalKey, it) }
        override suspend fun addVersion(row: SnrVersionEntity) {
            saves++
            versions.putIfAbsent(row.configVersion, row)
        }
        override suspend fun addReport(row: SnrReportEntity) { reports.putIfAbsent(row.id, row) }
        override suspend fun reports(limit: Int) = reports.values.sortedByDescending { it.createdAt }.take(limit)
        override suspend fun liveSignals(provider: String, symbol: String, timeframe: String, since: Long, limit: Int) =
            signals.values.filter {
                it.provider == provider && it.symbol == symbol && it.timeframe == timeframe &&
                    it.origin == "LIVE" && it.timestamp >= since
            }.sortedByDescending { it.timestamp }.take(limit)
        override suspend fun resultsFor(keys: List<String>) = keys.mapNotNull { results[it] }
        override suspend fun claimAlert(key: String, since: Long, now: Long): Int {
            val row = signals[key]?.takeIf { it.origin == "LIVE" } ?: return 0
            val told = signals.values.any {
                it.alertedAt != null && it.zoneId == row.zoneId && it.direction == row.direction && it.timestamp >= since
            }
            if (told) return 0
            signals[key] = row.copy(alertedAt = now)
            return 1
        }
        override suspend fun pruneZones(keep: Int) = Unit
        override suspend fun pruneEncounters(keep: Int) = Unit
        override suspend fun pruneSnapshots(keep: Int) = Unit
        override suspend fun pruneOutcomes() = Unit
        override suspend fun pruneSignals(keep: Int) = Unit
        override suspend fun pruneResults() = Unit
    }

    private val config = SnrFixtures.chartOnly
    private val dao = FakeDao()
    private val confirmed = SnrFixtures.withSupport().walk(104.0).walk(97.5)
        .bar(97.5, 97.6, 96.8, 97.4).bar(97.4, 98.9, 97.3, 98.8)
    private val analysis = SnrFixtures.run(confirmed)
    private val signal = analysis.signals.single()
    private val now = signal.timestamp + 2 * SnrFixtures.M5

    /** What a restarted app has: an empty memory and the same database. */
    private fun fresh() = SnrOmegaRepositoryImpl(dao)

    @Test
    fun `the same analysis is stored once, also after a restart`() = runTest {
        val repository = fresh()
        repository.save(analysis, config, signal, now)
        val snapshots = dao.snapshots.toMap()
        val signals = dao.signals.toMap()
        assertTrue(snapshots.isNotEmpty() && dao.zones.isNotEmpty() && dao.encounters.isNotEmpty())

        repository.save(analysis, config, signal, now)
        assertEquals("an unchanged series is not written again", 1, dao.saves)
        fresh().save(analysis, config, null, now + 1)
        assertEquals(2, dao.saves)
        assertEquals(snapshots, dao.snapshots)
        assertEquals("reloaded as history, it stays the live signal it was", signals, dao.signals)
        assertEquals("LIVE", dao.signals.values.single().origin)
    }

    @Test
    fun `new bars add to the record and settle what was open`() = runTest {
        val repository = fresh()
        repository.save(analysis, config, signal, now)
        assertTrue(dao.results.isEmpty())
        val snapshots = dao.snapshots.toMap()

        val later = SnrFixtures.run(confirmed.walk(103.0))
        repository.save(later, config, null, now + 1)
        assertEquals(SnrExit.TARGET.name, dao.results.values.single().exit)
        snapshots.forEach { (id, row) -> assertEquals("a prediction is never rewritten", row, dao.snapshots[id]) }
        assertEquals(later.encounters.size, dao.encounters.size)
        later.encounters.forEach { assertEquals(it.reactionAtr, dao.encounters[it.id to config.version()]?.reactionAtr) }
    }

    @Test
    fun `other settings add their own rows and leave the old ones`() = runTest {
        fresh().save(analysis, config, signal, now)
        val before = dao.snapshots.toMap()
        val stricter = config.copy(stopBufferAtr = 0.5)
        fresh().save(SnrFixtures.run(confirmed, stricter), stricter, null, now)
        assertEquals(2, dao.versions.size)
        assertEquals(2, dao.signals.size)
        assertEquals(before, dao.snapshots.filterKeys { it.second == config.version() })
        assertEquals(1, fresh().liveSignals("TEST", "XAUUSD", Timeframe.M5, 0L).size)
    }

    @Test
    fun `one signal is announced once, whatever restarts or settings change`() = runTest {
        val spacing = 12 * SnrFixtures.M5
        val repository = fresh()
        assertFalse("not stored yet", repository.claimAlert(signal, spacing, now))
        repository.save(analysis, config, signal, now)
        assertTrue(repository.claimAlert(signal, spacing, now))
        assertFalse(fresh().claimAlert(signal, spacing, now))

        val stricter = config.copy(stopBufferAtr = 0.5)
        val again = SnrFixtures.run(confirmed, stricter)
        fresh().save(again, stricter, again.signals.single(), now)
        assertFalse(fresh().claimAlert(again.signals.single(), spacing, now))
    }

    @Test
    fun `a reconstructed signal can never be announced`() = runTest {
        val repository = fresh()
        repository.save(analysis, config, liveSignal = null, nowMillis = now)
        assertEquals("HISTORICAL", dao.signals.values.single().origin)
        assertFalse(repository.claimAlert(signal, 0L, now))
        assertTrue(repository.liveSignals("TEST", "XAUUSD", Timeframe.M5, 0L).isEmpty())
    }

    @Test
    fun `contact values are stored only with contact snapshots`() = runTest {
        fresh().save(analysis, config, signal, now)
        val (before, after) = dao.snapshots.values.partition { it.stage.startsWith("APPROACH") }
        assertTrue(before.isNotEmpty() && after.isNotEmpty())
        assertTrue(before.none { "penetrationAtr" in it.features })
        assertTrue(after.all { "penetrationAtr" in it.features })
        assertTrue(dao.snapshots.values.none { "NaN" in it.features || it.features.isBlank() })
    }

    @Test
    fun `reports survive the round trip, failed experiments included`() = runTest {
        val report = SnrReport(
            "r1", SnrReportKind.EXPERIMENT, 5L, "e", "m", SnrOmegaConfig().version(), "XAUUSD M5", "REJECTED",
            mapOf("netR" to -0.039, "trades" to 70.0),
        )
        fresh().addReport(report)
        fresh().addReport(report.copy(verdict = "changed later"))
        assertEquals(listOf(report), fresh().reports())
    }
}
