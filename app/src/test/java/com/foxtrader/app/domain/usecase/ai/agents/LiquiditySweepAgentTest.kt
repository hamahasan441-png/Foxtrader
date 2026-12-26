package com.foxtrader.app.domain.usecase.ai.agents

import com.foxtrader.app.domain.model.AgentContext
import com.foxtrader.app.domain.model.AgentName
import com.foxtrader.app.domain.model.Bias
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.CandleSource
import com.foxtrader.app.domain.model.RequiredConfluence
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.ai.AgentOrchestrator
import com.foxtrader.app.domain.usecase.ai.MasterDecisionEngine
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepConfig
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepEngine
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepFixtures
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepState
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepTrackRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Master AI sees the Liquidity Sweep indicator as the chart runs it, on closed
 * bars only, and its confidence is the measured record rather than a claim.
 */
class LiquiditySweepAgentTest {

    private val engine = LiquiditySweepEngine(AnalyzeMarketStructureUseCase())
    private val candles = LiquiditySweepFixtures.m5Walk(2_400, seed = 1)
    private val full = engine.analyze(LiquiditySweepFixtures.SYMBOL, Timeframe.M5, candles)

    /** An agent whose clock stands just after the last bar of [bars] closed. */
    private fun agentAfter(bars: List<Candle>, config: LiquiditySweepConfig = LiquiditySweepConfig()) =
        LiquiditySweepAgent(engine, { config }, clock = { bars.last().timestamp + LiquiditySweepFixtures.M5_MILLIS })

    private fun context(bars: List<Candle>) = AgentContext(
        symbol = LiquiditySweepFixtures.SYMBOL,
        timeframe = Timeframe.M5,
        candles = bars,
    )

    @Test
    fun `a signal on the newest closed bar is a vote Master Decision counts as a sweep`() {
        val signal = full.signals.first { it.entryIndex >= 300 }
        val bars = candles.take(signal.entryIndex + 1)

        val output = agentAfter(bars).analyze(context(bars))

        assertEquals(AgentName.LIQUIDITY_SWEEP, output.agentName)
        assertEquals(biasFrom(signal.direction), output.bias)
        val vote = output.insights.single()
        assertEquals("LIQUIDITY_SWEEP_ENTRY", vote.type)
        assertEquals(signal.direction, vote.direction)
        assertEquals(signal.entry, vote.price!!, 1e-12)
        assertTrue(vote.tags.containsAll(listOf("LIQUIDITY_SWEEP", "SWEEP")))
        assertTrue(output.narrative, output.narrative.contains("before costs"))

        // The Master Decision Engine reads the tag as its liquidity-sweep confluence.
        val orchestrator = AgentOrchestrator().apply { registerAgent(agentAfter(bars)) }
        val result = orchestrator.analyze(context(bars))
        val decision = MasterDecisionEngine().evaluate(
            result.copy(signalDirection = signal.direction),
            CandleSource.LIVE,
        )
        assertTrue(RequiredConfluence.LIQUIDITY_SWEEP in decision.confluencePresent)
    }

    @Test
    fun `the forming bar is never read`() {
        val signal = full.signals.first { it.entryIndex >= 300 }
        val closed = candles.take(signal.entryIndex + 1)
        val forming = candles.take(signal.entryIndex + 2)

        // The clock stands inside the next bar: it has opened but not closed.
        val agent = LiquiditySweepAgent(engine, clock = { forming.last().timestamp + 1_000L })
        val withForming = agent.analyze(context(forming))
        val onlyClosed = agentAfter(closed).analyze(context(closed))

        assertEquals(onlyClosed.bias, withForming.bias)
        assertEquals(onlyClosed.insights.map { it.type to it.price }, withForming.insights.map { it.type to it.price })
    }

    @Test
    fun `a waiting setup votes but never above an even chance`() {
        val delayed = full.signals.filter { it.entryIndex > it.sweep.reclaimIndex && it.sweep.reclaimIndex >= 300 }
        var checked = 0
        delayed.forEach { signal ->
            val bars = candles.take(signal.sweep.reclaimIndex + 1)
            val analysis = engine.analyze(LiquiditySweepFixtures.SYMBOL, Timeframe.M5, bars)
            if (analysis.state != SweepState.WAIT_ENTRY) return@forEach
            checked++
            val output = agentAfter(bars).analyze(context(bars))
            val vote = output.insights.single()
            assertEquals("LIQUIDITY_SWEEP_SETUP", vote.type)
            assertEquals(analysis.pending!!.direction, vote.direction)
            assertTrue("a waiting setup claimed more than an even chance", vote.confidence <= LiquiditySweepAgent.PENDING_CAP)
            assertTrue("PENDING" in vote.tags)
        }
        assertTrue("no waiting setup was observed", checked > 0)
    }

    @Test
    fun `with nothing in progress the agent is neutral but still explains`() {
        val quiet = (300 until candles.size).firstOrNull { cut ->
            engine.analyze(LiquiditySweepFixtures.SYMBOL, Timeframe.M5, candles.take(cut + 1)).state == SweepState.BIAS_SET
        }
        requireNotNull(quiet) { "fixture must have a quiet bar" }
        val bars = candles.take(quiet + 1)
        val output = agentAfter(bars).analyze(context(bars))
        assertEquals(Bias.NEUTRAL, output.bias)
        assertEquals(0.0, output.confidence, 0.0)
        assertTrue(output.insights.isEmpty())
        assertTrue(output.narrative, output.narrative.contains("hunting a sweep"))
    }

    @Test
    fun `too little history is neutral, not an error`() {
        val bars = candles.take(50)
        val output = agentAfter(bars).analyze(context(bars))
        assertEquals(Bias.NEUTRAL, output.bias)
        assertTrue(output.insights.isEmpty())
    }

    @Test
    fun `confidence is the measured record, and 50 until there is one`() {
        fun record(targets: Int, stops: Int) = SweepTrackRecord(targets + stops, targets, stops, 0, 0.0)
        assertEquals(50.0, LiquiditySweepAgent.evidenceConfidence(record(15, 4)), 0.0)
        assertEquals(50.0, LiquiditySweepAgent.evidenceConfidence(record(15, 15)), 1e-9)
        assertEquals(100.0 * 21 / 32, LiquiditySweepAgent.evidenceConfidence(record(20, 10)), 1e-9)
        assertEquals(100.0 * 6 / 32, LiquiditySweepAgent.evidenceConfidence(record(5, 25)), 1e-9)
        assertTrue(LiquiditySweepAgent.evidenceConfidence(record(40, 0)) < 100.0)
    }
}
