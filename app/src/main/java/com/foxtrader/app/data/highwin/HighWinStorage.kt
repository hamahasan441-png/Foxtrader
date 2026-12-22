package com.foxtrader.app.data.highwin

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.usecase.highwin.HighWinExit
import com.foxtrader.app.domain.usecase.highwin.HighWinHistory
import com.foxtrader.app.domain.usecase.highwin.HighWinMode
import com.foxtrader.app.domain.usecase.highwin.HighWinSettings
import com.foxtrader.app.domain.usecase.highwin.HighWinSymbolSettings
import com.foxtrader.app.domain.usecase.highwin.HighWinTrade
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelLotSize
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Recorded High Win trades, one text file per mode, symbol and data provider,
 * so shown trades stay after their candles are gone and two price feeds never mix.
 */
@Singleton
class HighWinStorage
    @Inject
    constructor(@ApplicationContext context: Context) {
        private val dir = File(context.filesDir, "highwin").apply { mkdirs() }

        private fun file(mode: HighWinMode, symbol: String, provider: DataProvider): File =
            File(dir, "${mode.name}_${URLEncoder.encode(symbol, "UTF-8")}_${provider.name}.txt")

        fun load(mode: HighWinMode, symbol: String, provider: DataProvider): HighWinHistory? {
            val file = file(mode, symbol, provider)
            if (!file.isFile) return null
            return runCatching {
                val lines = file.readLines()
                val (from, until) = lines.first().split("|").map { it.toLong() }
                HighWinHistory(lines.drop(1).map { decode(mode, it) }, from, until)
            }.getOrNull()
        }

        fun save(mode: HighWinMode, symbol: String, provider: DataProvider, history: HighWinHistory) {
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

        private fun encode(t: HighWinTrade): String = listOf(
            t.side.name, t.timeUtcMs, t.entry, t.stop, t.target, t.halfTarget, t.halfTimeUtcMs,
            t.exitTimeUtcMs, t.exitPrice, t.exit?.name, t.r,
        ).joinToString("|") { it?.toString().orEmpty() }

        private fun decode(mode: HighWinMode, line: String): HighWinTrade {
            val p = line.split("|")
            return HighWinTrade(
                mode = mode,
                side = SignalSide.valueOf(p[0]),
                timeUtcMs = p[1].toLong(),
                entry = p[2].toDouble(),
                stop = p[3].toDouble(),
                target = p[4].toDoubleOrNull(),
                halfTarget = p[5].toDoubleOrNull(),
                halfTimeUtcMs = p[6].toLongOrNull(),
                exitTimeUtcMs = p[7].toLongOrNull(),
                exitPrice = p[8].toDoubleOrNull(),
                exit = p[9].takeIf { it.isNotEmpty() }?.let { HighWinExit.valueOf(it) },
                r = p[10].toDoubleOrNull(),
            )
        }
    }

/** Persistent settings of the High Win indicator. */
@Singleton
class HighWinSettingsStore
    @Inject
    constructor(@ApplicationContext context: Context) {
        private val prefs: SharedPreferences = context.getSharedPreferences("high_win_settings", Context.MODE_PRIVATE)
        private val _settings = MutableStateFlow(read())
        val settings: StateFlow<HighWinSettings> = _settings.asStateFlow()

        fun update(transform: (HighWinSettings) -> HighWinSettings) {
            val next = transform(_settings.value)
            _settings.value = next
            prefs.edit()
                .putStringSet(KEY_MODES, next.modes.mapTo(HashSet()) { it.name })
                .putString(KEY_BALANCE, next.balance.toString())
                .putString(KEY_RISK, next.riskPercent.toString())
                .putString(KEY_CURRENCY, next.accountCurrency)
                .putStringSet(KEY_SYMBOLS, next.symbols.mapTo(HashSet()) { (symbol, s) -> encode(symbol, s) })
                .apply()
        }

        private fun read(): HighWinSettings {
            val d = HighWinSettings()
            return HighWinSettings(
                modes = prefs.getStringSet(KEY_MODES, null)
                    ?.mapNotNull { name -> HighWinMode.entries.firstOrNull { it.name == name } }?.toSet() ?: d.modes,
                balance = prefs.getString(KEY_BALANCE, null)?.toDoubleOrNull() ?: d.balance,
                riskPercent = prefs.getString(KEY_RISK, null)?.toDoubleOrNull() ?: StrongLevelLotSize.DEFAULT_RISK_PERCENT,
                accountCurrency = prefs.getString(KEY_CURRENCY, null) ?: d.accountCurrency,
                symbols = prefs.getStringSet(KEY_SYMBOLS, null).orEmpty().mapNotNull { decode(it) }.toMap(),
            )
        }

        private fun encode(symbol: String, s: HighWinSymbolSettings): String =
            listOf(s.cost, s.contractSize, s.quoteRate).joinToString("|", postfix = "|$symbol") { it?.toString().orEmpty() }

        private fun decode(line: String): Pair<String, HighWinSymbolSettings>? {
            // The symbol comes last, because it may hold any character.
            val p = line.split("|", limit = 4)
            if (p.size < 4) return null
            return p[3] to HighWinSymbolSettings(p[0].toDoubleOrNull() ?: 0.0, p[1].toDoubleOrNull(), p[2].toDoubleOrNull())
        }

        private companion object {
            const val KEY_MODES = "modes"
            const val KEY_BALANCE = "balance"
            const val KEY_RISK = "risk_percent"
            const val KEY_CURRENCY = "account_currency"
            const val KEY_SYMBOLS = "symbols"
        }
    }
