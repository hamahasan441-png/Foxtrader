package com.foxtrader.app.domain.sentiment

import com.foxtrader.app.domain.model.ChartSignal
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.LitSentimentMode
import com.foxtrader.app.domain.model.SignalSource
import java.util.Locale
import kotlin.math.roundToInt

/** One stored Community Outlook snapshot. It stays current until the next one. */
data class OutlookPoint(
    val collectedAtMs: Long,
    val longPct: Double,
    val shortPct: Double,
)

/**
 * Snapshots for one symbol, oldest first.
 *
 * The collector stores a snapshot only when the split changes, so a snapshot
 * holds until the next one. [confirmedThroughMs] is the last time the collector
 * confirmed the newest snapshot was still current; after that nothing is known.
 */
data class OutlookHistory(
    val symbol: String,
    val points: List<OutlookPoint>,
    val confirmedThroughMs: Long,
    val source: String,
)

enum class SentimentVerdict {
    /** The crowd is heavily on the other side of the signal. */
    ALIGNED,

    /** The crowd is not lopsided enough to say anything. */
    NEUTRAL,

    /** The crowd is heavily on the same side as the signal. */
    AGAINST,

    /** No reading was known when the signal's candle closed. */
    NO_DATA,
}

data class SentimentCheck(
    val verdict: SentimentVerdict,
    val reading: OutlookPoint?,
    /** The contrarian direction the reading favours, or null when balanced. */
    val favored: Direction?,
)

/**
 * Contrarian Community Outlook filter for LiT May Madness signals.
 *
 * Retail positioning is read against the crowd: when most traders are long,
 * the side with room to move is down, and the reverse. A LiT signal on that
 * contrarian side is ALIGNED; a signal on the crowd's side is AGAINST.
 *
 * A signal only sees the reading known when its candle closed. Signals before
 * the first stored snapshot, or after the collector stopped confirming one,
 * get NO_DATA and are never filtered, so a later reading cannot hide or
 * relabel an earlier signal.
 */
object SentimentLitGate {
    const val DEFAULT_CROWD_PCT = 60
    const val MIN_CROWD_PCT = 55
    const val MAX_CROWD_PCT = 85

    /** The collector scans every five minutes; allow a few missed scans. */
    const val CONFIRMATION_GRACE_MS = 15 * 60_000L

    fun favored(longPct: Double, shortPct: Double, crowdPct: Int): Direction? = when {
        longPct >= crowdPct && longPct > shortPct -> Direction.BEARISH
        shortPct >= crowdPct && shortPct > longPct -> Direction.BULLISH
        else -> null
    }

    fun readingAt(history: OutlookHistory, atMs: Long): OutlookPoint? {
        if (atMs > history.confirmedThroughMs + CONFIRMATION_GRACE_MS) return null
        return history.points.lastOrNull { it.collectedAtMs <= atMs }
    }

    fun check(direction: Direction, history: OutlookHistory?, atMs: Long, crowdPct: Int): SentimentCheck {
        val reading = history?.let { readingAt(it, atMs) }
            ?: return SentimentCheck(SentimentVerdict.NO_DATA, null, null)
        val favored = favored(reading.longPct, reading.shortPct, crowdPct.coerceIn(MIN_CROWD_PCT, MAX_CROWD_PCT))
        val verdict = when (favored) {
            null -> SentimentVerdict.NEUTRAL
            direction -> SentimentVerdict.ALIGNED
            else -> SentimentVerdict.AGAINST
        }
        return SentimentCheck(verdict, reading, favored)
    }

    /**
     * Tags every LiT May Madness signal with the crowd reading at its candle
     * close. In [LitSentimentMode.FILTER] AGAINST signals are removed. Other
     * sources are returned untouched.
     */
    fun apply(
        signals: List<ChartSignal>,
        history: OutlookHistory?,
        mode: LitSentimentMode,
        crowdPct: Int,
        barMs: Long,
    ): List<ChartSignal> {
        if (mode == LitSentimentMode.OFF) return signals
        if (signals.none { it.source == SignalSource.LIT }) return signals
        val out = ArrayList<ChartSignal>(signals.size)
        for (signal in signals) {
            if (signal.source != SignalSource.LIT) {
                out += signal
                continue
            }
            val closeMs = signal.timestamp + barMs.coerceAtLeast(0L)
            val check = check(signal.direction, history, closeMs, crowdPct)
            if (mode == LitSentimentMode.FILTER && check.verdict == SentimentVerdict.AGAINST) continue
            val note = shortNote(check)
            out += signal.copy(
                sentimentNote = note,
                label = signal.label?.let { "$it · ${longNote(check)}" } ?: longNote(check),
            )
        }
        return out
    }

    /** Compact tag for the chart arrow, e.g. "CROWD 72%L ✓". */
    fun shortNote(check: SentimentCheck): String {
        val reading = check.reading ?: return "CROWD ?"
        val side = crowdSide(reading)
        val mark = when (check.verdict) {
            SentimentVerdict.ALIGNED -> " ✓"
            SentimentVerdict.AGAINST -> " ✗"
            else -> ""
        }
        return "CROWD $side$mark"
    }

    /** Prose for the signal history panel. */
    fun longNote(check: SentimentCheck): String {
        val reading = check.reading ?: return "Sentiment: no reading at this candle"
        val side = crowdSide(reading)
        return when (check.verdict) {
            SentimentVerdict.ALIGNED -> "Sentiment aligned (crowd $side)"
            SentimentVerdict.AGAINST -> "Sentiment against (crowd $side)"
            SentimentVerdict.NEUTRAL -> "Sentiment neutral (crowd $side)"
            SentimentVerdict.NO_DATA -> "Sentiment: no reading at this candle"
        }
    }

    /** Plain contrarian reading for the sentiment pane. */
    fun biasText(longPct: Double, shortPct: Double, crowdPct: Int = DEFAULT_CROWD_PCT): String =
        when (favored(longPct, shortPct, crowdPct)) {
            Direction.BEARISH -> "Crowd ${pct(longPct)}% long → contrarian bias SELL"
            Direction.BULLISH -> "Crowd ${pct(shortPct)}% short → contrarian bias BUY"
            null -> "Crowd split under $crowdPct% → no contrarian bias"
        }

    private fun crowdSide(reading: OutlookPoint): String =
        if (reading.longPct >= reading.shortPct) "${pct(reading.longPct)}%L" else "${pct(reading.shortPct)}%S"

    private fun pct(value: Double): String {
        val rounded = (value * 10.0).roundToInt() / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else String.format(Locale.US, "%.1f", rounded)
    }
}
