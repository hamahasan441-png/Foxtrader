package com.foxtrader.app.domain.usecase.ai.agents

import com.foxtrader.app.domain.model.AgentContext
import com.foxtrader.app.domain.model.AgentInsight
import com.foxtrader.app.domain.model.AgentName
import com.foxtrader.app.domain.model.AgentOutput
import com.foxtrader.app.domain.model.AgentStatus
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.usecase.ai.TradingAgent
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepConfig
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepEngine
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquidityLevel
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepAnalysis
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepTrackRecord
import com.foxtrader.app.domain.usecase.signalintel.ConfirmedBarPolicy
import java.util.Locale

/**
 * Lets Master AI see the Liquidity Sweep indicator exactly as the chart runs it.
 *
 * It runs the same [LiquiditySweepEngine] with the same settings on the closed
 * bars only, and reports what that engine reports and nothing more:
 *
 * - a signal confirmed on the newest closed bar, or one entered within the
 *   entry window that has hit neither stop nor target, votes for its direction;
 * - a sweep that has reclaimed and still waits for its entry votes too, but is
 *   never worth more than an even chance, because the entry may never come;
 * - anything else is neutral. The narrative still says what the engine sees.
 *
 * Each vote carries the `LIQUIDITY_SWEEP` and `SWEEP` tags, which is what the
 * Master Decision Engine counts as its liquidity-sweep confluence.
 *
 * Confidence is measured, not asserted: the share of finished signals on the
 * same bars that reached their target, smoothed, and only once at least
 * [MIN_SAMPLE] of them have finished. Below that it is 50, an honest "unknown".
 */
