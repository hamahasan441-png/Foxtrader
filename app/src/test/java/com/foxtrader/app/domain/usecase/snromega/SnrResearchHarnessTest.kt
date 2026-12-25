package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrExit
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import com.foxtrader.app.domain.usecase.snromega.model.SnrRole
import com.foxtrader.app.domain.usecase.snromega.model.SnrZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.Random
import kotlin.math.abs

/**
 * Repeats the real-data research of SNR_OMEGA_VALIDATION.md.
 *
 * Skipped unless `SNR_RESEARCH_CSV` names a file of M5 candles
 * (`timestampMillis,open,high,low,close`, one header line). No market data is in
 * the repository: its licence does not allow it.
 *
 * It asserts causality, never profit. Results are printed for a person to read.
 *
 * - `SNR_RESEARCH_FROM`, `SNR_RESEARCH_TO`: period, default 2018-01-01 to 2023-01-01.
 * - `SNR_RESEARCH_COST`: round trip in price units, default 0.26 for gold.
 * - `SNR_RESEARCH_OPEN_HOLDOUT=yes`: allow dates from 2024-07-01. That period has
 *   been used once for the shipped configuration. Choosing settings on it would
 *   make it worthless.
 */
class SnrResearchHarnessTest {
    private class Trade(val timestamp: Long, val grossR: Double, val risk: Double)

    private fun env(name: String, default: String) = System.getenv(name)?.takeIf { it.isNotBlank() } ?: default

    private fun bars(): List<Candle> {
        val path = System.getenv("SNR_RESEARCH_CSV").orEmpty()
        assumeTrue("SNR_RESEARCH_CSV is not set", path.isNotBlank())
        val from = Instant.parse(env("SNR_RESEARCH_FROM", "2018-01-01T00:00:00Z")).toEpochMilli()
        val to = Instant.parse(env("SNR_RESEARCH_TO", "2023-01-01T00:00:00Z")).toEpochMilli()
        check(to <= HOLDOUT_START || env("SNR_RESEARCH_OPEN_HOLDOUT", "no") == "yes") { "This period is the holdout" }
        return File(path).useLines { lines ->
            lines.drop(1).mapNotNull { line ->
                val p = line.split(',')
                val timestamp = p[0].toLong()
                if (timestamp < from || timestamp >= to) null
                else Candle(timestamp, p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble(), 0.0)
            }.toList()
        }
    }

    private fun fold(bars: List<Candle>): SnrOmegaAnalysis {
        val session = SnrOmegaSession("XAUUSD", "RESEARCH", Timeframe.M5, SnrOmegaConfig(), null, SnrRetention.UNLIMITED)
        bars.forEach(session::append)
        return session.analysis()
    }

    @Test
    fun `compare the simple baselines with the engine`() {
        val bars = bars()
        val started = System.nanoTime()
        val full = fold(bars)
        val micros = (System.nanoTime() - started) / 1_000.0 / bars.size
        println("bars=${bars.size} fold=${"%.1f".format(Locale.ROOT, micros)} us/bar ${full.stats}")
        println("calibration ${full.calibration}")
        report("A first touch of any zone", firstTouches(full, bars, flipsOnly = false))
        report("B first touch of a flipped zone", firstTouches(full, bars, flipsOnly = true))
        report("C SNR OMEGA", full.signals.mapNotNull { signal ->
            val result = full.results.getValue(signal.id)
            result.grossR?.takeIf { result.exit != SnrExit.OPEN }?.let { Trade(signal.timestamp, it, abs(signal.entry - signal.stopLoss)) }
        })
    }

