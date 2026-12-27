package com.foxtrader.app.feature.chart.presentation.components

import com.foxtrader.app.feature.chart.presentation.components.layers.candleWidths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandleWidthsTest {

    @Test
    fun `wick is always exactly centred in the body`() {
        val densities = floatArrayOf(1f, 1.5f, 2f, 2.625f, 2.75f, 3f, 3.5f, 4f)
        var slot = 3f
        while (slot < 60f) {
            for (density in densities) {
                val w = candleWidths(slot, density)
                assertTrue("body >= 1 at $slot/$density", w.body >= 1)
                assertTrue("wick >= 1 at $slot/$density", w.wick >= 1)
                assertTrue("wick <= body at $slot/$density", w.wick <= w.body)
                assertEquals("parity at $slot/$density", 0, (w.body - w.wick) % 2)
            }
            slot += 0.37f
        }
    }

    @Test
    fun `neighbouring bodies keep a visible gap`() {
        var slot = 4f
        while (slot < 60f) {
            val w = candleWidths(slot, 3f)
            assertTrue("gap at $slot", w.body < slot)
            slot += 0.5f
        }
    }

    @Test
    fun `garbage inputs degrade instead of throwing`() {
        val nan = candleWidths(Float.NaN, Float.NaN)
        assertTrue(nan.body >= 1 && nan.wick >= 1)
        val negative = candleWidths(-4f, 0f)
        assertTrue(negative.body >= 1 && negative.wick >= 1)
    }
}
