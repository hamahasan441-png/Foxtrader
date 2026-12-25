package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.usecase.snromega.model.SnrEvidenceStatus
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrPrediction
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * SNR OMEGA in words, for the AI explanation and the chart panel.
 *
 * Every number is copied from the analysis. A language model may rephrase these
 * lines, but it is never asked to produce one of the values.
 */
object SnrExplanation {

    /** One paragraph for the market explanation. Null when there is nothing to say. */
    fun note(analysis: SnrOmegaAnalysis, verdict: SnrVerdict, card: SnrModelCard): String? {
        val close = analysis.lastClose ?: return null
        val atr = analysis.atr?.takeIf { it > 0.0 } ?: return null
        val nearest = SnrRole.entries.mapNotNull { role ->
            analysis.zones.firstOrNull { it.role == role && it.lifecycle.isTradable }?.let { zone ->
                "${role.name.lowercase()} ${band(zone)} (${zone.originTimeframe.label}, ${distance(zone, close, atr)})"
            }
        }
        val signal = verdict.signal
        val state = if (signal == null) {
            "No setup" + verdict.reasons.firstOrNull()?.let { ": ${it.label.lowercase()}" }.orEmpty()
        } else {
            val side = if (signal.direction == Direction.BULLISH) "buy" else "sell"
            "${signal.setup.label} ($side) with evidence score ${signal.evidence}/100, not a probability"
        }
        val levels = if (nearest.isEmpty()) "no confirmed zone in range" else nearest.joinToString(", ")
        return "SNR OMEGA: $levels. $state. ${card.validation.label}; it does not affect the decision above."
    }

    /** Probabilities only when they were measured on enough resolved visits, otherwise scores. */
    fun prediction(prediction: SnrPrediction): String {
        val p = prediction.probability
        return when {
            prediction.status == SnrEvidenceStatus.INSUFFICIENT_EVIDENCE -> SnrEvidenceStatus.INSUFFICIENT_EVIDENCE.label
            p == null -> "SCORE · break pressure ${prediction.breakoutPressure}/100 · hold evidence ${prediction.reversalEvidence}/100"
            else -> "MEASURED on ${p.samples} visits · hold ${percent(p.reversal)} " +
                "(${percent(p.reversalLow)}–${percent(p.reversalHigh)}) · break ${percent(p.breakout)} · " +
                "unresolved ${percent(p.unresolved)} · chance alone gives hold ${percent(p.chanceReversal)}"
        }
    }

    fun distance(zone: SnrZone, close: Double, atr: Double): String {
        val gap = when {
            close > zone.upper -> close - zone.upper
            close < zone.lower -> zone.lower - close
            else -> return "price inside"
        }
        return String.format(Locale.US, "%.1f ATR away", abs(gap) / atr)
    }

    fun band(zone: SnrZone): String = "${price(zone.lower)}–${price(zone.upper)}"

    fun price(value: Double): String = String.format(Locale.US, if (abs(value) >= 100.0) "%.2f" else "%.5f", value)

    private fun percent(value: Double): String = "${(value * 100).roundToInt()}%"
}
