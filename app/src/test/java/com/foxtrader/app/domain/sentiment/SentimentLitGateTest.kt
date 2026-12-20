package com.foxtrader.app.domain.sentiment

import com.foxtrader.app.domain.model.ChartSignal
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.LitConfig
import com.foxtrader.app.domain.model.LitSentimentMode
import com.foxtrader.app.domain.model.SignalSource
import com.foxtrader.app.domain.model.structuralKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentimentLitGateTest {
    private val minute = 60_000L
    private val bar = 15 * minute
    private val t0 = 1_800_000_000_000L

    private val history = OutlookHistory(
        symbol = "EURUSD",
        points = listOf(
            OutlookPoint(t0, longPct = 72.0, shortPct = 28.0),
            OutlookPoint(t0 + 60 * minute, longPct = 50.0, shortPct = 50.0),
            OutlookPoint(t0 + 120 * minute, longPct = 30.0, shortPct = 70.0),
        ),
        confirmedThroughMs = t0 + 180 * minute,
        source = "test",
    )

    @Test
    fun crowdIsReadContrarian() {
        assertEquals(Direction.BEARISH, SentimentLitGate.favored(72.0, 28.0, 60))
        assertEquals(Direction.BULLISH, SentimentLitGate.favored(30.0, 70.0, 60))
        assertNull(SentimentLitGate.favored(55.0, 45.0, 60))
    }

    @Test
    fun sellIntoALongCrowdIsAlignedAndBuyIsAgainst() {
        val at = t0 + 10 * minute
        assertEquals(SentimentVerdict.ALIGNED, SentimentLitGate.check(Direction.BEARISH, history, at, 60).verdict)
        assertEquals(SentimentVerdict.AGAINST, SentimentLitGate.check(Direction.BULLISH, history, at, 60).verdict)
        val balanced = t0 + 70 * minute
        assertEquals(SentimentVerdict.NEUTRAL, SentimentLitGate.check(Direction.BULLISH, history, balanced, 60).verdict)
    }

    @Test
    fun aSignalNeverSeesALaterReading() {
        // Before the first snapshot nothing is known, even though later ones exist.
        val before = SentimentLitGate.check(Direction.BULLISH, history, t0 - minute, 60)
        assertEquals(SentimentVerdict.NO_DATA, before.verdict)
        // One millisecond before the third snapshot still sees the balanced one.
        val justBefore = SentimentLitGate.check(Direction.BULLISH, history, t0 + 120 * minute - 1, 60)
        assertEquals(50.0, justBefore.reading?.longPct ?: -1.0, 0.0)
    }

    @Test
    fun nothingIsKnownAfterTheCollectorStopsConfirming() {
        val stale = t0 + 180 * minute + SentimentLitGate.CONFIRMATION_GRACE_MS + 1
        assertEquals(SentimentVerdict.NO_DATA, SentimentLitGate.check(Direction.BULLISH, history, stale, 60).verdict)
        val inGrace = t0 + 180 * minute + SentimentLitGate.CONFIRMATION_GRACE_MS
        assertEquals(SentimentVerdict.ALIGNED, SentimentLitGate.check(Direction.BULLISH, history, inGrace, 60).verdict)
    }

    @Test
    fun labelTagsLitOnlyAndFilterDropsAgainst() {
        val buy = signal("buy", Direction.BULLISH, t0)
        val sell = signal("sell", Direction.BEARISH, t0)
        val other = signal("other", Direction.BULLISH, t0, SignalSource.SMS)
        val early = signal("early", Direction.BULLISH, t0 - 10 * bar)
        val input = listOf(buy, sell, other, early)

        val labelled = SentimentLitGate.apply(input, history, LitSentimentMode.LABEL, 60, bar)
        assertEquals(4, labelled.size)
        assertEquals("CROWD 72%L ✗", labelled[0].sentimentNote)
        assertEquals("CROWD 72%L ✓", labelled[1].sentimentNote)
        assertNull(labelled[2].sentimentNote)
        assertEquals(other, labelled[2])
        assertEquals("CROWD ?", labelled[3].sentimentNote)
        assertTrue(labelled[1].label!!.endsWith("Sentiment aligned (crowd 72%L)"))

        val filtered = SentimentLitGate.apply(input, history, LitSentimentMode.FILTER, 60, bar)
        assertEquals(listOf("sell", "other", "early"), filtered.map { it.id })

        assertEquals(input, SentimentLitGate.apply(input, history, LitSentimentMode.OFF, 60, bar))
    }

    @Test
    fun theReadingIsTakenAtTheCandleClose() {
        // The bar opens before the first snapshot but closes after it.
        val buy = signal("buy", Direction.BULLISH, t0 - 5 * minute)
        val tagged = SentimentLitGate.apply(listOf(buy), history, LitSentimentMode.LABEL, 60, bar)
        assertEquals("CROWD 72%L ✗", tagged.single().sentimentNote)
    }

    @Test
    fun sentimentSettingsDoNotChangeTheStructuralKey() {
        val base = LitConfig()
        val changed = base.copy(sentimentMode = LitSentimentMode.FILTER, sentimentCrowdPct = 75)
        assertEquals(base.structuralKey(), changed.structuralKey())
        assertEquals(85, LitConfig(sentimentCrowdPct = 99).sanitized().sentimentCrowdPct)
    }

    private fun signal(
        id: String,
        direction: Direction,
        timestamp: Long,
        source: SignalSource = SignalSource.LIT,
    ) = ChartSignal(
        id = id,
        source = source,
        direction = direction,
        entry = 1.1,
        sl = 1.09,
        tp = 1.12,
        barIndex = 10,
        timestamp = timestamp,
        confidence = 0.8,
        isLive = false,
        label = "LiT May Madness",
    )
}
