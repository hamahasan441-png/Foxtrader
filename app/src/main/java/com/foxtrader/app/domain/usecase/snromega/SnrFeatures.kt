package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.usecase.snromega.model.SnrApproachFeatures
import com.foxtrader.app.domain.usecase.snromega.model.SnrContactFeatures
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Series-wide context at one closed bar. Shared by every zone, so it is computed once. */
internal class SnrContext(
    val atrPercentile: Double,
    val trend: Int,
    /** Mean trend of the higher timeframes in -1..1, or NaN while none has one. */
    val higherTrend: Double,
    val barsSinceBreak: Int,
    val sessionOrdinal: Int,
    val missingBarRatio: Double,
    val tickVolumeRatio: Double,
)

/** Feature extraction. Reads bars at or before [seq] and nothing else. */
internal class SnrFeatureReader(private val bars: BarWindow) {

    fun ready(seq: Int): Boolean = seq >= MIN_BARS && bars.has(seq - NEAR_LOOKBACK) && usable(bars.atr(seq))

    @Suppress("LongParameterList")
    fun approach(
        zone: ZoneTrack,
        seq: Int,
        context: SnrContext,
        timeframeRank: Int,
        opposingDistance: Double,
        restingSwingDistance: Double,
    ): SnrApproachFeatures {
        val atr = bars.atr(seq)
        val s = zone.sign
        val now = s * bars.close(seq)

        val net = s * bars.close(seq - LOOKBACK) - now
        var path = 0.0
        for (k in seq - LOOKBACK + 1..seq) path += abs(bars.close(k) - bars.close(k - 1))
        val recent = (s * bars.close(seq - SHORT) - now) / (SHORT * atr)
        val before = s * (bars.close(seq - 2 * SHORT) - bars.close(seq - SHORT)) / (SHORT * atr)

        var streak = 0
        while (streak < MAX_STREAK && s * bars.close(seq - streak) < s * bars.close(seq - streak - 1)) streak++

        val half = LOOKBACK / 2
        val depthOld = pullback(s, seq - LOOKBACK, seq - half)
        val depthNew = pullback(s, seq - half, seq)

        val ranges = DoubleArray(LOOKBACK) { k ->
            val b = seq - LOOKBACK + 1 + k
            (bars.high(b) - bars.low(b)) / atr
        }
        // The side price is being pushed from: lower highs into support, higher lows into resistance.
        val caps = DoubleArray(LOOKBACK) { k -> orientedHigh(s, seq - LOOKBACK + 1 + k) / atr }

        var loiter = 0
        for (k in seq - NEAR_LOOKBACK + 1..seq) if (orientedLow(s, k) - zone.near <= atr) loiter++

        val reactions = zone.reactions
        return SnrApproachFeatures(
            zoneAgeBars = (seq - zone.confirmedSeq).toDouble(),
            zoneWidthAtr = zone.width / atr,
            encounterCount = zone.encounters.toDouble(),
            fresh = if (zone.encounters == 0) 1.0 else 0.0,
            firstReactionAtr = reactions.firstOrNull() ?: Double.NaN,
            latestReactionAtr = reactions.lastOrNull() ?: Double.NaN,
            meanReactionAtr = if (reactions.isEmpty()) Double.NaN else reactions.average(),
            medianReactionAtr = SnrMath.median(reactions),
            reactionDecay = SnrMath.reactionDecay(reactions),
            originDisplacementAtr = zone.excursion / zone.atrAtCreation,
            timeframeRank = timeframeRank.toDouble(),
            confluentTimeframes = zone.confluent.size.toDouble(),
            flipped = if (zone.pattern.isFlip) 1.0 else 0.0,
            distanceAtr = (now - zone.near) / atr,
            velocity = net / (LOOKBACK * atr),
            acceleration = recent - before,
            efficiency = SnrMath.ratio(abs(net), path),
            bodyExpansion = SnrMath.ratio(meanBody(seq, SHORT), meanBody(seq, LOOKBACK), 1.0),
            wickRatio = rejectionWick(s, seq, SHORT),
            consecutiveBars = streak.toDouble(),
            pullbackDepthAtr = max(depthOld, depthNew) / atr,
            pullbackDecay = 1.0 - depthNew / max(depthOld, PULLBACK_FLOOR_ATR * atr),
            rangeSlope = SnrMath.slope(ranges),
            pressureSlope = -SnrMath.slope(caps),
            timeNearZone = loiter.toDouble() / NEAR_LOOKBACK,
            atrPercentile = context.atrPercentile,
            trendAlignment = s * context.trend,
            higherTrendAlignment = s * context.higherTrend,
            barsSinceStructureBreak = context.barsSinceBreak.toDouble(),
            opposingDistanceAtr = opposingDistance / atr,
            restingSwingDistanceAtr = restingSwingDistance / atr,
            sessionOrdinal = context.sessionOrdinal.toDouble(),
            missingBarRatio = context.missingBarRatio,
            tickVolumeRatio = context.tickVolumeRatio,
        )
    }

