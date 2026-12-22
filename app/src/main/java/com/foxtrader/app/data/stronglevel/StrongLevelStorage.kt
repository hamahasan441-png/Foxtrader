package com.foxtrader.app.data.stronglevel

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import com.foxtrader.app.domain.usecase.stronglevel.ExitReason
import com.foxtrader.app.domain.usecase.stronglevel.LevelSource
import com.foxtrader.app.domain.usecase.stronglevel.RawM1Candle
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLitMarks
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelScanHistory
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignalHistory
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignalStore
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSnapshotStore
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelStrategy
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelV2Result
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * File-backed persistence for the Strong Level indicator:
 * - engine snapshots (levels, POIs, signals, partial bars) per symbol
 * - deduplicated signal records per symbol (plain line format, no extra dependency)
 * - raw closed M1 history used to rebuild the 75-day window without refetching it
 *
 * Files are keyed by symbol and data provider so a provider switch never mixes
 * two price feeds into one engine state.
 *
 * Runs on the caller's background dispatcher.
 */
@Singleton
class StrongLevelStorage
    @Inject
    constructor(
        @ApplicationContext context: Context,
        private val appPreferences: AppPreferences,
    ) : StrongLevelSnapshotStore, StrongLevelSignalStore {
        private val dir: File = File(context.filesDir, "stronglevel").apply { mkdirs() }
        private val signalCache = HashMap<String, LinkedHashMap<String, StrongLevelSignal>>()

        data class CachedHistory(
            val candles: List<RawM1Candle>,
            val exhausted: Boolean,
        )

        private fun providerTag(): String = appPreferences.dataProvider.value.name.lowercase(Locale.ROOT)

        private fun snapshotFile(symbol: String): File =
            File(dir, "snapshot_${symbol.uppercase()}_${providerTag()}.bin")

        private fun signalsFile(symbol: String): File =
            File(dir, "signals_${symbol.uppercase()}_${providerTag()}.txt")

        private fun historyFile(symbol: String): File =
            File(dir, "history_${symbol.uppercase()}_${providerTag()}.bin")

        private fun cacheKey(symbol: String): String = "${symbol.uppercase()}_${providerTag()}"

        override fun load(symbol: String): ByteArray? {
            val file = snapshotFile(symbol)
            return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
        }

        override fun save(symbol: String, bytes: ByteArray) {
            val file = snapshotFile(symbol)
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(bytes)
                    tmp.delete()
                }
            }
        }

        /** Raw M1 history saved by the last history build, or null when absent/corrupt. */
        fun loadHistory(symbol: String): CachedHistory? {
            val file = historyFile(symbol)
            if (!file.isFile) return null
            return runCatching { parseHistory(file) }.getOrNull()
        }

        fun saveHistory(symbol: String, candles: List<RawM1Candle>, exhausted: Boolean) {
            if (candles.size > MAX_HISTORY_ROWS) return
            val file = historyFile(symbol)
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { output ->
                    output.writeInt(HISTORY_MAGIC)
                    output.writeInt(HISTORY_VERSION)
                    output.writeBoolean(exhausted)
                    output.writeInt(candles.size)
                    for (c in candles) {
                        output.writeLong(c.timeMs)
                        output.writeDouble(c.openBid)
                        output.writeDouble(c.highBid)
                        output.writeDouble(c.lowBid)
                        output.writeDouble(c.closeBid)
                    }
                }
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            }.onFailure { runCatching { tmp.delete() } }
        }

        private fun parseHistory(file: File): CachedHistory {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                require(input.readInt() == HISTORY_MAGIC) { "Bad Strong Level history header." }
                require(input.readInt() == HISTORY_VERSION) { "Unsupported Strong Level history version." }
                val exhausted = input.readBoolean()
                val count = input.readInt()
                require(count in 0..MAX_HISTORY_ROWS) { "Bad Strong Level history row count." }
                val out = ArrayList<RawM1Candle>(count)
                repeat(count) {
                    val t = input.readLong()
                    val o = input.readDouble()
                    val h = input.readDouble()
                    val l = input.readDouble()
                    val c = input.readDouble()
                    require(t > 0L) { "Bad Strong Level history time." }
                    require(o.isFinite() && h.isFinite() && l.isFinite() && c.isFinite()) {
                        "Bad Strong Level history price."
                    }
                    require(o > 0.0 && h > 0.0 && l > 0.0 && c > 0.0 && h >= l) {
                        "Impossible Strong Level history candle."
                    }
                    out.add(RawM1Candle(t, o, h, l, c))
                }
                return CachedHistory(out, exhausted)
            }
        }

        @Synchronized
        override fun upsert(signals: List<StrongLevelSignal>) {
            signals.groupBy { it.symbol.uppercase() }.forEach { (symbol, list) ->
                val map = signalCache.getOrPut(cacheKey(symbol)) { loadSignals(symbol) }
                var changed = false
                // Dedupe by symbol + touch minute + side; what a signal showed never changes.
                for (s in list) {
                    val old = map[s.dedupeKey]
                    val merged = if (old == null) s else StrongLevelSignalHistory.mergeRecord(old, s)
                    if (merged != old) {
                        map[s.dedupeKey] = merged
                        changed = true
                    }
                }
                if (changed) persistSignals(symbol, map)
            }
        }

        @Synchronized
        override fun all(symbol: String): List<StrongLevelSignal> {
            val key = symbol.uppercase()
            return signalCache.getOrPut(cacheKey(key)) { loadSignals(key) }.values.toList()
        }

        private fun loadSignals(symbol: String): LinkedHashMap<String, StrongLevelSignal> {
            val out = LinkedHashMap<String, StrongLevelSignal>()
            val file = signalsFile(symbol)
            if (!file.isFile) return out
            runCatching {
                file.forEachLine { line ->
                    val s = decode(line)
                    if (s != null) out.putIfAbsent(s.dedupeKey, s)
                }
            }
            return out
        }

        private fun persistSignals(symbol: String, map: Map<String, StrongLevelSignal>) {
            val file = signalsFile(symbol)
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                tmp.writeText(map.values.joinToString("\n") { encode(it) })
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }

        // Timeframe labels differ only by case (1m / 1M), so files use the enum name.
        private fun scanFile(symbol: String, timeframe: Timeframe): File =
            File(dir, "scan_${symbol.uppercase()}_${timeframe.name}_${providerTag()}.txt")

        /** Trades recorded by earlier chart scans on [timeframe], or null when there are none. */
        fun loadScan(symbol: String, timeframe: Timeframe): StrongLevelScanHistory? =
            readRecords(scanFile(symbol, timeframe), timeframe.minutes)

        fun saveScan(symbol: String, timeframe: Timeframe, history: StrongLevelScanHistory) =
            writeRecords(scanFile(symbol, timeframe), history)

        private fun v2File(symbol: String, source: String, strategy: StrongLevelStrategy): File =
            File(dir, "${strategy.name.lowercase(Locale.ROOT)}_${symbol.uppercase()}_${source}_${providerTag()}.txt")

        /** V2 trades found on the chart scan of [timeframe], or by the M1 study when it is null. */
        fun loadV2(symbol: String, timeframe: Timeframe?): StrongLevelV2Result {
            val source = timeframe?.name ?: V2_STUDY
            val minutes = timeframe?.minutes ?: 1
            return StrongLevelV2Result(
                trend = readRecords(v2File(symbol, source, StrongLevelStrategy.V2_TREND), minutes),
                lit = readRecords(v2File(symbol, source, StrongLevelStrategy.V2_LIT), minutes),
                scalp = readRecords(v2File(symbol, source, StrongLevelStrategy.V2_SCALP), minutes),
                m1 = readRecords(v2File(symbol, source, StrongLevelStrategy.V2_M1), minutes),
            )
        }

        fun saveV2(symbol: String, timeframe: Timeframe?, previous: StrongLevelV2Result, next: StrongLevelV2Result) {
            val source = timeframe?.name ?: V2_STUDY
            next.trend?.takeIf { it != previous.trend }
                ?.let { writeRecords(v2File(symbol, source, StrongLevelStrategy.V2_TREND), it) }
            next.lit?.takeIf { it != previous.lit }
                ?.let { writeRecords(v2File(symbol, source, StrongLevelStrategy.V2_LIT), it) }
            next.scalp?.takeIf { it != previous.scalp }
                ?.let { writeRecords(v2File(symbol, source, StrongLevelStrategy.V2_SCALP), it) }
            next.m1?.takeIf { it != previous.m1 }
                ?.let { writeRecords(v2File(symbol, source, StrongLevelStrategy.V2_M1), it) }
        }

        private fun readRecords(file: File, barMinutes: Int): StrongLevelScanHistory? {
            if (!file.isFile) return null
            return runCatching {
                val lines = file.readLines()
                val (from, until) = lines.first().split("|").map { it.toLong() }
                StrongLevelScanHistory(
                    signals = lines.drop(1).mapNotNull { decode(it)?.copy(barMinutes = barMinutes) },
                    coveredFromUtcMs = from,
                    coveredUntilUtcMs = until,
                )
            }.getOrNull()
        }

        private fun writeRecords(file: File, history: StrongLevelScanHistory) {
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                val header = "${history.coveredFromUtcMs}|${history.coveredUntilUtcMs}"
                tmp.writeText((listOf(header) + history.signals.map { encode(it) }).joinToString("\n"))
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }

        private fun encode(s: StrongLevelSignal): String = listOf(
            s.symbol, s.timeUtcMs.toString(), s.side.name, s.level.toString(), s.source.name,
            s.pivotTimeUtcMs.toString(), s.atr.toString(), s.poiDistanceAtr?.toString() ?: "",
            s.status.name, s.entry.toString(), s.sl.toString(), s.tp.toString(), s.taken.toString(),
            s.exitTimeUtcMs?.toString() ?: "", s.exitPrice?.toString() ?: "", s.exitReason?.name ?: "",
            s.rGross?.toString() ?: "", s.late.toString(),
        ).plus(encodeV2(s)).joinToString("|")

        /** V1 lines keep their original 18 columns. */
        private fun encodeV2(s: StrongLevelSignal): List<String> {
            if (s.strategy == StrongLevelStrategy.V1) return emptyList()
            val lit = s.lit ?: return listOf(s.strategy.name)
            return listOf(
                s.strategy.name, lit.breakTimeUtcMs.toString(), lit.idmTimeUtcMs.toString(),
                lit.idmPrice.toString(), lit.sweepTimeUtcMs.toString(),
            )
        }

        private fun decodeLit(p: List<String>): StrongLevelLitMarks? =
            if (p.size < 23) null else StrongLevelLitMarks(p[19].toLong(), p[20].toLong(), p[21].toDouble(), p[22].toLong())

        private fun decode(line: String): StrongLevelSignal? {
            val p = line.split("|")
            if (p.size < 18) return null
            return runCatching {
                StrongLevelSignal(
                    symbol = p[0],
                    timeUtcMs = p[1].toLong(),
                    side = SignalSide.valueOf(p[2]),
                    level = p[3].toDouble(),
                    source = LevelSource.valueOf(p[4]),
                    pivotTimeUtcMs = p[5].toLong(),
                    atr = p[6].toDouble(),
                    poiDistanceAtr = p[7].toDoubleOrNull(),
                    status = SignalStatus.valueOf(p[8]),
                    entry = p[9].toDouble(),
                    sl = p[10].toDouble(),
                    tp = p[11].toDouble(),
                    taken = p[12].toBoolean(),
                    exitTimeUtcMs = p[13].toLongOrNull(),
                    exitPrice = p[14].toDoubleOrNull(),
                    exitReason = p[15].takeIf { it.isNotEmpty() }?.let { ExitReason.valueOf(it) },
                    rGross = p[16].toDoubleOrNull(),
                    late = p[17].toBoolean(),
                    strategy = p.getOrNull(18)?.let { StrongLevelStrategy.valueOf(it) } ?: StrongLevelStrategy.V1,
                    lit = decodeLit(p),
                )
            }.getOrNull()
        }

        private companion object {
            const val HISTORY_MAGIC = 0x534C4831 // "SLH1"
            const val HISTORY_VERSION = 1
            const val V2_STUDY = "study"
            const val MAX_HISTORY_ROWS = 200_000
        }
    }