    /** Signals and predictions known at any moment are still there, unchanged, at the end. */
    @Test
    fun `nothing is moved or removed on real prices`() {
        val bars = bars().take(60_000)
        val full = fold(bars)
        val signals = full.signals.associateBy { it.id }
        val snapshots = full.snapshots.associateBy { it.id }
        val random = Random(11)
        repeat(6) {
            val cut = 2_000 + random.nextInt(bars.size - 2_000)
            val then = fold(bars.subList(0, cut))
            val end = bars[cut - 1].timestamp
            assertEquals(full.signals.filter { it.timestamp <= end }.map { it.id }, then.signals.map { it.id })
            then.signals.forEach { assertEquals(it, signals[it.id]) }
            assertEquals(full.snapshots.count { it.timestamp <= end }, then.snapshots.size)
            then.snapshots.forEach { assertEquals(it, snapshots[it.id]) }
        }
        assertTrue(full.zones.all { zone -> zone.confirmedTimestamp?.let { it >= zone.originTimestamp } ?: true })
    }

    private fun report(name: String, trades: List<Trade>) {
        val cost = env("SNR_RESEARCH_COST", "0.26").toDouble()
        val net = trades.sortedBy { it.timestamp }.map { it.grossR - cost / it.risk }
        if (net.size < 2) return println("$name: ${net.size} trades")
        val stress = trades.sumOf { it.grossR - 2 * cost / it.risk } / trades.size
        val interval = SnrLabReport.meanInterval(net)!!
        val factor = net.filter { it > 0 }.sum() / -net.filter { it < 0 }.sum()
        println(
            "%s: n=%d win=%.3f gross=%+.3fR net=%+.3fR [%+.3f, %+.3f] doubled cost=%+.3fR PF=%.2f".format(
                Locale.ROOT, name, net.size, net.count { it > 0 } / net.size.toDouble(), trades.sumOf { it.grossR } / trades.size,
                net.average(), interval.start, interval.endInclusive, stress, factor,
            ),
        )
    }

    /** The baseline: trade the first visit to every zone, without any gate. Fill at the next open, stop first. */
    private fun firstTouches(analysis: SnrOmegaAnalysis, bars: List<Candle>, flipsOnly: Boolean): List<Trade> {
        val config = SnrOmegaConfig()
        val zones = (analysis.archivedZones + analysis.zones).associateBy { it.id }
        return analysis.encounters.filter { it.ordinal == 1 }.mapNotNull { encounter ->
            val zone = zones[encounter.zoneId]?.takeIf { it.pattern.isFlip || !flipsOnly }
            val index = bars.binarySearchBy(encounter.startTimestamp) { it.timestamp }
            if (zone == null || index < config.atrPeriod + 1 || index + 1 >= bars.size) null else trade(zone, bars, index, config)
        }
    }

    private fun trade(zone: SnrZone, bars: List<Candle>, index: Int, config: SnrOmegaConfig): Trade? {
        val side = if (zone.role == SnrRole.SUPPORT) Direction.BULLISH else Direction.BEARISH
        val s = if (side == Direction.BULLISH) 1.0 else -1.0
        fun worst(b: Candle) = if (s > 0) b.low else -b.high
        fun best(b: Candle) = if (s > 0) b.high else -b.low
        val atr = (index - config.atrPeriod + 1..index).sumOf { k ->
            maxOf(bars[k].high, bars[k - 1].close) - minOf(bars[k].low, bars[k - 1].close)
        } / config.atrPeriod
        val entry = s * bars[index].close
        val stop = minOf(worst(bars[index]), s * zone.farEdge) - config.stopBufferAtr * atr
        val risk = entry - stop
        if (risk <= 0.0) return null
        val target = entry + config.targetRewardRisk * risk
        val fill = s * bars[index + 1].open
        for (k in index + 1 until bars.size) {
            val bar = bars[k]
            val open = s * bar.open
            val exit = when {
                open <= stop -> open
                worst(bar) <= stop -> stop
                open >= target -> open
                best(bar) >= target -> target
                k - index >= config.maxHoldBars -> s * bar.close
                else -> null
            }
            if (exit != null) return Trade(bars[index].timestamp, (exit - fill) / risk, risk)
        }
        return null
    }

    private companion object {
        /** 2024-07-01 */
        const val HOLDOUT_START = 1_719_792_000_000L
    }
}
