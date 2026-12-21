package com.foxtrader.app.domain.usecase.signalintel

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.LitBreakMode
import com.foxtrader.app.domain.model.LitConfig
import com.foxtrader.app.domain.model.LitEventType
import com.foxtrader.app.domain.model.LitHtfContext
import com.foxtrader.app.domain.model.LitLevel
import com.foxtrader.app.domain.model.LitPoiKind
import com.foxtrader.app.domain.model.LitPoiZone
import com.foxtrader.app.domain.model.LitProContext
import com.foxtrader.app.domain.model.LitStage
import com.foxtrader.app.domain.model.Timeframe
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Classic Liquidity Inducement setup, read on closed candles only.
 *
 * For a buy (a sell is the mirror):
 *
 * 1. **Break** — a close above a confirmed major swing high (BOS with the
 *    trend or CHOCH against it). The leg that made the break runs from its
 *    lowest low (the *origin*) to the break.
 * 2. **Extreme POI** — the last bearish candle at the origin of that leg. The
 *    leg must carry displacement (an impulse candle); an FVG in the leg and a
 *    liquidity sweep at the origin raise the score.
 * 3. **IDM** — the first pullback low after the break. It has to sit above
 *    the POI, and price has to sweep it before the POI may be traded. Trading
 *    the first pullback is exactly the trap the inducement sets.
 * 4. **Tap** — after the sweep, price reaches the POI without closing below it.
 * 5. **Confirmation** — inside the POI, a close above the latest minor high of
 *    the move down (an internal change of character on this timeframe).
 * 6. **HTF bias** — when a higher-timeframe series is supplied, its last
 *    structural break must point the same way. Only HTF bars already closed
 *    when the confirmation candle closes are read.
 * 7. **Risk** — stop beyond the reaction extreme, target the first liquidity
 *    that pays the minimum R:R, second target the next one.
 *
 * Every step reads only bars up to the candle it confirms on, and a signal is
 * emitted only when the confirmation candle is the newest closed candle.
 */
