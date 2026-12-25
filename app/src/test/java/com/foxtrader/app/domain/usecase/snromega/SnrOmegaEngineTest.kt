package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.SignalProfile
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrLifecycle
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRejection
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class SnrOmegaEngineTest {

    private val config = SnrOmegaConfig(
        useExecutionZones = true, higherTimeframes = listOf(Timeframe.M15, Timeframe.H1),
        minEvidence = 0, breakoutEntry = SnrBreakoutEntry.BOTH,
    )
    private val bars = SnrFixtures.randomWalk(4_000, seed = 101)

    private fun fold(candles: List<Candle>, config: SnrOmegaConfig = this.config): SnrOmegaAnalysis =
        SnrOmegaEngine().analyze("XAUUSD", "TEST", Timeframe.M5, candles, config)

    @Test
    fun `nothing already published changes when more bars arrive`() {
        val full = SnrFixtures.session(config).also { s -> bars.forEach { s.append(it) } }.analysis()
        assertTrue(full.signals.size > 20 && full.snapshots.size > 200)
        for (cut in listOf(200, 777, 1_500, 2_345, 3_999)) {
            val prefix = SnrFixtures.session(config).also { s -> bars.take(cut).forEach { s.append(it) } }.analysis()
            val until = bars[cut - 1].timestamp
            assertEquals("signals at $cut", prefix.signals, full.signals.filter { it.timestamp <= until })
            assertEquals("snapshots at $cut", prefix.snapshots, full.snapshots.filter { it.timestamp <= until })
            assertEquals("outcomes at $cut", prefix.outcomes, full.outcomes.filter { it.resolvedTimestamp <= until })
            val later = (full.zones + full.archivedZones).associateBy { it.id }
            for (zone in prefix.zones.filter { it.confirmedTimestamp != null }) {
                val now = later.getValue(zone.id)
                assertEquals(zone.lower to zone.upper, now.lower to now.upper)
                assertEquals(zone.confirmedTimestamp, now.confirmedTimestamp)
                assertEquals(zone.transitions, now.transitions.take(zone.transitions.size))
                assertEquals(zone.reactionsAtr, now.reactionsAtr.take(zone.reactionsAtr.size))
            }
        }
    }

    @Test
    fun `future prices cannot reach the past`() {
        val cut = 2_000
        val altered = bars.take(cut) + SnrFixtures.randomWalk(500, seed = 9, start = bars[cut - 1].close)
            .mapIndexed { i, c -> c.copy(timestamp = bars[cut].timestamp + i * SnrFixtures.M5) }
        val until = bars[cut - 1].timestamp
        assertEquals(
            fold(bars.take(2_500)).signals.filter { it.timestamp <= until },
            fold(altered).signals.filter { it.timestamp <= until },
        )
    }

    @Test
    fun `growing one bar at a time equals one pass, for live, replay and backtest`() {
        val engine = SnrOmegaEngine()
        var live = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(1_000), config)
        for (n in 1_001..1_400) live = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(n), config)
        val once = fold(bars.take(1_400))
        assertEquals(once, live)

        var replay = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(1_400), config, SnrScope.REPLAY)
        assertEquals(once, replay)
        replay = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(900), config, SnrScope.REPLAY)
        assertEquals("stepping back recomputes honestly", fold(bars.take(900)), replay)

        val strategy = engine.backtestFunction("XAUUSD", "TEST", Timeframe.M5, bars.take(1_400), config)
        val visible = bars.take(1_400)
        val traded = visible.indices.mapNotNull { strategy(visible, it) }
        assertEquals(once.signals.map { it.timestamp to it.entry }, traded.map { it.timestamp to it.entry })
        assertEquals(once.signals.map { it.stopLoss to it.takeProfit }, traded.map { it.stopLoss to it.takeProfit })
    }

    @Test
    fun `trimming old bars from the front continues, changing a kept bar starts over`() {
        val engine = SnrOmegaEngine()
        engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(2_000), config)
        val trimmed = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.subList(400, 2_010), config)
        assertEquals("nothing forgotten", fold(bars.take(2_010)), trimmed)

        val revised = bars.take(2_010).toMutableList()
        revised[1_990] = revised[1_990].let { it.copy(high = it.high + 5.0) }
        assertEquals(fold(revised), engine.analyze("XAUUSD", "TEST", Timeframe.M5, revised, config))
        val older = bars.take(2_010)
        assertEquals("older history loaded", fold(older), engine.analyze("XAUUSD", "TEST", Timeframe.M5, older, config))
    }

    @Test
    fun `symbols, providers, timeframes and scopes never share zones`() {
        val engine = SnrOmegaEngine()
        val a = engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(1_500), config)
        val other = SnrFixtures.randomWalk(1_500, seed = 55)
        val b = engine.analyze("EURUSD", "TEST", Timeframe.M5, other, config)
        val c = engine.analyze("XAUUSD", "OTHER", Timeframe.M5, other, config)
        assertEquals(a, engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars.take(1_500), config))
        assertTrue(a.zones.none { z -> z.id in (b.zones + c.zones).map { it.id } })
        assertTrue(b.zones.all { it.symbol == "EURUSD" } && c.zones.all { it.provider == "OTHER" })
        val m15 = engine.analyze(
            "XAUUSD", "TEST", Timeframe.M15, SnrFixtures.randomWalk(1_500, 5, step = 3 * SnrFixtures.M5),
            config.copy(higherTimeframes = listOf(Timeframe.H1)),
        )
        assertTrue(m15.zones.all { it.timeframe == Timeframe.M15 })
    }

    @Test
    fun `bad data is refused with a reason and never analysed`() {
        fun reason(candles: List<Candle>) = fold(candles).waitReasons.single()
        assertEquals(SnrRejection.WARM_UP, reason(emptyList()))
        assertEquals(SnrRejection.WARM_UP, reason(bars.take(20)))
        val good = bars.take(300)
        assertEquals(SnrRejection.INVALID_DATA, reason(good + good.last()))
        assertEquals(SnrRejection.INVALID_DATA, reason(good + good[100]))
        assertEquals(SnrRejection.INVALID_DATA, reason(good.dropLast(1) + good.last().copy(close = Double.NaN)))
        assertEquals(SnrRejection.INVALID_DATA, reason(good.dropLast(1) + good.last().copy(high = Double.POSITIVE_INFINITY)))
        assertTrue(fold(good + good.last()).zones.isEmpty())
    }

    @Test
    fun `the fold itself ignores duplicates, late and broken bars`() {
        val session = SnrFixtures.session(config)
        bars.take(500).forEach { session.append(it) }
        val before = session.analysis()
        assertEquals(SnrOmegaSession.Append.DUPLICATE, session.append(bars[499]))
        assertEquals(SnrOmegaSession.Append.OUT_OF_ORDER, session.append(bars[200]))
        assertEquals(SnrOmegaSession.Append.INVALID, session.append(bars[500].copy(low = Double.NaN)))
        assertEquals(before, session.analysis())
    }

    @Test
    fun `cancelling mid-fold leaves a state the next call can finish`() {
        val engine = SnrOmegaEngine()
        var calls = 0
        assertThrows(CancellationException::class.java) {
            engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars, config) {
                if (++calls == 5) throw CancellationException("switched symbol")
            }
        }
        assertEquals(fold(bars), engine.analyze("XAUUSD", "TEST", Timeframe.M5, bars, config))
    }

    @Test
    fun `work in progress and retained history stay bounded`() {
        val session = SnrOmegaSession("XAUUSD", "TEST", Timeframe.M5, config, null)
        var most = 0
        SnrFixtures.randomWalk(40_000, seed = 7).forEach { session.append(it); most = maxOf(most, session.openEncounterCount) }
        assertTrue("open encounters peaked at $most", most < 120)
        val result = session.analysis()
        assertTrue(result.zones.count { it.lifecycle.isTradable } <= config.maxActiveZones + 5)
        val limits = SnrRetention()
        assertTrue(result.archivedZones.size <= limits.zones && result.snapshots.size <= limits.snapshots)
        assertTrue(result.signals.size <= limits.signals && result.results.size == result.signals.size)
        assertTrue(result.stats.zonesConfirmed > limits.zones)
    }

    @Test
    fun `view and alert settings never trigger a different computation`() {
        val shown = config.copy(
            enabled = true, visualMode = SnrVisualMode.RESEARCH, maxVisibleZones = 20, showSignals = false, alertsEnabled = true,
        )
        assertEquals(config.engineKey(), shown.engineKey())
        assertEquals(config.version(), shown.version())
        assertNotEquals(config.version(), config.copy(minDisplacementAtr = 2.0).version())
    }

    @Test
    fun `any stored configuration is made safe`() {
        val broken = SnrOmegaConfig(
            swingLeftBars = -5, atrPeriod = 0, minWidthAtr = Double.NaN, maxWidthAtr = -1.0, approachFarAtr = 0.0,
            approachMidAtr = 9.0, approachNearAtr = 9.0, targetRewardRisk = Double.POSITIVE_INFINITY, minProbabilitySamples = 0,
        ).sanitized()
        assertTrue(broken.approachNearAtr < broken.approachMidAtr && broken.approachMidAtr < broken.approachFarAtr)
        assertTrue(broken.minWidthAtr <= broken.maxWidthAtr)
        assertTrue(broken.targetRewardRisk >= broken.minRewardRisk && broken.minProbabilitySamples >= 30)
        assertEquals(broken, broken.sanitized())
        SignalProfile.entries.forEach { assertEquals(SnrOmegaConfig.preset(it), SnrOmegaConfig.preset(it).sanitized()) }
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(config, json.decodeFromString<SnrOmegaConfig>(json.encodeToString(config)))
        assertEquals(SnrOmegaConfig(), json.decodeFromString<SnrOmegaConfig>("""{"removedSetting":1}"""))
    }

    @Test
    fun `ladders only ever look up`() {
        for (timeframe in Timeframe.entries) for (ladder in SnrLadder.entries) {
            val chosen = SnrOmegaConfig(ladder = ladder).ladderFor(timeframe)
            assertTrue(chosen.all { it.minutes > timeframe.minutes })
            assertEquals(chosen.sortedBy { it.minutes }, chosen)
        }
        // With nothing above it, a timeframe falls back to its own swings.
        val session = SnrOmegaSession("X", "T", Timeframe.W1, SnrOmegaConfig(), null)
        SnrFixtures.randomWalk(400, seed = 2, step = 7 * 86_400_000L).forEach { session.append(it) }
        assertTrue(session.analysis().stats.zonesConfirmed > 0)
    }

    @Test
    fun `an early warning is never executable and a stale or blocked setup is not ready`() {
        val signalled = SnrFixtures.withSupport().walk(104.0).walk(97.5).bar(97.5, 97.6, 96.8, 97.4).bar(97.4, 98.9, 97.3, 98.8)
        val setup = SnrFixtures.run(signalled)
        val justClosed = signalled.candles.last().timestamp + SnrFixtures.M5 + 1_000
        fun judge(now: Long = justClosed, spread: Double? = 0.05, vetoed: Boolean = false, replay: Boolean = false) =
            SnrExecutionGate.judge(setup, Timeframe.M5, now, SnrFixtures.chartOnly, spread, vetoed, replay)
        assertEquals(SnrReadiness.EXECUTABLE, judge().readiness)
        assertEquals(listOf(SnrRejection.SPREAD_UNKNOWN), judge(spread = null).reasons)
        assertEquals(listOf(SnrRejection.SPREAD_TOO_WIDE), judge(spread = 5.0).reasons)
        assertEquals(listOf(SnrRejection.RISK_VETO), judge(vetoed = true).reasons)
        assertEquals(listOf(SnrRejection.HISTORICAL), judge(replay = true).reasons)
        assertEquals(listOf(SnrRejection.STALE_DATA), judge(now = justClosed + 2 * SnrFixtures.M5).reasons)
        assertTrue(listOf(judge(spread = null), judge(vetoed = true)).all { it.readiness == SnrReadiness.CONFIRMED_SETUP })

        val near = SnrFixtures.withSupport().walk(104.0).walk(97.5, 0.5)
        val warning = SnrExecutionGate.judge(
            SnrFixtures.run(near), Timeframe.M5, near.candles.last().timestamp + SnrFixtures.M5, SnrFixtures.chartOnly, 0.05,
        )
        assertEquals(SnrReadiness.EARLY_WARNING, warning.readiness)
        assertEquals(null, warning.signal)
    }

    @Test
    fun `cost per bar does not grow with history`() {
        val long = SnrFixtures.randomWalk(60_000, seed = 88)
        val session = SnrOmegaSession("XAUUSD", "TEST", Timeframe.M5, config, null)
        long.take(20_000).forEach { session.append(it) }
        val first = time { long.subList(20_000, 40_000).forEach { session.append(it) } }
        val second = time { long.subList(40_000, 60_000).forEach { session.append(it) } }
        // Generous: this guards against accidental quadratic work, not against a busy machine.
        assertTrue("first $first ns, second $second ns", second < first * 3)
        assertTrue(session.analysis().zones.any { it.lifecycle != SnrLifecycle.CANDIDATE })
    }

    private inline fun time(block: () -> Unit): Long = System.nanoTime().let { start -> block(); System.nanoTime() - start }
}
