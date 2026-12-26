package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepAnalysis
import com.foxtrader.app.domain.usecase.liquiditysweep.model.LiquiditySweepSignal
import com.foxtrader.app.domain.usecase.liquiditysweep.model.SweepEntryType
import java.util.zip.CRC32

/**
 * A Liquidity Sweep signal exactly as it was first shown. Never rewritten.
 *
 * Identified by times, not bar numbers: bar numbers move whenever older
 * history is loaded or the oldest bars fall out of the window, and an identity
 * that moves would show one setup twice.
 */
data class SweepSignalRecord(
    val id: String,
    /** Open time of the entry bar. */
    val timestamp: Long,
    /** Open time of the bar that traded through the level. */
    val sweepTimestamp: Long,
    val direction: Direction,
    val entry: Double,
    val stop: Double,
    val target: Double,
    val entryType: SweepEntryType,
    val levelSource: LevelSource,
    val levelTimeframe: Timeframe,
    val levelPrice: Double,
    val label: String,
    /** True when it was first seen on the last closed bar, as it happened. */
    val seenLive: Boolean,
) {
    val riskReward: Double
        get() {
            val risk = kotlin.math.abs(entry - stop)
            return if (risk <= 0.0) 0.0 else kotlin.math.abs(target - entry) / risk
        }
}

/** Where the book keeps its records between app starts. */
interface SweepSignalStore {
    fun load(series: String): List<SweepSignalRecord>

    fun save(series: String, records: List<SweepSignalRecord>)
}

class InMemorySweepSignalStore : SweepSignalStore {
    private val data = HashMap<String, List<SweepSignalRecord>>()

    @Synchronized
    override fun load(series: String): List<SweepSignalRecord> = data[series].orEmpty()

    @Synchronized
    override fun save(series: String, records: List<SweepSignalRecord>) {
        data[series] = records.toList()
    }
}

/**
 * Keeps every Liquidity Sweep arrow once it has been shown, so an arrow never
 * moves or disappears afterwards.
 *
 * The engine is a pure function of the bars it is given, but the chart is
 * given a moving window: older history is loaded in front, and the oldest bars
 * fall out as new ones arrive. Near the first loaded bar the levels that formed
 * before it are missing, so the engine can find different setups there on the
 * next frame. Two rules close that gap:
 *
 * 1. An arrow is first taken from the settled part of the series only, from
 *    [LiquiditySweepAnalysis.settledFromIndex] on, where the answer no longer
 *    depends on how much older history is loaded.
 * 2. Once taken it is frozen and stored. It is shown from the store for as long
 *    as its bar is on the chart, whatever later frames compute.
 *
 * One book per series: provider, symbol, timeframe and the exact rule set, so a
 * changed setting never mixes arrows found under different rules.
 */
class LiquiditySweepSignalBook(
    private val store: SweepSignalStore = InMemorySweepSignalStore(),
    private val maxPerSeries: Int = DEFAULT_MAX_PER_SERIES,
) {

    /** The frame's arrows and the ones it added to the book for the first time. */
    data class Update(
        /** Every stored arrow whose bar is on the chart, with its current bar index. */
        val shown: List<Pair<SweepSignalRecord, Int>>,
        /** Arrows this frame stored for the first time. */
        val added: List<SweepSignalRecord>,
    )

    private val cache = HashMap<String, LinkedHashMap<String, SweepSignalRecord>>()

    @Synchronized
    fun update(
        series: String,
        analysis: LiquiditySweepAnalysis,
        candles: List<Candle>,
        label: (LiquiditySweepSignal) -> String,
    ): Update {
        val book = cache.getOrPut(series) {
            LinkedHashMap<String, SweepSignalRecord>().apply {
                store.load(series).sortedBy { it.timestamp }.forEach { putIfAbsent(it.id, it) }
            }
        }

        val added = ArrayList<SweepSignalRecord>()
        for (signal in analysis.signals) {
            if (signal.entryIndex < analysis.settledFromIndex) continue
            if (signal.entryIndex !in candles.indices || signal.sweep.sweepIndex !in candles.indices) continue
            val record = record(signal, candles, label(signal), live = signal.entryIndex == candles.lastIndex)
            if (book.putIfAbsent(record.id, record) == null) added += record
        }

        if (added.isNotEmpty()) {
            trim(book)
            store.save(series, book.values.toList())
        }

        val indexByTime = HashMap<Long, Int>(candles.size * 2)
        candles.forEachIndexed { index, candle -> indexByTime[candle.timestamp] = index }
        val shown = book.values
            .mapNotNull { stored -> indexByTime[stored.timestamp]?.let { stored to it } }
            .sortedBy { it.second }
        return Update(shown = shown, added = added)
    }

    @Synchronized
    fun records(series: String): List<SweepSignalRecord> =
        cache[series]?.values?.toList() ?: store.load(series)

    private fun trim(book: LinkedHashMap<String, SweepSignalRecord>) {
        val cap = maxPerSeries.coerceAtLeast(1)
        if (book.size <= cap) return
        val keep = book.values.sortedBy { it.timestamp }.takeLast(cap)
        book.clear()
        keep.forEach { book[it.id] = it }
    }

    companion object {
        const val DEFAULT_MAX_PER_SERIES = 2_000

        /**
         * Identity of one book. The rule set is included as a checksum of the
         * whole config, so any changed setting starts a book of its own.
         */
        fun seriesKey(
            provider: String,
            symbol: String,
            timeframe: Timeframe,
            config: LiquiditySweepConfig,
        ): String {
            val crc = CRC32().apply { update(config.toString().toByteArray(Charsets.UTF_8)) }.value
            val normalized = symbol.trim().uppercase().ifBlank { "UNKNOWN" }
            return "${provider.lowercase()}_${normalized}_${timeframe.name}_${java.lang.Long.toHexString(crc)}"
        }

        /** Time-based identity of [signal] on [candles]. */
        fun idOf(signal: LiquiditySweepSignal, candles: List<Candle>): String =
            "${signal.direction.name}|${candles[signal.sweep.sweepIndex].timestamp}|" +
                "${signal.timestamp}|${signal.sweep.level.price}"

        fun record(
            signal: LiquiditySweepSignal,
            candles: List<Candle>,
            label: String,
            live: Boolean,
        ): SweepSignalRecord = SweepSignalRecord(
            id = idOf(signal, candles),
            timestamp = signal.timestamp,
            sweepTimestamp = candles[signal.sweep.sweepIndex].timestamp,
            direction = signal.direction,
            entry = signal.entry,
            stop = signal.stop,
            target = signal.target,
            entryType = signal.entryType,
            levelSource = signal.sweep.level.source,
            levelTimeframe = signal.sweep.level.timeframe,
            levelPrice = signal.sweep.level.price,
            label = label,
            seenLive = live,
        )
    }
}
