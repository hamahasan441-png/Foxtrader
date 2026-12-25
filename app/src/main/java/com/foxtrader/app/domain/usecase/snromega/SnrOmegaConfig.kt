package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.SignalProfile
import com.foxtrader.app.domain.model.Timeframe
import kotlinx.serialization.Serializable

/** Bump when a code change can alter any zone, snapshot or signal. */
const val SNR_OMEGA_ENGINE_VERSION = "snr-omega-1.0.0"

/** How much the chart shows. Never changes what the engine finds. */
@Serializable
enum class SnrVisualMode { SMART, PRO, RESEARCH }

/** When an accepted break may be entered. */
@Serializable
enum class SnrBreakoutEntry { ACCEPTANCE, RETEST, BOTH }

/** Which higher timeframes supply zones when none are chosen by hand. */
@Serializable
enum class SnrLadder {
    /** Closer, more frequent zones with tighter stops. */
    NEAR,

    /** Fewer, wider zones. Costs are a much smaller share of the risk. */
    WIDE,
}

/**
 * SNR OMEGA settings.
 *
 * Every numeric value is a research default, not a claim that it is optimal.
 * Distances are in ATR of the execution timeframe unless stated otherwise.
 */
@Serializable
data class SnrOmegaConfig(
    val enabled: Boolean = false,
    val profile: SignalProfile = SignalProfile.INTRADAY,

    // --- Zone discovery ---
    val swingLeftBars: Int = 3,
    val swingRightBars: Int = 3,
    val atrPeriod: Int = 14,
    /** Width limits, in ATR of the timeframe that produced the swing. */
    val minWidthAtr: Double = 0.15,
    val maxWidthAtr: Double = 0.80,
    /** Move away from the swing required before a zone exists, in origin-timeframe ATR. */
    val minDisplacementAtr: Double = 1.0,
    /** Origin-timeframe bars a candidate may wait for that move. */
    val maxCandidateBars: Int = 12,
    /** Share of the narrower band that must overlap for two zones to be one. */
    val mergeOverlap: Double = 0.50,
    val ladder: SnrLadder = SnrLadder.WIDE,
    /** Overrides [ladder] when not empty. */
    val higherTimeframes: List<Timeframe> = emptyList(),
    /** Zones from the chart timeframe itself. Off: on M5 gold they held no better than chance. */
    val useExecutionZones: Boolean = false,
    /** Origin-timeframe bars after which an untouched zone is retired. */
    val maxZoneAgeBars: Int = 400,
    val maxEncounters: Int = 8,
    val maxActiveZones: Int = 60,

    // --- Encounters and breaks ---
    /** Close this far off the near edge to end one encounter and permit the next. */
    val departureAtr: Double = 0.75,
    val acceptanceCloses: Int = 2,
    /** How far beyond the far edge a close must be to count at all. */
    val acceptanceBufferAtr: Double = 0.10,
    /** A single close this far beyond is acceptance on its own. */
    val decisiveBreakAtr: Double = 0.75,
    val reactionWindowBars: Int = 24,
    val inversionWindowBars: Int = 48,

    // --- Prediction ---
    val approachFarAtr: Double = 3.0,
    val approachMidAtr: Double = 2.0,
    val approachNearAtr: Double = 1.0,
    val reachHorizonBars: Int = 24,
    val outcomeHorizonBars: Int = 48,
    /** Outcome barriers, measured outward from each edge. */
    val outcomeBarrierAtr: Double = 1.0,
    val postContactBars: Int = 3,
    /** Resolved encounters needed before frequencies are shown at all. */
    val minProbabilitySamples: Int = 60,

    // --- Signals ---
    val reversalSignals: Boolean = true,
    val breakoutSignals: Boolean = true,
    val breakoutEntry: SnrBreakoutEntry = SnrBreakoutEntry.RETEST,
    val minEvidence: Int = 55,
    val minCloseLocation: Double = 0.60,
    val maxConfirmationBars: Int = 12,
    val requireHigherTimeframeAgreement: Boolean = false,
    val stopBufferAtr: Double = 0.25,
    val maxStopAtr: Double = 8.0,
    val targetRewardRisk: Double = 2.0,
    val minRewardRisk: Double = 1.3,
    val maxHoldBars: Int = 288,
    val maxSpreadAtr: Double = 0.25,
    /** Closed bars required between signals in one direction. */
    val signalSpacingBars: Int = 6,

    // --- Display and alerts: never part of the engine identity ---
    val visualMode: SnrVisualMode = SnrVisualMode.SMART,
    val showSupport: Boolean = true,
    val showResistance: Boolean = true,
    val showFlips: Boolean = true,
    val maxVisibleZones: Int = 6,
    val showSignals: Boolean = true,
    val alertsEnabled: Boolean = false,
) {
    fun sanitized(): SnrOmegaConfig {
        val far = approachFarAtr.clean(3.0, 1.5, 10.0)
        val mid = approachMidAtr.clean(2.0, 0.75, far - 0.5)
        val near = approachNearAtr.clean(1.0, 0.25, mid - 0.25)
        val minWidth = minWidthAtr.clean(0.15, 0.02, 1.0)
        val rrFloor = minRewardRisk.clean(1.3, 0.5, 5.0)
        return copy(
            swingLeftBars = swingLeftBars.coerceIn(1, 20),
            swingRightBars = swingRightBars.coerceIn(1, 20),
            atrPeriod = atrPeriod.coerceIn(5, 100),
            minWidthAtr = minWidth,
            maxWidthAtr = maxWidthAtr.clean(0.80, minWidth, 3.0),
            minDisplacementAtr = minDisplacementAtr.clean(1.0, 0.25, 10.0),
            maxCandidateBars = maxCandidateBars.coerceIn(1, 100),
            mergeOverlap = mergeOverlap.clean(0.50, 0.10, 1.0),
            higherTimeframes = higherTimeframes.distinct().sortedBy { it.minutes }.take(MAX_HIGHER_TIMEFRAMES),
            maxZoneAgeBars = maxZoneAgeBars.coerceIn(20, 5_000),
            maxEncounters = maxEncounters.coerceIn(1, 50),
            maxActiveZones = maxActiveZones.coerceIn(8, 200),
            departureAtr = departureAtr.clean(0.75, 0.25, 5.0),
            acceptanceCloses = acceptanceCloses.coerceIn(1, 10),
            acceptanceBufferAtr = acceptanceBufferAtr.clean(0.10, 0.0, 1.0),
            decisiveBreakAtr = decisiveBreakAtr.clean(0.75, 0.25, 5.0),
            reactionWindowBars = reactionWindowBars.coerceIn(3, 500),
            inversionWindowBars = inversionWindowBars.coerceIn(3, 500),
            approachFarAtr = far,
            approachMidAtr = mid,
            approachNearAtr = near,
            reachHorizonBars = reachHorizonBars.coerceIn(3, 500),
            outcomeHorizonBars = outcomeHorizonBars.coerceIn(3, 1_000),
            outcomeBarrierAtr = outcomeBarrierAtr.clean(1.0, 0.25, 10.0),
            postContactBars = postContactBars.coerceIn(1, 50),
            minProbabilitySamples = minProbabilitySamples.coerceIn(30, 5_000),
            minEvidence = minEvidence.coerceIn(0, 95),
            minCloseLocation = minCloseLocation.clean(0.60, 0.0, 1.0),
            maxConfirmationBars = maxConfirmationBars.coerceIn(1, 100),
            stopBufferAtr = stopBufferAtr.clean(0.25, 0.0, 3.0),
            maxStopAtr = maxStopAtr.clean(8.0, 0.5, 20.0),
            minRewardRisk = rrFloor,
            targetRewardRisk = targetRewardRisk.clean(2.0, rrFloor, 10.0),
            maxHoldBars = maxHoldBars.coerceIn(5, 2_000),
            maxSpreadAtr = maxSpreadAtr.clean(0.25, 0.01, 5.0),
            signalSpacingBars = signalSpacingBars.coerceIn(0, 200),
            maxVisibleZones = maxVisibleZones.coerceIn(1, 40),
        )
    }

    /**
     * Configuration with everything that cannot change a result reset.
     *
     * Two configs with equal keys produce identical zones and signals, so
     * switching the view or the alerts never triggers a recompute.
     */
    fun engineKey(): SnrOmegaConfig {
        val defaults = SnrOmegaConfig()
        return sanitized().copy(
            enabled = defaults.enabled,
            // A label for the preset the numbers came from; the numbers decide.
            profile = defaults.profile,
            visualMode = defaults.visualMode,
            showSupport = defaults.showSupport,
            showResistance = defaults.showResistance,
            showFlips = defaults.showFlips,
            maxVisibleZones = defaults.maxVisibleZones,
            showSignals = defaults.showSignals,
            alertsEnabled = defaults.alertsEnabled,
        )
    }

    /** Stable identity of [engineKey], stored on every record it produces. */
    fun version(): String = "cfg-" + SnrMath.fnv64(engineKey().toString())

    /** Higher timeframes read for zones and trend on [execution]. */
    fun ladderFor(execution: Timeframe): List<Timeframe> {
        val chosen = higherTimeframes.ifEmpty { defaultLadder(execution, ladder) }
        return chosen.filter { it.minutes > execution.minutes }.distinct().sortedBy { it.minutes }
            .take(MAX_HIGHER_TIMEFRAMES)
    }

    companion object {
        const val MAX_HIGHER_TIMEFRAMES = 3

        fun defaultLadder(execution: Timeframe, ladder: SnrLadder): List<Timeframe> = when (ladder) {
            SnrLadder.NEAR -> when (execution) {
                Timeframe.M1 -> listOf(Timeframe.M5, Timeframe.M15, Timeframe.H1)
                Timeframe.M5 -> listOf(Timeframe.M15, Timeframe.H1, Timeframe.H4)
                Timeframe.M15, Timeframe.M30 -> listOf(Timeframe.H1, Timeframe.H4, Timeframe.D1)
                Timeframe.H1 -> listOf(Timeframe.H4, Timeframe.D1)
                Timeframe.H4 -> listOf(Timeframe.D1, Timeframe.W1)
                Timeframe.D1 -> listOf(Timeframe.W1)
                Timeframe.W1, Timeframe.MN -> emptyList()
            }
            SnrLadder.WIDE -> when (execution) {
                Timeframe.M1 -> listOf(Timeframe.H1, Timeframe.H4)
                Timeframe.M5, Timeframe.M15, Timeframe.M30, Timeframe.H1 -> listOf(Timeframe.H4, Timeframe.D1)
                Timeframe.H4 -> listOf(Timeframe.D1, Timeframe.W1)
                Timeframe.D1 -> listOf(Timeframe.W1)
                Timeframe.W1, Timeframe.MN -> emptyList()
            }
        }

        fun preset(profile: SignalProfile): SnrOmegaConfig = when (profile) {
            SignalProfile.SCALPING -> SnrOmegaConfig(
                profile = profile,
                ladder = SnrLadder.NEAR,
                reachHorizonBars = 12,
                outcomeHorizonBars = 24,
                maxConfirmationBars = 6,
                maxStopAtr = 3.5,
                maxHoldBars = 96,
                signalSpacingBars = 3,
            )
            SignalProfile.INTRADAY -> SnrOmegaConfig(profile = profile)
            SignalProfile.SWING -> SnrOmegaConfig(
                profile = profile,
                minDisplacementAtr = 1.5,
                reachHorizonBars = 48,
                outcomeHorizonBars = 96,
                outcomeBarrierAtr = 1.5,
                maxConfirmationBars = 18,
                maxStopAtr = 12.0,
                maxHoldBars = 864,
                targetRewardRisk = 3.0,
                minRewardRisk = 1.8,
                signalSpacingBars = 12,
            )
        }

        /** [preset] with the trader's own display and alert choices kept. */
        fun presetKeepingView(profile: SignalProfile, current: SnrOmegaConfig): SnrOmegaConfig = preset(profile).copy(
            enabled = current.enabled,
            visualMode = current.visualMode,
            showSupport = current.showSupport,
            showResistance = current.showResistance,
            showFlips = current.showFlips,
            maxVisibleZones = current.maxVisibleZones,
            showSignals = current.showSignals,
            alertsEnabled = current.alertsEnabled,
        )

        private fun Double.clean(fallback: Double, min: Double, max: Double): Double {
            val ceiling = maxOf(min, max)
            return (if (isFinite()) this else fallback).coerceIn(min, ceiling)
        }
    }
}
