package com.foxtrader.app.data.stronglevel

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.domain.usecase.stronglevel.ExitReason
import com.foxtrader.app.domain.usecase.stronglevel.LevelSource
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.SignalStatus
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSettings
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignalStore
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSnapshotStore
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSymbol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * File-backed persistence for the Strong Level indicator:
 * - engine snapshots (levels, POIs, signals, partial bars) per symbol
 * - deduplicated signal records per symbol (plain line format, no extra dependency)
 *
 * Runs on the caller's background dispatcher.
 */
@Singleton
class StrongLevelStorage
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : StrongLevelSnapshotStore, StrongLevelSignalStore {
        private val dir: File = File(context.filesDir, "stronglevel").apply { mkdirs() }
        private val signalCache = HashMap<String, LinkedHashMap<String, StrongLevelSignal>>()

        override fun load(symbol: String): ByteArray? {
            val file = File(dir, "snapshot_${symbol.uppercase()}.bin")
            return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
        }

        override fun save(symbol: String, bytes: ByteArray) {
            val file = File(dir, "snapshot_${symbol.uppercase()}.bin")
            val tmp = File(dir, "snapshot_${symbol.uppercase()}.tmp")
            runCatching {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(bytes)
                    tmp.delete()
                }
            }
        }

        @Synchronized
        override fun upsert(signals: List<StrongLevelSignal>) {
            signals.groupBy { it.symbol.uppercase() }.forEach { (symbol, list) ->
                val map = signalCache.getOrPut(symbol) { loadSignals(symbol) }
                val before = map.keys.toSet()
                // Dedupe by symbol + touch minute + side; frozen entry/SL/TP never change.
                for (s in list) {
                    val old = map[s.dedupeKey]
                    map[s.dedupeKey] = if (old == null) {
                        s
                    } else {
                        old.copy(
                            taken = old.taken || s.taken,
                            exitTimeUtcMs = s.exitTimeUtcMs ?: old.exitTimeUtcMs,
                            exitPrice = s.exitPrice ?: old.exitPrice,
                            exitReason = s.exitReason ?: old.exitReason,
                            rGross = s.rGross ?: old.rGross,
                            late = old.late || s.late,
                        )
                    }
                }
                if (map.keys != before || signals.isNotEmpty()) persistSignals(symbol, map)
            }
        }

        @Synchronized
        override fun all(symbol: String): List<StrongLevelSignal> {
            val key = symbol.uppercase()
            return signalCache.getOrPut(key) { loadSignals(key) }.values.toList()
        }

        private fun loadSignals(symbol: String): LinkedHashMap<String, StrongLevelSignal> {
            val out = LinkedHashMap<String, StrongLevelSignal>()
            val file = File(dir, "signals_$symbol.txt")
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
            val file = File(dir, "signals_$symbol.txt")
            runCatching { file.writeText(map.values.joinToString("\n") { encode(it) }) }
        }

        private fun encode(s: StrongLevelSignal): String = listOf(
            s.symbol, s.timeUtcMs.toString(), s.side.name, s.level.toString(), s.source.name,
            s.pivotTimeUtcMs.toString(), s.atr.toString(), s.poiDistanceAtr?.toString() ?: "",
            s.status.name, s.entry.toString(), s.sl.toString(), s.tp.toString(), s.taken.toString(),
            s.exitTimeUtcMs?.toString() ?: "", s.exitPrice?.toString() ?: "", s.exitReason?.name ?: "",
            s.rGross?.toString() ?: "", s.late.toString(),
        ).joinToString("|")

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
                )
            }.getOrNull()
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
        }
    }
