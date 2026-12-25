package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.snromega.model.SnrOmegaAnalysis
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Synthetic series for logic tests. Never evidence about markets. */
internal object SnrFixtures {
    const val M5 = 5 * 60_000L

    /** Monday 2024-01-08 00:00 UTC, so H4 and D1 buckets start whole. */
    const val START = 1_704_672_000_000L

    /** Small swings on the chart timeframe only, so scenarios fit in a few bars. */
    val chartOnly = SnrOmegaConfig(
        useExecutionZones = true,
        higherTimeframes = listOf(Timeframe.D1),
        swingLeftBars = 2,
        swingRightBars = 2,
        atrPeriod = 14,
        maxWidthAtr = 1.0,
        minEvidence = 0,
        minRewardRisk = 1.0,
        targetRewardRisk = 1.0,
        reactionWindowBars = 6,
        breakoutEntry = SnrBreakoutEntry.BOTH,
    )

    class Tape(private val step: Long = M5) {
        val candles = ArrayList<Candle>()

        fun bar(open: Double, high: Double, low: Double, close: Double): Tape = apply {
            candles += Candle(START + candles.size * step, open, high, low, close, 0.0)
        }

        /** Bars with range exactly 1 and no swing: ATR 1 and nothing to detect. */
        fun flat(count: Int, at: Double = 100.0): Tape = apply {
            repeat(count) { bar(at, at + 0.5, at - 0.5, at) }
        }

        /** The same story upside down: supports become resistances and buys become sells. */
        fun mirrored(around: Double = 100.0): Tape = Tape(step).also { other ->
            candles.forEach { c ->
                other.bar(2 * around - c.open, 2 * around - c.low, 2 * around - c.high, 2 * around - c.close)
            }
        }

        /** Walk the close to [target] in moves of [stride], with small wicks. */
        fun walk(target: Double, stride: Double = 1.0, wick: Double = 0.1): Tape = apply {
            var from = candles.last().close
            while (from != target) {
                val to = if (target > from) min(target, from + stride) else max(target, from - stride)
                bar(from, max(from, to) + wick, min(from, to) - wick, to)
                from = to
            }
        }
    }

    fun tape(): Tape = Tape().flat(WARM_UP)

    /**
     * A swing low at 96: body 97, wick to 96. Confirmed two bars later, by which
     * time price has moved well clear, so the zone is usable on that same bar.
     */
    fun withSupport(): Tape = tape()
        .bar(100.0, 100.1, 98.9, 99.0)
        .bar(99.0, 99.1, 97.9, 98.0)
        .bar(98.0, 98.1, 96.0, 97.0)
        .bar(97.0, 98.6, 96.9, 98.5)
        .bar(98.5, 100.1, 98.4, 100.0)

    fun session(config: SnrOmegaConfig = chartOnly) =
        SnrOmegaSession("XAUUSD", "TEST", Timeframe.M5, config, null, SnrRetention.UNLIMITED)

    fun run(tape: Tape, config: SnrOmegaConfig = chartOnly): SnrOmegaAnalysis {
        val session = session(config)
        tape.candles.forEach { check(session.append(it) == SnrOmegaSession.Append.ACCEPTED) }
        return session.analysis()
    }

    /**
     * Seeded walk with volatility that changes and occasional bursts. Has no edge by construction.
     *
     * [ticks] moves per bar. Many ticks and no [bursts] approach the continuous
     * walk that the engine's chance formula describes.
     */
    fun randomWalk(
        bars: Int,
        seed: Int,
        start: Double = 2_000.0,
        step: Long = M5,
        ticks: Int = 6,
        bursts: Boolean = true,
    ): List<Candle> {
        val random = Random(seed)
        var price = start
        var volatility = 1.0
        return List(bars) { i ->
            volatility = (volatility * (0.97 + 0.06 * random.nextDouble())).coerceIn(0.4, 3.0)
            val open = price
            var high = open
            var low = open
            repeat(ticks) {
                val burst = if (bursts && random.nextInt(60) == 0) 6.0 else 1.0
                price += (random.nextDouble() - 0.5) * volatility * burst
                high = max(high, price)
                low = min(low, price)
            }
            Candle(START + i * step, open, high, low, price, 100.0 + random.nextInt(50))
        }
    }

    const val WARM_UP = 40
}
