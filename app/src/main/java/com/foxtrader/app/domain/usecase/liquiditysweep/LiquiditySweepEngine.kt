package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.StrategySignal
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquidityLevel
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweep
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepAnalysis
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepSignal
import com.foxtrader.app.domain.usecase.liquiditysweep.model.PendingSweepSetup
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepBias
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepOutcome
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepState
import com.foxtrader.app.domain.usecase.mtf.MultiTimeframeSeries
import com.foxtrader.app.domain.usecase.signalintel.SignalSeriesIntegrity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Liquidity Sweep — multi-timeframe scalping engine.
 *
 * Implements the model's five steps in order: read the higher-timeframe bias,
 * mark the key liquidity, wait for a sweep of it, enter on the reaction, and
 * place the stop behind what the sweep already rejected.
 *
 * ## Multi-timeframe without a second fetch
 *
 * The charted series is the execution timeframe. The two timeframes above it
 * are resampled from it, which is the only direction that adds no information
 * the execution bars did not already carry — so the chart, replay and the
 * backtester all see the same higher timeframe with no extra data path to
 * disagree about. [MultiTimeframeSeries] drops the unfinished trailing bucket
 * and records the execution bar each higher bar closed on, so nothing upstairs
 * is ever read before the execution series reached it.
 *
 * ## The property everything rests on
 *
 * [analyze] is a pure function of the closed-bar prefix: running it over
 * candles truncated at bar `t` returns exactly what the full-series run reports
 * for bars at or before `t`. Signals are published on the bar they became
 * confirmed, never on the bar the setup started forming.
 */
