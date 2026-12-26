package com.foxtrader.app.domain.usecase.liquiditysweep

import com.foxtrader.app.data.liquiditysweep.LiquiditySweepSignalFileStore
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.feature.chart.presentation.chartLabel
import com.foxtrader.app.feature.chart.presentation.toChartSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The signal book is what keeps an arrow where it was: once shown it neither
 * moves nor disappears, whatever the window does afterwards.
 */
class LiquiditySweepSignalBookTest {

    private val engine = LiquiditySweepEngine(AnalyzeMarketStructureUseCase())
    private val config = LiquiditySweepConfig()
    private val series = LiquiditySweepSignalBook.seriesKey("dukascopy", "EURUSD", Timeframe.M5, config)

    private fun analyze(candles: List<Candle>) =
        engine.analyze(LiquiditySweepFixtures.SYMBOL, Timeframe.M5, candles, config)

    private fun LiquiditySweepSignalBook.show(candles: List<Candle>) =
        update(series, analyze(candles), candles) { it.chartLabel() }

    @Test
    fun `nothing is taken from the unsettled start of the window`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val analysis = analyze(candles)
        assertTrue(
            "fixture must have signals in the unsettled part",
            analysis.signals.any { it.entryIndex < analysis.settledFromIndex },
        )
        val shown = LiquiditySweepSignalBook().update(series, analysis, candles) { it.chartLabel() }.shown
        assertTrue(shown.isNotEmpty())
        shown.forEach { (_, index) -> assertTrue("arrow taken before its context was complete", index >= analysis.settledFromIndex) }
    }

    @Test
    fun `an arrow once shown stays when the oldest bars leave the window`() {
        val all = LiquiditySweepFixtures.m5Walk(6_000, seed = 2)
        val book = LiquiditySweepSignalBook()

        val first = book.show(all.subList(0, 4_000)).shown.map { it.first }
        assertTrue("fixture must produce arrows", first.isNotEmpty())

        // The window moves on by 1 500 bars, as the live chart's does.
        val moved = all.subList(1_500, 5_500)
        val later = book.show(moved).shown
        val laterById = later.associate { it.first.id to it }
        val stillOnChart = first.filter { it.timestamp >= moved.first().timestamp }
        assertTrue(stillOnChart.isNotEmpty())
        stillOnChart.forEach { record ->
            val (kept, index) = requireNotNull(laterById[record.id]) { "an arrow disappeared: ${record.id}" }
            assertEquals("an arrow was redrawn", record, kept)
            assertEquals("an arrow moved to another bar", record.timestamp, moved[index].timestamp)
        }
    }

    @Test
    fun `loading older history keeps every arrow and only adds settled ones`() {
        val all = LiquiditySweepFixtures.m5Walk(6_000, seed = 4)
        val book = LiquiditySweepSignalBook()

        val recent = all.subList(2_500, 6_000)
        val before = book.show(recent).shown.map { it.first }
        val after = book.show(all).shown.map { it.first }

        assertTrue(before.isNotEmpty())
        assertTrue("loading older history erased an arrow", after.containsAll(before))
        assertEquals(
            "one setup shown twice",
            after.size,
            after.map { Triple(it.timestamp, it.direction, it.sweepTimestamp) }.distinct().size,
        )
    }

    @Test
    fun `identity does not depend on bar numbers`() {
        val all = LiquiditySweepFixtures.m5Walk(5_000, seed = 2)
        val a = analyze(all)
        val shift = 700
        val b = analyze(all.subList(shift, all.size))

        val idsA = a.signals.filter { it.entryIndex >= 2_000 }
            .associateBy { LiquiditySweepSignalBook.idOf(it, all) }
        val idsB = b.signals.filter { it.entryIndex + shift >= 2_000 }
            .associateBy { LiquiditySweepSignalBook.idOf(it, all.subList(shift, all.size)) }
        assertTrue(idsA.isNotEmpty())
        assertEquals("the same setups got different identities", idsA.keys, idsB.keys)

        val record = LiquiditySweepSignalBook.record(idsA.values.first(), all, "label", live = false)
        val chartA = record.toChartSignal("EURUSD", Timeframe.M5, barIndex = 4_000, latestConfirmedIndex = 4_999)
        val chartB = record.toChartSignal("EURUSD", Timeframe.M5, barIndex = 3_300, latestConfirmedIndex = 4_299)
        assertEquals(chartA.id, chartB.id)
        assertEquals(chartA.eventKey, chartB.eventKey)
    }

    @Test
    fun `the book survives a restart through its store`() {
        val store = InMemorySweepSignalStore()
        val candles = LiquiditySweepFixtures.m5Walk(4_000, seed = 1)
        val shown = LiquiditySweepSignalBook(store).show(candles).shown.map { it.first }
        assertTrue(shown.isNotEmpty())

        val restarted = LiquiditySweepSignalBook(store)
        assertEquals(shown.toSet(), restarted.records(series).toSet())
        // A restart with a shorter window still shows every stored arrow it has bars for.
        val shorter = candles.subList(1_200, candles.size)
        val again = restarted.update(series, analyze(shorter), shorter) { it.chartLabel() }
        val expected = shown.filter { it.timestamp >= shorter.first().timestamp }.map { it.id }.toSet()
        assertTrue(again.shown.map { it.first.id }.toSet().containsAll(expected))
        assertTrue("a restart reported stored arrows as new", again.added.none { it.id in expected })
    }

    @Test
    fun `only the arrow on the newest closed bar is marked live`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val signal = analyze(candles).signals.last { it.entryIndex >= 1_000 }
        val prefix = candles.take(signal.entryIndex + 1)
        val update = LiquiditySweepSignalBook().show(prefix)
        val live = update.added.filter { it.seenLive }
        assertEquals(1, live.size)
        assertEquals(signal.timestamp, live.single().timestamp)
    }

    @Test
    fun `a changed rule set starts its own book`() {
        val same = LiquiditySweepSignalBook.seriesKey("dukascopy", "eurusd", Timeframe.M5, LiquiditySweepConfig())
        val other = LiquiditySweepSignalBook.seriesKey(
            "dukascopy",
            "EURUSD",
            Timeframe.M5,
            LiquiditySweepConfig(entryMode = EntryMode.RECLAIM),
        )
        assertEquals(series, same)
        assertNotEquals(series, other)
        assertNotEquals(series, LiquiditySweepSignalBook.seriesKey("deriv", "EURUSD", Timeframe.M5, config))
    }

    @Test
    fun `stored records read back exactly`() {
        val candles = LiquiditySweepFixtures.m5Walk(3_000, seed = 1)
        val signal = analyze(candles).signals.first()
        val record = LiquiditySweepSignalBook.record(signal, candles, "Liquidity Sweep\twith a tab", live = true)

        val decoded = requireNotNull(LiquiditySweepSignalFileStore.decode(LiquiditySweepSignalFileStore.encode(record)))
        assertEquals(record.copy(label = "Liquidity Sweep with a tab"), decoded)
        assertEquals(null, LiquiditySweepSignalFileStore.decode("v0\tbroken"))
        assertEquals(null, LiquiditySweepSignalFileStore.decode(""))
    }
}