internal class LitClassicSetup(
    private val poiDivergence: LitPoiDivergenceDetector,
) {

    data class Outcome(
        val stage: LitStage,
        val narrative: String,
        val context: LitProContext,
        val setup: Setup? = null,
    )

    data class Setup(
        val direction: Direction,
        val entry: Double,
        val stop: Double,
        val target: Double,
        val target2: Double?,
        val score: Int,
        val breakIndex: Int,
        val sweepIndex: Int,
        val confirmationIndex: Int,
        val confirmations: List<String>,
        val rationale: String,
    )

    private enum class BreakType { BOS, CHOCH }

    private data class Swing(val high: Boolean, val price: Double, val index: Int, val confirmation: Int)

    private data class Break(
        val type: BreakType,
        val direction: Direction,
        val level: Double,
        val swingIndex: Int,
        val index: Int,
    )

    fun find(
        candles: List<Candle>,
        timeframeMs: Long,
        cfg: LitConfig,
        htf: LitHtfContext?,
    ): Outcome {
        val last = candles.lastIndex
        val majors = swings(candles, cfg.swingLeftBars, cfg.swingRightBars)
        if (majors.size < 2) return idle("LiT: not enough confirmed swings yet.")
        val minors = swings(candles, MINOR_PIVOT_BARS, MINOR_PIVOT_BARS)
        val breaks = validBreaks(candles, minors, classifyBreaks(candles, majors, cfg))
        val oldest = last - cfg.maxPoiAgeBars
        val recent = breaks.filter { it.index >= oldest }
        if (recent.isEmpty()) return idle("LiT: waiting for a confirmed break of structure.")

        var report: Outcome? = null
        for (event in recent.asReversed()) {
            // A newer break the same way starts a new leg with its own IDM.
            val superseded = breaks.any { it.direction == event.direction && it.index > event.index }
            if (superseded) continue
            val outcome = evaluate(candles, timeframeMs, cfg, htf, majors, minors, event)
            if (outcome.setup != null) return outcome
            // Report the setup that has progressed furthest, newest first on ties.
            if (report == null || progress(outcome.stage) > progress(report.stage)) report = outcome
        }
        return report ?: idle("LiT: waiting for a confirmed break of structure.")
    }

    private fun progress(stage: LitStage): Int = when (stage) {
        LitStage.RETEST_READY -> 4
        LitStage.POI_READY -> 3
        LitStage.IDM_CONFIRMED -> 2
        LitStage.CHOCH_CONFIRMED, LitStage.BOS_CONFIRMED -> 1
        else -> 0
    }

    /**
     * LiT structure: a break the same way as the active leg only counts once
     * that leg's inducement (its first pullback) has been swept. Until then the
     * leg is still extending and the break is internal. A valid break the
     * other way ends the leg, so the next break in this direction starts fresh.
     */
    private fun validBreaks(candles: List<Candle>, minors: List<Swing>, breaks: List<Break>): List<Break> {
        val active = HashMap<Direction, Break>(2)
        val out = ArrayList<Break>(breaks.size)
        for (b in breaks) {
            val current = active[b.direction]
            if (current == null || inducementSweptBefore(candles, minors, current, b.index)) {
                active[b.direction] = b
                active.remove(if (b.direction == Direction.BULLISH) Direction.BEARISH else Direction.BULLISH)
                out += b
            }
        }
        return out
    }

    private fun inducementSweptBefore(candles: List<Candle>, minors: List<Swing>, leg: Break, before: Int): Boolean {
        val bull = leg.direction == Direction.BULLISH
        val idm = minors.firstOrNull { it.high != bull && it.index > leg.index && it.confirmation < before }
            ?: return false
        return ((idm.index + 1) until before).any { i ->
            if (bull) candles[i].low < idm.price else candles[i].high > idm.price
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    private fun evaluate(
        candles: List<Candle>,
        timeframeMs: Long,
        cfg: LitConfig,
        htf: LitHtfContext?,
        majors: List<Swing>,
        minors: List<Swing>,
        event: Break,
    ): Outcome {
        val last = candles.lastIndex
        val d = event.direction
        val bull = d == Direction.BULLISH
        val e = event.index
        val breakLevel = event.toLevel()
        val base = LitProContext(
            trend = d,
            bos = breakLevel.takeIf { event.type == BreakType.BOS },
            choch = breakLevel.takeIf { event.type == BreakType.CHOCH },
            notes = listOf("${event.type} ${d.name.lowercase()} at $e"),
        )
        val stageAfterBreak = if (event.type == BreakType.CHOCH) LitStage.CHOCH_CONFIRMED else LitStage.BOS_CONFIRMED

        // Leg origin: the extreme between the broken swing and the break.
        val origin = (event.swingIndex..e).minByOrNull { if (bull) candles[it].low else -candles[it].high }
            ?: return Outcome(stageAfterBreak, "LiT: break has no measurable leg.", base)
        val legExtreme = if (bull) candles[origin].low else candles[origin].high

        // Displacement: an impulse candle in the break direction inside the leg.
        // It is a big *body* — the candle closes near its extreme — not just a
        // wide range; random candles are often wide, rarely all body.
        val displacementAtr = ((origin + 1)..e).maxOfOrNull { i ->
            val c = candles[i]
            val aligned = if (bull) c.close > c.open else c.close < c.open
            val atr = averageRange(candles, i - 1)
            val bodied = c.range > 0.0 && c.bodySize / c.range >= DISPLACEMENT_BODY_FRACTION
            if (aligned && bodied && atr != null) c.bodySize / atr else 0.0
        } ?: 0.0
        if (cfg.requireDisplacement && displacementAtr < cfg.displacementAtrMultiple) {
            return Outcome(stageAfterBreak, "LiT: break without displacement; no institutional leg.", base)
        }
        val fvg = ((origin + 1) until e).any { i ->
            if (bull) candles[i - 1].high < candles[i + 1].low else candles[i - 1].low > candles[i + 1].high
        }

        // Extreme POI: the last opposite candle at the origin of the leg.
        val obIndex = (origin downTo (origin - OB_SEARCH_BARS).coerceAtLeast(0)).firstOrNull { i ->
            if (bull) candles[i].close < candles[i].open else candles[i].close > candles[i].open
        } ?: origin
        val ob = candles[obIndex]
        val zoneLow = if (bull) minOf(legExtreme, ob.low) else ob.low
        val zoneHigh = if (bull) ob.high else maxOf(legExtreme, ob.high)
        if (!zoneLow.isFinite() || !zoneHigh.isFinite() || zoneHigh <= zoneLow) {
            return Outcome(stageAfterBreak, "LiT: extreme order block is degenerate.", base)
        }
        val originSweep = sweptLiquidityAt(majors, origin, legExtreme, bull)
        val poiQuality = 80 + (if (originSweep) 8 else 0) + (if (fvg) 4 else 0)
        fun poi(mitigated: Boolean) = LitPoiZone(
            kind = LitPoiKind.EXTREME,
            direction = d,
            low = zoneLow,
            high = zoneHigh,
            originIndex = obIndex,
            confirmationIndex = e,
            mitigated = mitigated,
            quality = poiQuality,
        )
        fun inFront(price: Double) = if (bull) price > zoneHigh else price < zoneLow
        fun closedThrough(i: Int) = if (bull) candles[i].close < zoneLow else candles[i].close > zoneHigh
        val withPoi = base.copy(poi = poi(false))

        // IDM: the first pullback after the break, in front of the POI.
        val idmSwing = minors.firstOrNull { it.high != bull && it.index > e && it.confirmation <= last }
            ?: return Outcome(stageAfterBreak, "LiT: extreme POI mapped; waiting for the first pullback (IDM).", withPoi)
        if (!inFront(idmSwing.price)) {
            return Outcome(
                LitStage.RETEST_READY,
                "LiT: first pullback reached the POI without an inducement in front; setup skipped.",
                withPoi,
            )
        }
        for (i in (e + 1)..idmSwing.confirmation.coerceAtMost(last)) {
            if (closedThrough(i)) return Outcome(stageAfterBreak, "LiT: POI broken before the IDM formed.", withPoi)
        }
        val idmPending = LitLevel(LitEventType.IDM, d, idmSwing.price, idmSwing.index, idmSwing.confirmation)
        val withIdm = withPoi.copy(pullback = idmPending.copy(type = LitEventType.PULLBACK))

        // Sweep of the IDM.
        var sweep = -1
        for (i in (idmSwing.confirmation).coerceAtLeast(idmSwing.index + 1)..last) {
            if (closedThrough(i)) return Outcome(stageAfterBreak, "LiT: POI broken before the IDM sweep.", withIdm)
            val swept = if (bull) candles[i].low < idmSwing.price else candles[i].high > idmSwing.price
            if (swept) {
                sweep = i
                break
            }
        }
        if (sweep < 0) {
            return Outcome(LitStage.IDM_CONFIRMED, "LiT: IDM mapped; waiting for price to sweep it.", withIdm.copy(inducement = idmPending))
        }
        val idm = idmPending.copy(confirmationIndex = sweep, swept = true)
        val withSweep = withIdm.copy(inducement = idm)

        // Tap of the POI after the sweep.
        val touches = { i: Int -> if (bull) candles[i].low <= zoneHigh else candles[i].high >= zoneLow }
        var tap = -1
        for (i in sweep..last) {
            if (touches(i)) {
                tap = i
                break
            }
            if (closedThrough(i)) return Outcome(stageAfterBreak, "LiT: POI broken.", withSweep)
        }
        if (tap < 0) {
            return if (last - e > cfg.maxPoiAgeBars) {
                Outcome(LitStage.SCANNING, "LiT: POI expired before price returned.", withSweep)
            } else {
                Outcome(LitStage.POI_READY, "LiT: IDM swept; waiting for price to reach the extreme POI.", withSweep)
            }
        }
        if (tap - e > cfg.maxPoiAgeBars) {
            return Outcome(LitStage.SCANNING, "LiT: POI reached too late; setup expired.", withSweep)
        }
        val tapped = withSweep.copy(poi = poi(true))

        // Dealing range: origin extreme to the leg's far extreme before the tap.
        val legFar = if (bull) (e..tap).maxOf { candles[it].high } else (e..tap).minOf { candles[it].low }
        val equilibrium = (legExtreme + legFar) / 2.0
        val poiMid = (zoneLow + zoneHigh) / 2.0
        val discountOk = if (bull) poiMid <= equilibrium else poiMid >= equilibrium
        if (cfg.requireDirectionalZone && !discountOk) {
            return Outcome(LitStage.RETEST_READY, "LiT: POI is not in the ${if (bull) "discount" else "premium"} half of the leg.", tapped)
        }

        // Confirmation inside the POI.
        val confirmBy = (tap + CONFIRM_BARS).coerceAtMost(last)
        var confirm = -1
        for (c in tap..confirmBy) {
            if (closedThrough(c)) return Outcome(LitStage.SCANNING, "LiT: POI failed; closed through the zone.", tapped)
            if (!cfg.requireConfirmation) {
                val rejects = if (bull) candles[c].close > candles[c].open else candles[c].close < candles[c].open
                if (rejects) {
                    confirm = c
                    break
                }
                continue
            }
            val internal = minors.lastOrNull {
                it.high == bull && it.index >= idmSwing.index && it.confirmation < c
            }?.price ?: if (bull) candles[tap].high else candles[tap].low
            val shifted = if (bull) candles[c].close > internal else candles[c].close < internal
            val strong = !cfg.requireScob || isStrongBody(candles[c], bull)
            if (shifted && strong) {
                confirm = c
                break
            }
        }
        if (confirm < 0) {
            return if (confirmBy < tap + CONFIRM_BARS) {
                Outcome(LitStage.RETEST_READY, "LiT: POI reached; waiting for an internal CHOCH inside it.", tapped)
            } else {
                Outcome(LitStage.SCANNING, "LiT: POI reached but never confirmed; setup expired.", tapped)
            }
        }
        if (confirm != last) {
            return Outcome(LitStage.RETEST_READY, "LiT: setup already confirmed on an earlier candle.", tapped)
        }

        if (cfg.sessionFilter && timeframeMs < HOUR_MS && !inKillZone(candles[confirm].timestamp)) {
            return Outcome(LitStage.RETEST_READY, "LiT: confirmed outside the London / New York sessions.", tapped)
        }

        val htfBias = htf?.let { htfBias(it, candles[confirm].timestamp + timeframeMs, cfg) }
        val htfKnown = htfBias != null
        val htfAligned = htfBias?.direction == d
        if (cfg.requireHtfBias && htfKnown && !htfAligned) {
            val label = htfBias?.direction?.name?.lowercase() ?: "neutral"
            return Outcome(LitStage.RETEST_READY, "LiT: against the ${htf.timeframe.label} bias ($label).", tapped)
        }

        val divergence = if (cfg.requirePoiDivergence) {
            poiDivergence.detect(
                candles = candles,
                retestIndex = confirm,
                direction = d,
                lookback = cfg.poiDivergenceLookbackBars,
                rsiPeriod = cfg.poiDivergenceRsiPeriod,
                minRsiGap = cfg.poiDivergenceMinRsiGap,
                pivotLeft = cfg.swingLeftBars,
                pivotRight = cfg.swingRightBars,
            ) ?: return Outcome(LitStage.RETEST_READY, "LiT: confirmed; waiting for RSI divergence at the POI.", tapped)
        } else {
            null
        }

        val atr = averageRange(candles, confirm)
            ?: return Outcome(LitStage.RETEST_READY, "LiT: volatility is not measurable.", tapped)
        val entry = candles[confirm].close
        val reaction = if (bull) (tap..confirm).minOf { candles[it].low } else (tap..confirm).maxOf { candles[it].high }
        val stop = if (bull) reaction - atr * cfg.stopAtrBuffer else reaction + atr * cfg.stopAtrBuffer
        val risk = abs(entry - stop)
        if (!entry.isFinite() || !stop.isFinite() || entry <= 0.0 || stop <= 0.0 || risk <= MIN_PRICE_EPSILON) {
            return Outcome(LitStage.RETEST_READY, "LiT: invalid entry/risk geometry.", tapped)
        }

        val targets = targets(candles, majors, confirm, entry, legFar, bull)
        val tpIndex = targets.indexOfFirst { abs(it - entry) / risk >= cfg.minRiskReward }
        if (tpIndex < 0) {
            return Outcome(LitStage.RETEST_READY, "LiT: no liquidity target pays ${format2(cfg.minRiskReward)}R.", tapped)
        }
        val target = targets[tpIndex]
        val target2 = targets.getOrNull(tpIndex + 1)
        val rr = abs(target - entry) / risk

        val deepDiscount = if (bull) {
            poiMid <= legExtreme + (legFar - legExtreme) * DEEP_FRACTION
        } else {
            poiMid >= legExtreme - (legExtreme - legFar) * DEEP_FRACTION
        }
        val score = score(displacementAtr, originSweep, fvg, htfKnown, htfAligned, rr, deepDiscount)
        if (score < cfg.minConfidence) {
            return Outcome(LitStage.RETEST_READY, "LiT: setup quality $score is below ${cfg.minConfidence}.", tapped)
        }

        val confirmations = buildList {
            add(event.type.name)
            add("DISPLACEMENT_${format2(displacementAtr)}ATR")
            if (fvg) add("FVG")
            if (originSweep) add("ORIGIN_SWEEP")
            add("POI_EXTREME")
            add("IDM_SWEPT")
            add(if (cfg.requireConfirmation) "INTERNAL_CHOCH" else "POI_REJECTION")
            if (discountOk) add(if (bull) "DISCOUNT" else "PREMIUM")
            htfBias?.let { add(if (htfAligned) "HTF_${it.timeframe.label}_ALIGNED" else "HTF_${it.timeframe.label}_NEUTRAL") }
                ?: add("HTF_NA")
            divergence?.let { add("POI_DIVERGENCE_${format2(it.rsiGap)}") }
            add("RR_${format2(rr)}")
            target2?.let { add("TP2_AVAILABLE") }
            add("NON_REPAINT")
        }
        val rationale = "LiT ${if (bull) "buy" else "sell"}: ${event.type} with displacement -> " +
            "first pullback IDM swept -> extreme POI tapped -> " +
            (if (cfg.requireConfirmation) "internal CHOCH" else "rejection candle") +
            (if (htfAligned) " with ${htfBias?.timeframe?.label} bias" else "") + "."
        return Outcome(
            stage = LitStage.VALIDATED,
            narrative = rationale,
            context = tapped,
            setup = Setup(
                direction = d,
                entry = entry,
                stop = stop,
                target = target,
                target2 = target2,
                score = score,
                breakIndex = e,
                sweepIndex = sweep,
                confirmationIndex = confirm,
                confirmations = confirmations,
                rationale = rationale,
            ),
        )
    }

    private data class Bias(val timeframe: Timeframe, val direction: Direction?)

    /** Last structural break on the HTF bars closed by [closeMs]; null when too few bars. */
    private fun htfBias(htf: LitHtfContext, closeMs: Long, cfg: LitConfig): Bias? {
        val htfMs = htf.timeframe.minutes * 60_000L
        val closed = htf.candles.filter { it.timestamp + htfMs <= closeMs }
        if (closed.size < HTF_MIN_BARS) return null
        val swings = swings(closed, HTF_PIVOT_BARS, HTF_PIVOT_BARS)
        val breaks = rawBreaks(closed, swings, 0, cfg.breakMode)
        return Bias(htf.timeframe, breaks.lastOrNull()?.direction ?: inferTrend(swings))
    }

    private fun targets(
        candles: List<Candle>,
        majors: List<Swing>,
        confirm: Int,
        entry: Double,
        legFar: Double,
        bull: Boolean,
    ): List<Double> {
        val beyond = { p: Double -> if (bull) p > entry else p < entry }
        val start = (confirm - TARGET_LOOKBACK).coerceAtLeast(0)
        val rangeExtreme = if (bull) (start..confirm).maxOf { candles[it].high } else (start..confirm).minOf { candles[it].low }
        val pools = majors.filter { it.high == bull && it.confirmation <= confirm }.map { it.price } +
            listOf(legFar, rangeExtreme)
        val distinct = pools.filter { it.isFinite() && it > 0.0 && beyond(it) }.distinct()
        return if (bull) distinct.sorted() else distinct.sortedDescending()
    }

    private fun score(
        displacementAtr: Double,
        originSweep: Boolean,
        fvg: Boolean,
        htfKnown: Boolean,
        htfAligned: Boolean,
        rr: Double,
        deep: Boolean,
    ): Int {
        val displacement = ((displacementAtr / 2.0) * 15.0).coerceIn(0.0, 15.0)
        val htf = when {
            htfAligned -> 10.0
            !htfKnown -> 4.0
            else -> 0.0
        }
        val reward = ((rr / 4.0) * 10.0).coerceIn(0.0, 10.0)
        val total = 40.0 + displacement + (if (originSweep) 12.0 else 0.0) + (if (fvg) 8.0 else 0.0) +
            htf + reward + (if (deep) 5.0 else 2.0)
        return total.roundToInt().coerceIn(0, 100)
    }

    /** Did the leg origin take out the most recent opposite swing before it? */
    private fun sweptLiquidityAt(majors: List<Swing>, origin: Int, extreme: Double, bull: Boolean): Boolean {
        val prior = majors.lastOrNull { it.high != bull && it.confirmation < origin && it.index < origin }
            ?: return false
        return if (bull) extreme < prior.price else extreme > prior.price
    }

    private fun swings(candles: List<Candle>, left: Int, right: Int): List<Swing> {
        val out = ArrayList<Swing>()
        for (index in left until candles.size - right) {
            val c = candles[index]
            var high = true
            var low = true
            for (o in 1..left) {
                if (c.high <= candles[index - o].high) high = false
                if (c.low >= candles[index - o].low) low = false
            }
            for (o in 1..right) {
                if (c.high < candles[index + o].high) high = false
                if (c.low > candles[index + o].low) low = false
            }
            if (high) out += Swing(true, c.high, index, index + right)
            if (low) out += Swing(false, c.low, index, index + right)
        }
        return out
    }

    private fun classifyBreaks(candles: List<Candle>, majors: List<Swing>, cfg: LitConfig): List<Break> {
        val lookbackStart = (candles.lastIndex - cfg.maxPoiAgeBars - cfg.setupLookback).coerceAtLeast(0)
        val raw = rawBreaks(candles, majors, lookbackStart, cfg.breakMode)
        var trend = inferTrend(majors.filter { it.confirmation < lookbackStart })
        return raw.map { event ->
            val type = if (trend == null || trend == event.direction) BreakType.BOS else BreakType.CHOCH
            trend = event.direction
            event.copy(type = type)
        }
    }

    private fun rawBreaks(candles: List<Candle>, swings: List<Swing>, from: Int, mode: LitBreakMode): List<Break> {
        val last = candles.lastIndex
        return swings.mapNotNull { s ->
            val direction = if (s.high) Direction.BULLISH else Direction.BEARISH
            val start = maxOf(s.confirmation, s.index + 1, from)
            if (start > last) return@mapNotNull null
            val at = (start..last).firstOrNull { breaks(candles[it], s.price, direction, mode) } ?: return@mapNotNull null
            Break(BreakType.BOS, direction, s.price, s.index, at)
        }
            .groupBy { it.direction to it.index }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.swingIndex } }
            .sortedWith(compareBy<Break> { it.index }.thenBy { it.swingIndex })
    }

    private fun breaks(c: Candle, level: Double, d: Direction, mode: LitBreakMode): Boolean {
        if (!level.isFinite() || level <= 0.0) return false
        val bull = d == Direction.BULLISH
        return when (mode) {
            LitBreakMode.SHADOW -> if (bull) c.high > level else c.low < level
            LitBreakMode.BODY -> if (bull) c.close > level else c.close < level
            LitBreakMode.BODY_PLUS_SWEEP -> if (bull) c.high > level && c.close > level else c.low < level && c.close < level
        }
    }

    private fun inferTrend(swings: List<Swing>): Direction? {
        val highs = swings.filter { it.high }.takeLast(2)
        val lows = swings.filter { !it.high }.takeLast(2)
        if (highs.size < 2 || lows.size < 2) return null
        return when {
            highs[1].price > highs[0].price && lows[1].price > lows[0].price -> Direction.BULLISH
            highs[1].price < highs[0].price && lows[1].price < lows[0].price -> Direction.BEARISH
            else -> null
        }
    }

    private fun isStrongBody(c: Candle, bull: Boolean): Boolean {
        if (c.range <= 0.0) return false
        val directional = if (bull) c.close > c.open else c.close < c.open
        return directional && c.bodySize / c.range >= STRONG_BODY_FRACTION
    }

    private fun inKillZone(timestamp: Long): Boolean {
        val hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = timestamp }
            .get(Calendar.HOUR_OF_DAY)
        return hour in LONDON_START until LONDON_END || hour in NEW_YORK_START until NEW_YORK_END
    }

    private fun averageRange(candles: List<Candle>, endIndex: Int): Double? {
        if (endIndex < 0) return null
        val start = (endIndex - ATR_WINDOW + 1).coerceAtLeast(0)
        val values = (start..endIndex.coerceAtMost(candles.lastIndex))
            .map { candles[it].range }
            .filter { it.isFinite() && it > 0.0 }
        if (values.isEmpty()) return null
        return values.average().takeIf { it.isFinite() && it > 0.0 }
    }

    private fun Break.toLevel() = LitLevel(
        type = if (type == BreakType.CHOCH) LitEventType.CHOCH else LitEventType.BOS,
        direction = direction,
        price = level,
        originIndex = swingIndex,
        confirmationIndex = index,
    )

    private fun idle(narrative: String) = Outcome(LitStage.SCANNING, narrative, LitProContext(notes = listOf(narrative)))

    private fun format2(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)

    private companion object {
        const val MINOR_PIVOT_BARS = 1
        const val HTF_PIVOT_BARS = 2
        const val HTF_MIN_BARS = 30
        const val OB_SEARCH_BARS = 4
        const val CONFIRM_BARS = 8
        const val TARGET_LOOKBACK = 160
        const val ATR_WINDOW = 14
        const val DEEP_FRACTION = 0.35
        const val STRONG_BODY_FRACTION = 0.45
        const val DISPLACEMENT_BODY_FRACTION = 0.6
        const val MIN_PRICE_EPSILON = 1e-9
        const val HOUR_MS = 3_600_000L
        const val LONDON_START = 7
        const val LONDON_END = 11
        const val NEW_YORK_START = 12
        const val NEW_YORK_END = 16
    }
}
