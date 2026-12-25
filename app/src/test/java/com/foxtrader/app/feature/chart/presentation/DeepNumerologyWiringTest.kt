package com.foxtrader.app.feature.chart.presentation

import com.foxtrader.app.domain.model.ChartBarMode
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologyEngine
import com.foxtrader.app.domain.usecase.deepnumerology.DeepNumerologySettings
import com.foxtrader.app.domain.usecase.deepnumerology.NumerologyDisplayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepNumerologyWiringTest {

    @Test
    fun `Deep Numerology toggle is off by default and marks the chart active when on`() {
        val off = IndicatorToggles()
        assertFalse(off.deepNumerology)
        val on = off.copy(deepNumerology = true)
        assertTrue(on.anyActive)
        assertTrue(on.smcSuiteActive.not())
    }

    @Test
    fun `Deep Numerology readiness needs time bars and keeps its experimental hint`() {
        val incompatible = IndicatorReadinessCatalog.status(
            study = ChartStudyId.DEEP_NUMEROLOGY,
            candleCount = 500,
            barMode = ChartBarMode.RENKO,
        )
        assertEquals(IndicatorReadinessLevel.INCOMPATIBLE, incompatible.level)
        assertEquals("Time bars only", incompatible.label)
        val ready = IndicatorReadinessCatalog.status(
            study = ChartStudyId.DEEP_NUMEROLOGY,
            candleCount = 500,
            barMode = ChartBarMode.TIME,
        )
        assertEquals(IndicatorReadinessLevel.READY, ready.level)
        assertTrue(ready.label.contains("Experimental, signals only"))
    }

    @Test
    fun `every supported Deep Numerology timeframe maps to a positive bar length`() {
        val supported = listOf(Timeframe.M1, Timeframe.M5, Timeframe.M15, Timeframe.M30, Timeframe.H1, Timeframe.H4, Timeframe.D1)
        supported.forEach { tf -> assertTrue(tf.minutes > 0) }
        val labels = supported.map { it.label }
        assertEquals(labels.size, labels.distinct().size)
    }

    @Test
    fun `default display mode is SMART and research is off`() {
        val cfg = DeepNumerologySettings()
        assertEquals(NumerologyDisplayMode.SMART, cfg.sanitized().displayMode)
        assertFalse(cfg.researchEnabled)
        assertTrue(cfg.sanitized().enabledEngines.none { it.isResearch })
    }

    @Test
    fun `engine returns an analysis with a reason when history is too short`() {
        val start = 1_700_000_000_000L
        val candles = List(20) { i -> Candle(start + i * 900_000L, 100.0 + i * 0.1, 101.0 + i * 0.1, 99.0 + i * 0.1, 100.5 + i * 0.1, 10.0) }
        val analysis = DeepNumerologyEngine.analyse("T", "M15", "FIXTURE", candles, 900_000L, DeepNumerologySettings())
        assertNotNull(analysis)
        assertEquals(20, analysis.barsAnalysed)
        assertTrue(analysis.signals.isEmpty())
        assertTrue(analysis.noSignalReason.contains("at least"))
    }
}
