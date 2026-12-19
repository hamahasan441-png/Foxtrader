package com.foxtrader.app.domain.usecase.stronglevel

import kotlin.math.floor
import kotlin.math.max

/** Contract specification needed by the lot-size helper. */
data class SymbolContractSpec(
    val symbol: String,
    /** Units per 1.00 lot (XAUUSD = 100 oz, EURUSD = 100,000 EUR). */
    val contractSize: Double,
    val minLot: Double,
    val lotStep: Double,
) {
    companion object {
        val XAUUSD = SymbolContractSpec("XAUUSD", 100.0, 0.01, 0.01)
        val EURUSD = SymbolContractSpec("EURUSD", 100_000.0, 0.01, 0.01)
    }
}

data class LotSizeRequest(
    val accountBalance: Double,
    /** Risk percent of balance. Default 0.5, maximum 1.0. */
    val riskPercent: Double = StrongLevelLotSize.DEFAULT_RISK_PERCENT,
    val entryPrice: Double,
    val stopLossPrice: Double,
    val spec: SymbolContractSpec,
)

data class LotSizeResult(
    /** Lot size actually shown to the user (never rounded up). */
    val lots: Double,
    val requestedRiskAmount: Double,
    val actualRiskAmount: Double,
    val actualRiskPercent: Double,
    /** True when the broker minimum lot forces more risk than the chosen percent. */
    val minimumLotExceedsRisk: Boolean,
    /** Human-readable warning when [minimumLotExceedsRisk], otherwise null. */
    val warning: String?,
)

/**
 * Lot-size helper for the signal card. It sizes the position from the account
 * balance, the chosen risk percent and the symbol contract specification, and
 * never rounds the lot size up silently. If the minimum lot costs more than the
 * chosen risk, it returns the minimum lot with a warning that states the real
 * risk percent.
 */
object StrongLevelLotSize {
    const val DEFAULT_RISK_PERCENT = 0.5
    const val MAX_RISK_PERCENT = 1.0

    fun calculate(request: LotSizeRequest): LotSizeResult {
        val spec = request.spec
        val balance = request.accountBalance
        val entry = request.entryPrice
        val stop = request.stopLossPrice
        val valid = balance.isFinite() && balance > 0.0 && entry.isFinite() && stop.isFinite() &&
            entry > 0.0 && stop > 0.0 && entry != stop && spec.contractSize > 0.0 &&
            spec.minLot > 0.0 && spec.lotStep > 0.0
        if (!valid) {
            return LotSizeResult(0.0, 0.0, 0.0, 0.0, minimumLotExceedsRisk = false, warning = null)
        }
        val percent = request.riskPercent.coerceIn(0.0, MAX_RISK_PERCENT)
        val budget = balance * percent / 100.0
        val riskPerLot = kotlin.math.abs(entry - stop) * spec.contractSize
        val rawLots = budget / riskPerLot
        val steps = floor(rawLots / spec.lotStep + 1e-9)
        var lots = roundToStep(steps * spec.lotStep, spec.lotStep)
        val minimumForced = lots < spec.minLot - 1e-12
        if (minimumForced) lots = spec.minLot
        val actualRisk = lots * riskPerLot
        val actualPercent = actualRisk / balance * 100.0
        val warning = if (minimumForced && actualRisk > budget + 1e-9) {
            "Minimum lot ${formatLots(spec.minLot, spec.lotStep)} risks ${"%.2f".format(actualRisk)} " +
                "(${"%.2f".format(actualPercent)}% of balance). That is more than the chosen " +
                "${"%.2f".format(percent)}%."
        } else {
            null
        }
        return LotSizeResult(
            lots = lots,
            requestedRiskAmount = budget,
            actualRiskAmount = actualRisk,
            actualRiskPercent = actualPercent,
            minimumLotExceedsRisk = warning != null,
            warning = warning,
        )
    }

    private fun roundToStep(value: Double, step: Double): Double {
        val decimals = decimalsOf(step)
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        return Math.round(value * factor) / factor
    }

    private fun decimalsOf(step: Double): Int = when {
        step >= 1.0 -> 0
        step >= 0.1 -> 1
        step >= 0.01 -> 2
        step >= 0.001 -> 3
        else -> 4
    }

    private fun formatLots(lots: Double, step: Double): String = "%.${max(2, decimalsOf(step))}f".format(lots)
}
