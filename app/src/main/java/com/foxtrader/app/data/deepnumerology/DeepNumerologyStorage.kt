package com.foxtrader.app.data.deepnumerology

import android.content.Context
import android.content.SharedPreferences
import com.foxtrader.app.domain.model.DataProvider
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyArchive
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyCodec
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologySettings
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyResearchLoop
import com.foxtrader.app.domain.usecase.deepnumerology.ResearchReport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent records of Deep Numerology: settings, the immutable signal and
 * forecast archive, and the last research report, per symbol, timeframe and
 * provider. Writes are atomic (temp file + rename) so a crash cannot leave a
 * half-written archive.
 */
@Singleton
class DeepNumerologyStorage
    @Inject
    constructor(@ApplicationContext context: Context) {
        private val dir = File(context.filesDir, "deepnumerology").apply { mkdirs() }
        private val prefs: SharedPreferences = context.getSharedPreferences("deep_numerology_settings", Context.MODE_PRIVATE)
        private val _settings = MutableStateFlow(DeepNumerologyCodec.decodeSettings(prefs.getString(KEY_SETTINGS, null)))
        val settings: StateFlow<DeepNumerologySettings> = _settings.asStateFlow()

        fun updateSettings(transform: (DeepNumerologySettings) -> DeepNumerologySettings): DeepNumerologySettings {
            val next = transform(_settings.value).sanitized()
            _settings.value = next
            prefs.edit().putString(KEY_SETTINGS, DeepNumerologyCodec.encodeSettings(next)).apply()
            return next
        }

        fun load(symbol: String, timeframe: String, provider: DataProvider): DeepNumerologyArchive {
            val file = archiveFile(symbol, timeframe, provider)
            if (!file.isFile) return DeepNumerologyArchive()
            return runCatching { DeepNumerologyCodec.decodeArchive(file.readText()) }.getOrDefault(DeepNumerologyArchive())
        }

        fun save(symbol: String, timeframe: String, provider: DataProvider, archive: DeepNumerologyArchive) {
            write(archiveFile(symbol, timeframe, provider), DeepNumerologyCodec.encodeArchive(archive))
        }

        fun loadResearch(symbol: String, timeframe: String, provider: DataProvider): ResearchReport? {
            val file = researchFile(symbol, timeframe, provider)
            if (!file.isFile) return null
            return runCatching { DeepNumerologyCodec.decodeResearch(file.readText()) }.getOrNull()
        }

        fun saveResearch(symbol: String, timeframe: String, provider: DataProvider, report: ResearchReport) {
            write(researchFile(symbol, timeframe, provider), DeepNumerologyCodec.encodeResearch(report))
        }

        fun loadNegativeKnowledge(symbol: String, timeframe: String, provider: DataProvider): NumerologyResearchLoop.NegativeKnowledgeRegistry {
            val file = negativeFile(symbol, timeframe, provider)
            if (!file.isFile) return NumerologyResearchLoop.NegativeKnowledgeRegistry()
            return runCatching { NumerologyResearchLoop.decodeNegativeKnowledge(file.readText()) }
                .getOrDefault(NumerologyResearchLoop.NegativeKnowledgeRegistry())
        }

        fun saveNegativeKnowledge(symbol: String, timeframe: String, provider: DataProvider, registry: NumerologyResearchLoop.NegativeKnowledgeRegistry) {
            write(negativeFile(symbol, timeframe, provider), NumerologyResearchLoop.encodeNegativeKnowledge(registry))
        }

        private fun write(file: File, text: String) {
            val tmp = File(dir, "${file.name}.tmp")
            runCatching {
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }

        private fun archiveFile(symbol: String, timeframe: String, provider: DataProvider): File =
            File(dir, "archive_${key(symbol, timeframe, provider)}.txt")

        private fun researchFile(symbol: String, timeframe: String, provider: DataProvider): File =
            File(dir, "research_${key(symbol, timeframe, provider)}.txt")

        private fun negativeFile(symbol: String, timeframe: String, provider: DataProvider): File =
            File(dir, "negative_${key(symbol, timeframe, provider)}.txt")

        private fun key(symbol: String, timeframe: String, provider: DataProvider): String =
            "${URLEncoder.encode(symbol, "UTF-8")}_${URLEncoder.encode(timeframe, "UTF-8")}_${provider.name}"

        private companion object {
            const val KEY_SETTINGS = "settings"
        }
    }
