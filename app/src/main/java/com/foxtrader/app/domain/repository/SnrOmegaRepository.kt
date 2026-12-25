package com.foxtrader.app.domain.repository

import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.SnrOmegaConfig
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignalResult

/** A signal this app announced when its bar closed, as it was written down then. */
data class SnrLiveRecord(
    val direction: Direction,
    val timestamp: Long,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val evidence: Int,
    val setup: String,
    val modelVersion: String,
    val configVersion: String,
    val result: SnrSignalResult?,
)

enum class SnrReportKind { EXPERIMENT, VALIDATION }

data class SnrReport(
    val id: String,
    val kind: SnrReportKind,
    val createdAt: Long,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
    val dataset: String,
    val verdict: String,
    val metrics: Map<String, Double>,
)

/**
 * The permanent record of SNR OMEGA.
 *
 * Predictions, outcomes, signals and reports are append only. Changing a setting
 * or a model adds rows under its own version and leaves the old ones as they were.
 */
interface SnrOmegaRepository {

    /**
     * Store what [analysis] adds to what is already stored.
     *
     * @param liveSignal the signal being seen as its bar closes, or null. Every
     *   other signal is stored as a historical reconstruction.
     */
    suspend fun save(analysis: SnrOmegaAnalysis, config: SnrOmegaConfig, liveSignal: SnrSignal?, nowMillis: Long)

    /** True for exactly one call per signal, across restarts. Always false for a reconstructed one. */
    suspend fun claimAlert(signal: SnrSignal, repeatAfterMillis: Long, nowMillis: Long): Boolean

    /** Live signals since [since], newest first, under whichever settings produced them. */
    suspend fun liveSignals(provider: String, symbol: String, timeframe: Timeframe, since: Long): List<SnrLiveRecord>

    suspend fun addReport(report: SnrReport)

    suspend fun reports(limit: Int = 50): List<SnrReport>
}