class LiquiditySweepAgent(
    private val engine: LiquiditySweepEngine,
    private val config: () -> LiquiditySweepConfig = { LiquiditySweepConfig() },
    private val clock: () -> Long = System::currentTimeMillis,
) : TradingAgent {

    override val name = AgentName.LIQUIDITY_SWEEP
    override val description =
        "Canonical Liquidity Sweep: higher-timeframe bias, swept and reclaimed liquidity, retest entry."
    override val version = "1.0.0"

    override fun analyze(context: AgentContext): AgentOutput {
        val start = System.nanoTime()
        val confirmed = ConfirmedBarPolicy.latestConfirmedIndex(context.candles, context.timeframe, clock())
        if (confirmed < 0) return neutralOutput(name, "Liquidity Sweep: no closed bar yet.", start)

        // A bounded window keeps the agent cheap in AI-scored backtests. It is
        // far longer than the settling distance, so the newest bars, the only
        // ones a vote is taken from, are unaffected.
        val from = (confirmed + 1 - WINDOW_BARS).coerceAtLeast(0)
        val candles = context.candles.subList(from, confirmed + 1)
        val settings = config()
        if (candles.size < engine.minimumBars(settings)) {
            return neutralOutput(name, "Liquidity Sweep: not enough closed bars (${candles.size}).", start)
        }

        val analysis = runCatching { engine.analyze(context.symbol, context.timeframe, candles, settings) }
            .getOrElse { return neutralOutput(name, "Liquidity Sweep could not run: ${it.message}", start) }
        if (analysis.levels.isEmpty() && analysis.bias == null) {
            return neutralOutput(name, analysis.statusText, start)
        }

        val last = candles.lastIndex
        val evidence = evidenceConfidence(analysis.record)
        val window = "last ${candles.size} closed bars"
        val vote = vote(analysis, last, settings, evidence)
        val narrative = buildString {
            append("Liquidity Sweep (${context.timeframe.label}): ${analysis.statusText}. ")
            append(nearestLevels(analysis.activeLevels, candles.last().close))
            append(analysis.record.summary()).append(" ($window). ")
            append(confidenceNote(analysis.record))
        }

        return AgentOutput(
            agentName = name,
            status = AgentStatus.COMPLETE,
            bias = biasFrom(vote?.direction),
            confidence = vote?.confidence ?: 0.0,
            insights = listOfNotNull(vote),
            narrative = narrative,
            processingTimeMs = elapsedMs(start),
            timestamp = clock(),
        )
    }

    private fun vote(
        analysis: LiquiditySweepAnalysis,
        last: Int,
        settings: LiquiditySweepConfig,
        evidence: Double,
    ): AgentInsight? {
        val fresh = analysis.signals.lastOrNull { it.entryIndex == last }
        if (fresh != null) {
            return insight(
                type = "LIQUIDITY_SWEEP_ENTRY",
                direction = fresh.direction,
                confidence = evidence,
                price = fresh.entry,
                timestamp = fresh.timestamp,
                barIndex = fresh.entryIndex,
                detail = "Signal on the newest closed bar: entry ${f(fresh.entry)}, stop ${f(fresh.stop)}, " +
                    "target ${f(fresh.target)}. " + fresh.reasons.joinToString("; "),
                extraTags = listOf("ENTRY", fresh.entryType.name),
            )
        }

        val pending = analysis.pending
        if (pending != null) {
            return insight(
                type = "LIQUIDITY_SWEEP_SETUP",
                direction = pending.direction,
                // The entry may never form, so a waiting setup is never worth
                // more than an even chance, whatever the record says.
                confidence = minOf(evidence, PENDING_CAP),
                price = pending.sweep.level.price,
                timestamp = pending.sweep.timestamp,
                barIndex = pending.sweep.reclaimIndex,
                detail = "Sweep of ${pending.sweep.level.source.name} ${f(pending.sweep.level.price)} " +
                    "(${pending.sweep.level.timeframe.label}) reclaimed; waiting for the entry until " +
                    "${pending.expiresAtIndex - last} more bars, void at ${f(pending.invalidation)}.",
                extraTags = listOf("PENDING"),
            )
        }

        val open = analysis.openSignal
        if (open != null && last - open.entryIndex < settings.entryWindowBars) {
            return insight(
                type = "LIQUIDITY_SWEEP_OPEN",
                direction = open.direction,
                confidence = evidence,
                price = open.entry,
                timestamp = open.timestamp,
                barIndex = open.entryIndex,
                detail = "Signal from ${last - open.entryIndex} bars ago still open: entry ${f(open.entry)}, " +
                    "stop ${f(open.stop)}, target ${f(open.target)}.",
                extraTags = listOf("OPEN"),
            )
        }
        return null
    }

    private fun insight(
        type: String,
        direction: Direction,
        confidence: Double,
        price: Double,
        timestamp: Long,
        barIndex: Int,
        detail: String,
        extraTags: List<String>,
    ) = AgentInsight(
        id = "$name-$type-$timestamp-$direction",
        agentName = name,
        type = type,
        direction = direction,
        confidence = confidence,
        price = price,
        timestamp = timestamp,
        barIndex = barIndex,
        detail = detail,
        weight = INSIGHT_WEIGHT,
        tags = listOf("LIQUIDITY_SWEEP", "SWEEP", "CANONICAL", "NON_REPAINT") + extraTags,
    )

    private fun nearestLevels(levels: List<LiquidityLevel>, price: Double): String {
        val above = levels.filter { it.aboveMarket && it.price > price }.minByOrNull { it.price - price }
        val below = levels.filter { !it.aboveMarket && it.price < price }.maxByOrNull { it.price }
        if (above == null && below == null) return ""
        return buildString {
            append("Untaken liquidity")
            above?.let { append(" above ${f(it.price)} (${it.source.name} ${it.timeframe.label})") }
            if (above != null && below != null) append(",")
            below?.let { append(" below ${f(it.price)} (${it.source.name} ${it.timeframe.label})") }
            append(". ")
        }
    }

    private fun confidenceNote(record: SweepTrackRecord): String =
        if (record.resolved < MIN_SAMPLE) {
            "Confidence is 50: fewer than $MIN_SAMPLE finished signals, too few to measure."
        } else {
            String.format(
                Locale.US,
                "Confidence %.0f%% is the smoothed share of %d finished signals that reached the target.",
                evidenceConfidence(record),
                record.resolved,
            )
        }

    private fun f(value: Double) = String.format(Locale.US, "%.5f", value)

    companion object {
        /** Closed bars handed to the engine. */
        const val WINDOW_BARS = 2_500

        /** Finished signals needed before the record may move confidence away from 50. */
        const val MIN_SAMPLE = 20

        const val PENDING_CAP = 50.0
        private const val INSIGHT_WEIGHT = 1.5

        /**
         * Share of finished signals that reached the target, with one win and
         * one loss added so a short lucky run cannot read as certainty. 50 when
         * fewer than [MIN_SAMPLE] have finished.
         */
        fun evidenceConfidence(record: SweepTrackRecord): Double {
            if (record.resolved < MIN_SAMPLE) return 50.0
            return (100.0 * (record.targets + 1) / (record.resolved + 2)).coerceIn(0.0, 100.0)
        }
    }
}
