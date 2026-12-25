package com.foxtrader.app.domain.usecase.signalintel

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.ChartSignal
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.SignalSource
import com.foxtrader.app.domain.usecase.chart.SignalComputer
import com.foxtrader.app.domain.usecase.smt.SmtDivergenceDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SNR OMEGA may be read by the fusion layer, but an unproven model must not move it. */
class SnrOmegaFusionTest {
    private val engine = SignalFusionEngine(SignalEvidenceReducer())
    private val smt = SmtDivergenceDetector.SmtDivergence(
        primarySymbol = "XAUUSD",
        peerSymbol = "XAGUSD",
        direction = Direction.BULLISH,
        type = SmtDivergenceDetector.SmtType.PRIMARY_SWEEP_PEER_FAIL,
        primaryIndex = 8,
        peerIndex = 8,
        primaryPrice = 1.0,
        peerPrice = 1.0,
        correlation = 0.9,
        confidence = 70.0,
        detail = "test",
    )

    private fun evidence(mayVote: Boolean, direction: Direction = Direction.BEARISH) =
        SignalFusionEngine.SnrOmegaEvidence(direction, 90, mayVote, "test")

    private fun fuse(snr: SignalFusionEngine.SnrOmegaEvidence?, peers: List<SmtDivergenceDetector.SmtDivergence> = listOf(smt)) =
        engine.fuse(null, null, null, null, peers, latestConfirmedIndex = 9, snrOmega = snr).fusion

    @Test
    fun `an unproven model is listed but changes no number`() {
        val without = fuse(null)
        val with = fuse(evidence(mayVote = false))
        assertEquals(without.direction, with.direction)
        assertEquals(without.score, with.score)
        assertEquals(without.conflict, with.conflict)
        assertEquals(without.confirmations, with.confirmations)
        val listed = with.components.single { it.name == SignalFusionEngine.SNR_OMEGA }
        assertEquals(false, listed.active)
        assertNull("alone it is no evidence at all", fuse(evidence(mayVote = false), emptyList()).direction)
    }

    @Test
    fun `a proven model would count, within the structure family`() {
        assertTrue(fuse(evidence(mayVote = true)).conflict)
        assertEquals(
            SignalEvidenceReducer().family("LiTX"),
            SignalEvidenceReducer().family(SignalFusionEngine.SNR_OMEGA),
        )
    }

    @Test
    fun `chart signals of SNR OMEGA neither give nor receive confluence`() {
        val candles = List(10) { Candle(1_700_000_000_000L + it * 60_000L, 1.08, 1.081, 1.079, 1.08, 1.0) }
        fun signal(source: SignalSource, id: String) = ChartSignal(
            id = id, source = source, direction = Direction.BULLISH, entry = 1.08, sl = 1.07, tp = 1.10,
            barIndex = 9, timestamp = candles[9].timestamp, confidence = 0.60, isLive = true, label = id,
        )
        val computer = SignalComputer(SignalEvidenceReducer())
        fun compute(vararg signals: ChartSignal) =
            computer.computeSignals(null, null, emptyList(), candles, candles[9].timestamp, signals.toList())
                .associate { it.source to it.confidence }

        val litX = signal(SignalSource.PIVOT_SWEEP_DIVERGENCE, "other")
        val snr = signal(SignalSource.SNR_OMEGA, "snr")
        val together = compute(litX, snr)
        assertEquals(compute(litX).getValue(litX.source), together.getValue(litX.source), 1e-12)
        assertEquals(0.60, together.getValue(SignalSource.SNR_OMEGA), 1e-12)
    }
}
