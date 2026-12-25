package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.AssetClass
import com.foxtrader.app.domain.model.AssetClassifier
import com.foxtrader.app.domain.model.BacktestResult
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.repository.SnrReport
import com.foxtrader.app.domain.repository.SnrReportKind
import java.time.Instant
import java.time.ZoneOffset
import java.util.Random

/**
 * Turns a Backtest Lab run of SNR OMEGA into a stored experiment.
 *
 * The verdict is deliberately hard to please. A Lab run is always on data the
 * trader has already looked at, so even a good one says "test it on new data"
 * and never changes what the app claims about the model.
 */
object SnrLabReport {
    /** Fewer trades than this say nothing about an average. */
    const val MIN_TRADES = 30

    private const val RESAMPLES = 2_000
    private const val SEED = 20_260_101L
    private const val TWO_HOURS = 7_200_000L

    /**
     * Assumed cost of one round trip in basis points of the price: spread,
     * commission and slippage together. No provider sends a historical spread, so
     * this is an assumption the trader can change, not a measurement.
     */
    fun defaultCostBp(symbol: String): Double =
        if (AssetClassifier.classify(symbol.trim().uppercase()) == AssetClass.CRYPTO) 12.0 else 1.5

    /** Half the round trip, in price: what the backtester takes at the entry and again at the exit. */
    fun costPerSide(candles: List<Candle>, costBp: Double): Double {
        val closes = candles.map { it.close }.filter { it.isFinite() && it > 0.0 }.sorted()
        if (closes.isEmpty() || !costBp.isFinite() || costBp <= 0.0) return 0.0
        return closes[closes.size / 2] * costBp / 10_000.0 / 2.0
    }

    /** Bars absent on weekdays. Bank holidays count too; the daily one-hour break does not. */
    fun missingBars(candles: List<Candle>, barMillis: Long): Int {
        if (barMillis <= 0L || barMillis > TWO_HOURS) return 0
        return candles.zipWithNext().sumOf { (a, b) ->
            val hole = b.timestamp - a.timestamp - barMillis
            if (hole <= TWO_HOURS || spansWeekend(a.timestamp, b.timestamp)) 0 else (hole / barMillis).toInt()
        }
    }

    private fun spansWeekend(from: Long, to: Long): Boolean {
        var day = Instant.ofEpochMilli(from).atZone(ZoneOffset.UTC).toLocalDate()
        val end = Instant.ofEpochMilli(to).atZone(ZoneOffset.UTC).toLocalDate()
        while (!day.isAfter(end)) {
            if (day.dayOfWeek.value >= 6) return true
            day = day.plusDays(1)
        }
        return false
    }

    @Suppress("LongParameterList")
    fun build(
        id: String,
        provider: String,
        candles: List<Candle>,
        result: BacktestResult,
        config: SnrOmegaConfig,
        costBp: Double,
        createdAt: Long,
    ): SnrReport {
        val r = result.trades.map { it.rMultiple }.filter { it.isFinite() }
        val interval = meanInterval(r)
        val wins = r.filter { it > 0.0 }.sum()
        val losses = -r.filter { it < 0.0 }.sum()
        val metrics = buildMap {
            put("bars", candles.size.toDouble())
            put("missingBars", missingBars(candles, result.timeframe.minutes * 60_000L).toDouble())
            put("trades", r.size.toDouble())
            put("costBp", costBp)
            put("maxDrawdownR", drawdown(r))
            put("losingStreak", streak(r).toDouble())
            if (r.isNotEmpty()) {
                put("netR", r.average())
                put("winRate", r.count { it > 0.0 } / r.size.toDouble())
            }
            if (losses > 0.0) put("profitFactor", wins / losses)
            interval?.let { put("netRLow", it.start); put("netRHigh", it.endInclusive) }
        }
        return SnrReport(
            id = id,
            kind = SnrReportKind.EXPERIMENT,
            createdAt = createdAt,
            engineVersion = SNR_OMEGA_ENGINE_VERSION,
            modelVersion = SnrEvidence.MODEL_VERSION,
            configVersion = config.version(),
            dataset = "$provider ${result.symbol} ${result.timeframe.label} " +
                "${day(candles.firstOrNull()?.timestamp)}..${day(candles.lastOrNull()?.timestamp)}",
            verdict = verdict(r.size, interval),
            metrics = metrics,
        )
    }

    private fun verdict(trades: Int, interval: ClosedFloatingPointRange<Double>?): String = when {
        trades < MIN_TRADES || interval == null -> "Too few trades to judge"
        interval.start > 0.0 -> "Positive on seen data; confirm on new data"
        interval.endInclusive < 0.0 -> "Loses after costs"
        else -> "No edge shown"
    }

    /** 95% bootstrap interval of the average. The fixed seed makes a repeated run give the same answer. */
    fun meanInterval(values: List<Double>): ClosedFloatingPointRange<Double>? {
        if (values.size < 2) return null
        val random = Random(SEED)
        val means = DoubleArray(RESAMPLES) {
            var sum = 0.0
            repeat(values.size) { sum += values[random.nextInt(values.size)] }
            sum / values.size
        }
        means.sort()
        return means[(RESAMPLES * 0.025).toInt()]..means[(RESAMPLES * 0.975).toInt()]
    }

    private fun drawdown(r: List<Double>): Double {
        var sum = 0.0
        var peak = 0.0
        var worst = 0.0
        for (value in r) {
            sum += value
            peak = maxOf(peak, sum)
            worst = maxOf(worst, peak - sum)
        }
        return worst
    }

    private fun streak(r: List<Double>): Int {
        var run = 0
        var longest = 0
        for (value in r) {
            run = if (value < 0.0) run + 1 else 0
            longest = maxOf(longest, run)
        }
        return longest
    }

    private fun day(timestamp: Long?): String =
        timestamp?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() } ?: "none"
}
