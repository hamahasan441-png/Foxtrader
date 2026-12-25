package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal

/** How far the current situation has progressed. Each level includes everything below it. */
enum class SnrReadiness(val label: String) {
    WAIT("WAIT"),

    /** Price is close to a zone. No direction, no trade. */
    EARLY_WARNING("WATCH"),

    /** Every engine condition is met on a closed bar, but it may not be tradable right now. */
    CONFIRMED_SETUP("SETUP"),

    /** Confirmed, fresh, with a known acceptable spread and no veto. Still needs the trader. */
    EXECUTABLE("READY"),
}

data class SnrVerdict(
    val readiness: SnrReadiness,
    val signal: SnrSignal?,
    val reasons: List<SnrRejection>,
) {
    /** The signal, if its bar closed just now. Only such a signal may be announced. */
    val freshSignal: SnrSignal?
        get() = signal?.takeIf { SnrRejection.STALE_DATA !in reasons && SnrRejection.HISTORICAL !in reasons }
}

/**
 * Live conditions, kept outside the engine on purpose.
 *
 * Clock, spread and the risk veto are not part of the price history. If they
 * could change which signals exist, a chart reload would tell a different story
 * from the one the trader saw live.
 */
object SnrExecutionGate {

    @Suppress("LongParameterList")
    fun judge(
        analysis: SnrOmegaAnalysis,
        timeframe: Timeframe,
        nowMillis: Long,
        config: SnrOmegaConfig,
        spread: Double? = null,
        vetoed: Boolean = false,
        isReplay: Boolean = false,
    ): SnrVerdict {
        val signal = analysis.latestSignal
        val last = analysis.lastBarTimestamp
        if (signal == null || last == null) {
            val near = analysis.earlyWarnings.isNotEmpty()
            return SnrVerdict(
                if (near) SnrReadiness.EARLY_WARNING else SnrReadiness.WAIT, null, analysis.waitReasons,
            )
        }
        val barMillis = timeframe.minutes * 60_000L
        val reasons = ArrayList<SnrRejection>(3)
        // One bar of grace: after that the next open, the assumed fill, has long passed.
        if (isReplay) reasons += SnrRejection.HISTORICAL
        else if (nowMillis - (last + barMillis) > barMillis) reasons += SnrRejection.STALE_DATA
        when {
            spread == null || !spread.isFinite() || spread < 0.0 -> reasons += SnrRejection.SPREAD_UNKNOWN
            spread > config.sanitized().maxSpreadAtr * signal.atr -> reasons += SnrRejection.SPREAD_TOO_WIDE
        }
        if (vetoed) reasons += SnrRejection.RISK_VETO
        return SnrVerdict(
            if (reasons.isEmpty()) SnrReadiness.EXECUTABLE else SnrReadiness.CONFIRMED_SETUP, signal, reasons,
        )
    }
}
