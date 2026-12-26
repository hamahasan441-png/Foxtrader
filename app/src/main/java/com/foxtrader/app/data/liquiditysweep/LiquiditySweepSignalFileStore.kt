package com.foxtrader.app.data.liquiditysweep

import android.content.Context
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.liquiditysweep.LevelSource
import com.foxtrader.app.domain.usecase.liquiditysweep.SweepSignalRecord
import com.foxtrader.app.domain.usecase.liquiditysweep.SweepSignalStore
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepEntryType
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the Liquidity Sweep arrows the chart has shown, one small text file per
 * series, so they are still there after the app restarts.
 *
 * One record per line, tab separated. A line that does not parse is skipped
 * rather than failing the whole file. Runs on the caller's background dispatcher.
 */
@Singleton
class LiquiditySweepSignalFileStore
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : SweepSignalStore {
        private val dir: File = File(context.filesDir, "liquiditysweep").apply { mkdirs() }

        @Synchronized
        override fun load(series: String): List<SweepSignalRecord> {
            val file = fileFor(series)
            if (!file.isFile) return emptyList()
            return runCatching { file.readLines().mapNotNull(::decode) }.getOrDefault(emptyList())
        }

        @Synchronized
        override fun save(series: String, records: List<SweepSignalRecord>) {
            val file = fileFor(series)
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                tmp.writeText(records.joinToString("\n", transform = ::encode))
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            }.onFailure { runCatching { tmp.delete() } }
        }

        private fun fileFor(series: String): File =
            File(dir, "signals_${series.replace(Regex("[^A-Za-z0-9_.-]"), "_")}.tsv")

        companion object {
            private const val VERSION = "v1"

            fun encode(r: SweepSignalRecord): String = listOf(
                VERSION,
                r.id,
                r.timestamp,
                r.sweepTimestamp,
                r.direction.name,
                r.entry,
                r.stop,
                r.target,
                r.entryType.name,
                r.levelSource.name,
                r.levelTimeframe.name,
                r.levelPrice,
                if (r.seenLive) "1" else "0",
                r.label,
            ).joinToString("\t") { it.toString().replace('\t', ' ').replace('\n', ' ') }

            fun decode(line: String): SweepSignalRecord? = runCatching {
                val f = line.split('\t')
                if (f.size != 14 || f[0] != VERSION) return null
                val record = SweepSignalRecord(
                    id = f[1],
                    timestamp = f[2].toLong(),
                    sweepTimestamp = f[3].toLong(),
                    direction = Direction.valueOf(f[4]),
                    entry = f[5].toDouble(),
                    stop = f[6].toDouble(),
                    target = f[7].toDouble(),
                    entryType = SweepEntryType.valueOf(f[8]),
                    levelSource = LevelSource.valueOf(f[9]),
                    levelTimeframe = Timeframe.valueOf(f[10]),
                    levelPrice = f[11].toDouble(),
                    seenLive = f[12] == "1",
                    label = f[13],
                )
                val sane = record.timestamp > 0L &&
                    listOf(record.entry, record.stop, record.target, record.levelPrice).all { it.isFinite() && it > 0.0 }
                record.takeIf { sane }
            }.getOrNull()
        }
    }