@Singleton
class LiquiditySweepEngine @Inject constructor(
    analyzeStructure: AnalyzeMarketStructureUseCase,
) {

    private val biasEngine = LiquiditySweepBiasEngine(analyzeStructure)
    private val levelEngine = LiquidityLevelEngine()
    private val sweepDetector = LiquiditySweepDetector()
    private val entryEngine = LiquiditySweepEntryEngine()

    fun analyze(
        symbol: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        config: LiquiditySweepConfig = LiquiditySweepConfig(),
    ): LiquiditySweepAnalysis {
        val integrity = SignalSeriesIntegrity.validate(candles, MIN_BARS)
        if (!integrity.valid) {
            return LiquiditySweepAnalysis.empty(integrity.reason ?: "Invalid market data.")
        }

        val pair = config.timeframesFor(timeframe)
            ?: return LiquiditySweepAnalysis.empty(
                "Liquidity Sweep: no higher timeframes mapped for ${timeframe.label}.",
            )

        val higher = MultiTimeframeSeries.from(candles, timeframe, pair.higher)
        val mid = MultiTimeframeSeries.from(candles, timeframe, pair.mid)
        if (higher.isEmpty || mid.isEmpty) {
            return LiquiditySweepAnalysis.empty(
                "Liquidity Sweep: not enough history for ${pair.higher.label}/${pair.mid.label} context.",
            )
        }

        val levels = levelEngine.levels(higher, mid, config)
        if (levels.isEmpty()) {
            return LiquiditySweepAnalysis.empty("Liquidity Sweep: no key liquidity marked yet.")
        }

        val signals = ArrayList<LiquiditySweepSignal>()
        val sweeps = ArrayList<LiquiditySweep>()
        val seen = HashSet<String>()
        val latestBias = biasEngine.biasAt(candles.lastIndex, higher, mid, config)
        var pending: PendingSweepSetup? = null

        // Liquidity that has been collected is gone. A level keeps re-arming
        // forever otherwise, and one shelf would produce a fresh setup on every
        // pullback that touched it — which is not what the model claims to be
        // trading, and inflates its frequency several times over.
        //
        // It is only remembered for as long as a level lives, and it is recorded
        // for every live level the bar swept, whether or not that sweep was
        // tradeable. Both keep the answer local: remembering for good, or
        // remembering only what earlier decisions let through, would make old
        // arrows depend on how much history happens to be loaded.
        val consumed = ConsumedShelves(config.maxLevelAgeBars)
        fun available(bar: Int): List<LiquidityLevel> {
            consumed.expire(bar)
            return levelEngine.activeAt(levels, bar, config).filterNot { level ->
                consumed.contains(
                    aboveMarket = level.aboveMarket,
                    price = level.price,
                    tolerance = kotlin.math.abs(level.price) * config.levelClusterFraction,
                )
            }
        }

        val first = config.warmupBars.coerceAtLeast(MIN_BARS)
        // Collection starts before publication, so the first arrows already know
        // which shelves were taken during the warmup.
        for (bar in 0..candles.lastIndex) {
            val swept = sweepDetector.sweepsAt(candles, bar, levelEngine.aliveAt(levels, bar, config), config)
            if (swept.isEmpty()) continue
            val active = if (bar >= first) available(bar).toSet() else emptySet()
            swept.forEach { consumed.record(bar, it.level.aboveMarket, it.level.price) }

            val sweep = sweepDetector.deepest(swept.filter { it.level in active }) ?: continue
            sweeps += sweep

            // Step 1 gates step 3: the bias as it stood when the sweep
            // confirmed, never as it stands now.
            val bias = biasEngine.biasAt(bar, higher, mid, config) ?: continue
            if (config.biasMode != BiasMode.NONE && bias.direction != sweep.direction) continue

            val entry = entryEngine.findEntry(candles, sweep, config)
            if (entry == null) {
                // Not every missing entry is a failed setup: on the newest bars
                // the window may simply not have closed yet. Bars run forward,
                // so the latest such sweep is the one left standing.
                entryEngine.pendingFor(candles, sweep, bias, config)?.let { pending = it }
                continue
            }

            val geometry = entryEngine.geometry(
                direction = sweep.direction,
                entry = entry.price,
                sweep = sweep,
                opposingLevels = levelEngine.untouched(
                    levelEngine.activeAt(levels, entry.index, config),
                    candles,
                    entry.index,
                ),
                config = config,
            ) ?: continue

            val signal = LiquiditySweepSignal(
                symbol = symbol,
                executionTimeframe = timeframe,
                bias = bias,
                sweep = sweep,
                entryType = entry.type,
                entryIndex = entry.index,
                timestamp = candles[entry.index].timestamp,
                entry = geometry.entry,
                stop = geometry.stop,
                target = geometry.target,
                reasons = buildReasons(bias, sweep, entry),
            )
            if (seen.add(signal.key)) signals += signal
        }

        val published = if (config.historicalSignals) {
            signals
        } else {
            val cutoff = candles.lastIndex - config.liveWindowBars + 1
            signals.filter { it.entryIndex >= cutoff }
        }

        // Outcomes are later facts about each signal, read from the bars after
        // its entry. They never change the signal itself.
        val results = signals.associate { it.key to LiquiditySweepOutcomes.resolve(it, candles) }
        val last = candles.lastIndex
        val newest = signals.maxByOrNull { it.entryIndex }
        val fresh = newest?.takeIf { it.entryIndex == last }
        val open = newest?.takeIf { results[it.key]?.outcome == SweepOutcome.OPEN }
        val state = when {
            fresh != null -> SweepState.ENTRY_READY
            pending != null -> SweepState.WAIT_ENTRY
            open != null -> SweepState.IN_TRADE
            latestBias != null -> SweepState.BIAS_SET
            else -> SweepState.LEVELS_MARKED
        }

        return LiquiditySweepAnalysis(
            bias = latestBias,
            levels = levels,
            activeLevels = levelEngine.untouched(available(last), candles, last),
            sweeps = sweeps,
            signals = published.sortedBy { it.entryIndex },
            state = state,
            statusText = statusText(latestBias, fresh, pending, open, last),
            results = results,
            record = LiquiditySweepOutcomes.record(results.values, signals),
            pending = pending,
            openSignal = open,
            settledFromIndex = settledFromIndex(config),
        )
    }

    // ------------------------------------------------------------------
    // Backtest entry point
    // ------------------------------------------------------------------

    /** The signal confirmed exactly on [index], for the backtester. */
    fun signalAt(
        symbol: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        index: Int,
        config: LiquiditySweepConfig = LiquiditySweepConfig(),
    ): StrategySignal? {
        if (index !in candles.indices) return null
        val visible = if (index == candles.lastIndex) candles else candles.subList(0, index + 1)

        val signal = analyze(symbol, timeframe, visible, config).signals
            .lastOrNull { it.entryIndex == index } ?: return null

        return StrategySignal(
            index = index,
            timestamp = signal.timestamp,
            direction = signal.direction,
            entry = signal.entry,
            stopLoss = signal.stop,
            takeProfit = signal.target,
            confidence = 100,
            setupType = "Liquidity Sweep ${signal.entryType.name} / ${signal.sweep.level.source.name}",
        )
    }

    /** Strategy function for the backtester, bound to a symbol and timeframe. */
    fun strategyFunction(
        symbol: String,
        timeframe: Timeframe,
        config: LiquiditySweepConfig = LiquiditySweepConfig(),
    ): (List<Candle>, Int) -> StrategySignal? = { candles, index ->
        signalAt(symbol, timeframe, candles, index, config)
    }

    /** Execution bars required before the engine can produce anything. */
    fun minimumBars(config: LiquiditySweepConfig = LiquiditySweepConfig()): Int =
        config.warmupBars.coerceAtLeast(MIN_BARS)

    /**
     * Bars from the first loaded bar after which arrows no longer depend on how
     * much older history is loaded: a level lives [LiquiditySweepConfig.maxLevelAgeBars]
     * bars, and a swept shelf is remembered as long again.
     */
    fun settledFromIndex(config: LiquiditySweepConfig = LiquiditySweepConfig()): Int =
        2 * config.maxLevelAgeBars

    // ------------------------------------------------------------------

    private fun buildReasons(
        bias: SweepBias,
        sweep: LiquiditySweep,
        entry: LiquiditySweepEntryEngine.Entry,
    ): List<String> = buildList {
        add("Bias: ${bias.reason}")
        add(
            "Swept ${if (sweep.level.aboveMarket) "buy-side" else "sell-side"} " +
                "${sweep.level.source.name} @ ${format(sweep.level.price)} (${sweep.level.timeframe.label})",
        )
        add("Reclaimed @ ${format(sweep.reclaimClose)}")
        addAll(entry.reasons)
    }

    /** What is happening on the last closed bar, in one sentence. Never the past. */
    private fun statusText(
        bias: SweepBias?,
        fresh: LiquiditySweepSignal?,
        pending: PendingSweepSetup?,
        open: LiquiditySweepSignal?,
        lastIndex: Int,
    ): String = when {
        fresh != null ->
            "${side(fresh.direction)} confirmed on the last closed bar · entry ${format(fresh.entry)} · " +
                "stop ${format(fresh.stop)} · target ${format(fresh.target)}"

        pending != null -> {
            val wait = when (pending.entryMode) {
                EntryMode.CHOCH_RETEST -> "a change of character, then a retest"
                else -> pending.retestTrigger?.let { "a retest of ${format(it)}" } ?: "a retest"
            }
            "${side(pending.direction)} setup: ${describe(pending.sweep)} · waiting for $wait · " +
                "${pending.expiresAtIndex - lastIndex} bars left · void at ${format(pending.invalidation)}"
        }

        open != null ->
            "${side(open.direction)} open for ${lastIndex - open.entryIndex} bars · entry ${format(open.entry)} · " +
                "stop ${format(open.stop)} · target ${format(open.target)}"

        bias == null -> "Waiting for higher-timeframe bias"
        else -> "${bias.reason} — hunting a sweep"
    }

    private fun side(direction: Direction) = if (direction == Direction.BULLISH) "BUY" else "SELL"

    private fun describe(sweep: LiquiditySweep): String =
        "${if (sweep.level.aboveMarket) "buy-side" else "sell-side"} ${sweep.level.source.name} " +
            "${format(sweep.level.price)} (${sweep.level.timeframe.label}) swept and reclaimed"

    private fun format(value: Double) = String.format(java.util.Locale.US, "%.5f", value)

    /** Liquidity a sweep has already collected, and when. */
    private data class ConsumedShelf(val bar: Int, val aboveMarket: Boolean, val price: Double)

    /**
     * Window of swept shelves, indexed by side and price.
     *
     * Whether a level was already collected is a range lookup on the price
     * index (does any remembered shelf sit within the cluster tolerance?) rather
     * than a linear scan over the whole window. The scan was quadratic in
     * practice: a full 500-bar window holds hundreds of shelves, and a long
     * series sweeps thousands of bars. Exact same answer, bounded cost.
     */
    private class ConsumedShelves(private val maxAgeBars: Int) {
        private val shelves = ArrayDeque<ConsumedShelf>()
        private val above = java.util.TreeMap<Double, Int>()
        private val below = java.util.TreeMap<Double, Int>()

        fun record(bar: Int, aboveMarket: Boolean, price: Double) {
            shelves.addLast(ConsumedShelf(bar, aboveMarket, price))
            val index = if (aboveMarket) above else below
            index[price] = (index[price] ?: 0) + 1
        }

        fun expire(bar: Int) {
            while (shelves.isNotEmpty() && bar - shelves.first().bar > maxAgeBars) {
                val old = shelves.removeFirst()
                val index = if (old.aboveMarket) above else below
                val count = index[old.price] ?: continue
                if (count <= 1) index.remove(old.price) else index[old.price] = count - 1
            }
        }

        fun contains(aboveMarket: Boolean, price: Double, tolerance: Double): Boolean {
            val index = if (aboveMarket) above else below
            val nearest = index.ceilingEntry(price - tolerance) ?: return false
            return nearest.key <= price + tolerance
        }
    }

    private companion object {
        /** Enough execution bars for two timeframes above to exist at all. */
        const val MIN_BARS = 80
    }
}