/** Persistent settings for the Strong Level indicator. */
@Singleton
class StrongLevelSettingsStore
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) {
        private val prefs: SharedPreferences =
            context.getSharedPreferences("strong_level_settings", Context.MODE_PRIVATE)
        private val _settings = MutableStateFlow(read())
        val settings: StateFlow<StrongLevelSettings> = _settings.asStateFlow()

        fun update(transform: (StrongLevelSettings) -> StrongLevelSettings) {
            val next = transform(_settings.value)
            _settings.value = next
            prefs.edit()
                .putBoolean(KEY_ENABLED, next.enabled)
                .putString(KEY_SYMBOLS, next.symbols.joinToString(",") { it.symbol })
                .putBoolean(KEY_PREPARE, next.prepareNotifications)
                .putBoolean(KEY_SIGNAL, next.signalNotifications)
                .putBoolean(KEY_CLOSED, next.closedNotifications)
                .putBoolean(KEY_OVERLAY_LEVELS, next.overlayLevels)
                .putBoolean(KEY_OVERLAY_POIS, next.overlayPois)
                .putBoolean(KEY_OVERLAY_SIGNALS, next.overlaySignals)
                .putBoolean(KEY_OVERLAY_V2, next.overlayV2)
                .putBoolean(KEY_OVERLAY_SCALP, next.overlayScalp)
                .putBoolean(KEY_OVERLAY_M1, next.overlayM1)
                .apply()
        }

        private fun read(): StrongLevelSettings {
            val symbols = prefs.getString(KEY_SYMBOLS, null)
                ?.split(",")
                ?.mapNotNull { StrongLevelSymbol.fromSymbol(it.trim()) }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?: setOf(StrongLevelSymbol.XAUUSD)
            return StrongLevelSettings(
                enabled = prefs.getBoolean(KEY_ENABLED, true),
                symbols = symbols,
                prepareNotifications = prefs.getBoolean(KEY_PREPARE, true),
                signalNotifications = prefs.getBoolean(KEY_SIGNAL, true),
                closedNotifications = prefs.getBoolean(KEY_CLOSED, true),
                overlayLevels = prefs.getBoolean(KEY_OVERLAY_LEVELS, true),
                overlayPois = prefs.getBoolean(KEY_OVERLAY_POIS, true),
                overlaySignals = prefs.getBoolean(KEY_OVERLAY_SIGNALS, true),
                overlayV2 = prefs.getBoolean(KEY_OVERLAY_V2, true),
                overlayScalp = prefs.getBoolean(KEY_OVERLAY_SCALP, true),
                overlayM1 = prefs.getBoolean(KEY_OVERLAY_M1, true),
            )
        }

        private companion object {
            const val KEY_ENABLED = "enabled"
            const val KEY_SYMBOLS = "symbols"
            const val KEY_PREPARE = "prepare_notifications"
            const val KEY_SIGNAL = "signal_notifications"
            const val KEY_CLOSED = "closed_notifications"
            const val KEY_OVERLAY_LEVELS = "overlay_levels"
            const val KEY_OVERLAY_POIS = "overlay_pois"
            const val KEY_OVERLAY_SIGNALS = "overlay_signals"
            const val KEY_OVERLAY_V2 = "overlay_v2"
            const val KEY_OVERLAY_SCALP = "overlay_scalp"
            const val KEY_OVERLAY_M1 = "overlay_m1"
        }
    }
