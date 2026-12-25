package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.SignalProfile
import com.foxtrader.app.domain.model.Timeframe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnrModelRegistryTest {
    private fun card(symbol: String = "XAUUSD", timeframe: Timeframe = Timeframe.M5, config: String = SnrOmegaConfig().version()) =
        SnrModelRegistry.cardFor(symbol, timeframe, SNR_OMEGA_ENGINE_VERSION, SnrEvidence.MODEL_VERSION, config)

    @Test
    fun `the shipped default is exactly the configuration that was tested`() {
        assertEquals(
            "the holdout report no longer describes the default settings",
            SnrModelRegistry.VALIDATED_CONFIG, SnrOmegaConfig().version(),
        )
    }

    @Test
    fun `the tested setup reports that no edge was found`() {
        assertEquals(SnrValidation.NO_EDGE_FOUND, card().validation)
        assertEquals("Deriv name for gold", SnrValidation.NO_EDGE_FOUND, card("XAU/USD").validation)
        assertTrue("interval contains zero", SnrModelRegistry.Holdout.NET_R_LOW < 0 && SnrModelRegistry.Holdout.NET_R_HIGH > 0)
    }

    @Test
    fun `everything else is untested and nothing may vote`() {
        val untested = listOf(
            card("EURUSD"),
            card(timeframe = Timeframe.H1),
            card(config = SnrOmegaConfig(minEvidence = 70).version()),
            card(config = SnrOmegaConfig.preset(SignalProfile.SCALPING).version()),
        )
        untested.forEach { assertEquals(SnrValidation.UNTESTED, it.validation) }
        (untested + card()).forEach { assertFalse(it.mayVote) }
    }

    @Test
    fun `the shipped holdout report says what the card says`() {
        val report = SnrModelRegistry.holdoutReport
        assertEquals(SnrOmegaConfig().version(), report.configVersion)
        assertEquals(SNR_OMEGA_ENGINE_VERSION, report.engineVersion)
        assertEquals(SnrEvidence.MODEL_VERSION, report.modelVersion)
        assertEquals(card().validation.label, report.verdict)
        assertEquals("a later engine does not inherit the result", SnrValidation.UNTESTED,
            SnrModelRegistry.cardFor("XAUUSD", Timeframe.M5, "snr-omega-2", SnrEvidence.MODEL_VERSION, report.configVersion).validation)
    }

    @Test
    fun `view and alert choices keep the validated identity`() {
        val viewed = SnrOmegaConfig(enabled = true, visualMode = SnrVisualMode.RESEARCH, alertsEnabled = true, maxVisibleZones = 20)
        assertEquals(SnrModelRegistry.VALIDATED_CONFIG, viewed.version())
    }
}