    fun contact(encounter: EncounterTrack, seq: Int): SnrContactFeatures {
        val zone = encounter.zone
        val s = zone.sign
        val low = orientedLow(s, seq)
        val high = orientedHigh(s, seq)
        val close = s * bars.close(seq)
        val range = high - low
        val bodyLow = min(s * bars.open(seq), close)
        return SnrContactFeatures(
            barsInContact = encounter.bars.toDouble(),
            penetrationAtr = max(0.0, zone.near - low) / encounter.atr,
            maxPenetrationAtr = encounter.maxPenetrationAtr,
            penetrationOfWidth = SnrMath.ratio(encounter.maxPenetrationAtr * encounter.atr, zone.width),
            rejectionStrength = SnrMath.ratio(bodyLow - low, range),
            closeLocation = SnrMath.ratio(close - low, range, 0.5),
            closesInside = encounter.closesInside.toDouble(),
            closesBeyond = encounter.closesBeyond.toDouble(),
            swept = if (encounter.swept) 1.0 else 0.0,
            reclaimed = if (encounter.reclaimed) 1.0 else 0.0,
        )
    }

    /** Percentile of the current ATR in its own recent history, or NaN before there is enough. */
    fun atrPercentile(seq: Int): Double {
        val atr = bars.atr(seq)
        if (!usable(atr)) return Double.NaN
        var below = 0
        var total = 0
        var k = seq - 1
        while (total < VOLATILITY_WINDOW && k >= 0 && bars.has(k) && usable(bars.atr(k))) {
            if (bars.atr(k) < atr) below++
            total++
            k--
        }
        return if (total < MIN_VOLATILITY_SAMPLES) Double.NaN else below.toDouble() / total
    }

    /** NaN when the provider supplies no volume, which is common for spot metals and FX. */
    fun tickVolumeRatio(seq: Int): Double {
        if (!bars.has(seq - LOOKBACK)) return Double.NaN
        var sum = 0.0
        for (k in seq - LOOKBACK until seq) sum += bars.volume(k)
        return if (sum <= 0.0) Double.NaN else bars.volume(seq) * LOOKBACK / sum
    }

    /** Largest rise from any earlier close to any later one, in oriented prices. */
    private fun pullback(s: Double, from: Int, to: Int): Double {
        var lowest = Double.POSITIVE_INFINITY
        var depth = 0.0
        for (k in from..to) {
            val c = s * bars.close(k)
            lowest = min(lowest, c)
            depth = max(depth, c - lowest)
        }
        return depth
    }

    private fun meanBody(seq: Int, n: Int): Double {
        var sum = 0.0
        for (k in seq - n + 1..seq) sum += abs(bars.close(k) - bars.open(k))
        return sum / n
    }

    private fun rejectionWick(s: Double, seq: Int, n: Int): Double {
        var sum = 0.0
        for (k in seq - n + 1..seq) {
            val low = orientedLow(s, k)
            val body = min(s * bars.open(k), s * bars.close(k))
            sum += SnrMath.ratio(body - low, orientedHigh(s, k) - low)
        }
        return sum / n
    }

    private fun orientedLow(s: Double, k: Int) = if (s > 0) bars.low(k) else -bars.high(k)
    private fun orientedHigh(s: Double, k: Int) = if (s > 0) bars.high(k) else -bars.low(k)
    private fun usable(atr: Double) = atr.isFinite() && atr > 0.0

    companion object {
        const val LOOKBACK = 12
        const val SHORT = 3
        const val NEAR_LOOKBACK = 24
        const val MIN_BARS = 30
        const val VOLATILITY_WINDOW = 500
        private const val MIN_VOLATILITY_SAMPLES = 100
        private const val MAX_STREAK = 10
        private const val PULLBACK_FLOOR_ATR = 0.10
    }
}
