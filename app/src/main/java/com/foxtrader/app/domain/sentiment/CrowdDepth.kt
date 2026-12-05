package com.foxtrader.app.domain.sentiment

/**
 * Sentiment gate that uses the real long/short split and the lots behind it.
 * A crowded side is the opposite trade. One extra point is enough on a scalp
 * chart, two on an hour, three above that. Lots on the crowded side must be
 * larger. When average entry prices are present, that side must also be on the
 * wrong side of price. A closed sweep the other way is still required.
 */
enum class CrowdAction { SELL, BUY, WAIT }

data class CrowdDecision(
    val action: CrowdAction,
    val label: String,
    val note: String,
)

object CrowdDepth {
    const val ZONE = 60.0

    fun minMove(barMs: Long): Int = when {
        barMs <= 15 * 60_000L -> 1
        barMs <= 60 * 60_000L -> 2
        else -> 3
    }

    fun label(longPct: Double, shortPct: Double): String =
        "${longPct.toInt()}/${shortPct.toInt()}"

    /** What one live reading can say. It never prints a trade by itself. */
    fun preview(reading: OutlookReading): CrowdDecision {
        val crowded = when {
            reading.longPct >= ZONE && lotsFavor(reading, sell = true) -> "Sell bias: longs are the larger book"
            reading.shortPct >= ZONE && lotsFavor(reading, sell = false) -> "Buy bias: shorts are the larger book"
            reading.longPct >= ZONE || reading.shortPct >= ZONE -> "Crowded, but the lots do not agree"
            else -> "Neither side is crowded"
        }
        return CrowdDecision(
            action = CrowdAction.WAIT,
            label = label(reading.longPct, reading.shortPct),
            note = "$crowded. A mark still needs that side to grow and a closed sweep the other way.",
        )
    }

    /**
     * Confirmed mark. [sweep] is the closed reclaim, or null when this bar did
     * not sweep. The same inputs always return the same decision.
     */
    fun confirm(
        previous: OutlookReading,
        current: OutlookReading,
        minDelta: Int,
        sweep: CrowdAction?,
    ): CrowdDecision {
        val label = label(current.longPct, current.shortPct)
        val sellArmed = current.longPct >= ZONE &&
            current.longPct - previous.longPct >= minDelta &&
            lotsFavor(current, sell = true)
        val buyArmed = current.shortPct >= ZONE &&
            current.shortPct - previous.shortPct >= minDelta &&
            lotsFavor(current, sell = false)
        val action = when {
            sellArmed && sweep == CrowdAction.SELL -> CrowdAction.SELL
            buyArmed && sweep == CrowdAction.BUY -> CrowdAction.BUY
            else -> CrowdAction.WAIT
        }
        val note = when (action) {
            CrowdAction.SELL -> "Sell. Longs grew and the sweep reclaimed."
            CrowdAction.BUY -> "Buy. Shorts grew and the sweep reclaimed."
            else -> "No mark. The crowd, the lots, and the sweep did not agree."
        }
        return CrowdDecision(action, label, note)
    }

    private fun lotsFavor(reading: OutlookReading, sell: Boolean): Boolean {
        val longLots = reading.longLots
        val shortLots = reading.shortLots
        if (longLots == null || shortLots == null) return true
        return if (sell) longLots > shortLots else shortLots > longLots
    }
}
