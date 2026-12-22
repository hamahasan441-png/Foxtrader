package com.foxtrader.app.data.sweephunter

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.sweephunter.SweepExit
import com.foxtrader.app.domain.usecase.sweephunter.SweepHistory
import com.foxtrader.app.domain.usecase.sweephunter.SweepMode
import com.foxtrader.app.domain.usecase.sweephunter.SweepTrade
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/** Recorded Sweep Hunter trades, one text file per mode, symbol and data provider, and which modes are shown. */
@Singleton
class SweepHunterStorage
    @Inject
    constructor(@ApplicationContext context: Context) {
        private val dir = File(context.filesDir, "sweephunter").apply { mkdirs() }
        private val prefs: SharedPreferences = context.getSharedPreferences("sweep_hunter_settings", Context.MODE_PRIVATE)
        private val _modes = MutableStateFlow(readModes())
        val modes: StateFlow<Set<SweepMode>> = _modes.asStateFlow()

        fun setModes(modes: Set<SweepMode>) {
            _modes.value = modes
            prefs.edit().putStringSet(KEY_MODES, modes.mapTo(HashSet()) { it.name }).apply()
        }

        private fun readModes(): Set<SweepMode> {
            val saved = prefs.getStringSet(KEY_MODES, null) ?: return SweepMode.entries.toSet()
            return SweepMode.entries.filter { it.name in saved }.toSet()
        }

        private fun file(mode: SweepMode, symbol: String, provider: DataProvider): File =
            File(dir, "${mode.name}_${URLEncoder.encode(symbol, "UTF-8")}_${provider.name}.txt")

        fun load(mode: SweepMode, symbol: String, provider: DataProvider): SweepHistory? {
            val file = file(mode, symbol, provider)
            if (!file.isFile) return null
            return runCatching {
                val lines = file.readLines()
                val (from, until) = lines.first().split("|").map { it.toLong() }
                SweepHistory(lines.drop(1).map { decode(mode, it) }, from, until)
            }.getOrNull()
        }

        fun save(mode: SweepMode, symbol: String, provider: DataProvider, history: SweepHistory) {
            val file = file(mode, symbol, provider)
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                val header = "${history.coveredFromUtcMs}|${history.coveredUntilUtcMs}"
                tmp.writeText((listOf(header) + history.trades.map { encode(it) }).joinToString("\n"))
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }

        private fun encode(t: SweepTrade): String = listOf(
            t.side.name, t.level, t.levelTimeUtcMs, t.sweepTimeUtcMs, t.sweepCandles, t.extreme,
            t.timeUtcMs, t.entry, t.stop, t.exitTimeUtcMs, t.exitPrice, t.exit?.name, t.r,
        ).joinToString("|") { it?.toString().orEmpty() }

        private fun decode(mode: SweepMode, line: String): SweepTrade {
            val p = line.split("|").iterator()
            return SweepTrade(
                mode = mode,
                side = SignalSide.valueOf(p.next()),
                level = p.next().toDouble(),
                levelTimeUtcMs = p.next().toLong(),
                sweepTimeUtcMs = p.next().toLong(),
                sweepCandles = p.next().toInt(),
                extreme = p.next().toDouble(),
                timeUtcMs = p.next().toLong(),
                entry = p.next().toDouble(),
                stop = p.next().toDouble(),
                exitTimeUtcMs = p.next().toLongOrNull(),
                exitPrice = p.next().toDoubleOrNull(),
                exit = p.next().takeIf { it.isNotEmpty() }?.let { SweepExit.valueOf(it) },
                r = p.next().toDoubleOrNull(),
            )
        }

        private companion object {
            const val KEY_MODES = "modes"
        }
    }
