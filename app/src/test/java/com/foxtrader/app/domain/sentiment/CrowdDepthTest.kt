package com.foxtrader.app.domain.sentiment

import org.junit.Assert.assertEquals
import org.junit.Test

class CrowdDepthTest {
    @Test
    fun scalpNeedsOnePointAndASlowChartNeedsThree() {
        assertEquals(1, CrowdDepth.minMove(5 * 60_000L))
        assertEquals(1, CrowdDepth.minMove(15 * 60_000L))
        assertEquals(2, CrowdDepth.minMove(60 * 60_000L))
        assertEquals(3, CrowdDepth.minMove(4 * 60 * 60_000L))
    }

    @Test
    fun growingLongLotsPlusAReclaimIsOneSell() {
        val previous = reading(70.0, 30.0, 100.0, 40.0)
        val current = reading(73.0, 27.0, 120.0, 40.0)
        val decision = CrowdDepth.confirm(previous, current, minDelta = 3, sweep = CrowdAction.SELL)
        assertEquals(CrowdAction.SELL, decision.action)
        assertEquals("73/27", decision.label)
    }

    @Test
    fun onePointIsNotEnoughWhenThreeAreRequiredAndOppositeLotsDoNotArm() {
        val previous = reading(70.0, 30.0, 100.0, 40.0)
        val small = CrowdDepth.confirm(previous, reading(71.0, 29.0, 110.0, 40.0), 3, CrowdAction.SELL)
        assertEquals(CrowdAction.WAIT, small.action)
        val faded = CrowdDepth.confirm(previous, reading(74.0, 26.0, 40.0, 100.0), 3, CrowdAction.SELL)
        assertEquals(CrowdAction.WAIT, faded.action)
    }

    @Test
    fun aSingleReadingShowsTheRatioAndDoesNotTrade() {
        val decision = CrowdDepth.preview(reading(78.0, 22.0, 4150.0, 1228.0))
        assertEquals(CrowdAction.WAIT, decision.action)
        assertEquals("78/22", decision.label)
    }

    @Test
    fun htmlLotsSurviveOnTheReading() {
        val html = """
            <tr symbolId="2">
              <a href="/outlook/GBPUSD">GBPUSD</a>
              <td>Short</td><td>23%</td><td>1,228.33 Lots</td><td>4199</td>
              <td>Long</td><td>77%</td><td>4,150.55 Lots</td><td>12422</td>
            </tr>
        """.trimIndent()
        val reading = MyfxbookOutlook.parseHtml(html).single()
        assertEquals(4150.55, reading.longLots ?: 0.0, 0.0)
        assertEquals(1228.33, reading.shortLots ?: 0.0, 0.0)
    }

    private fun reading(longPct: Double, shortPct: Double, longLots: Double, shortLots: Double) =
        OutlookReading("GBPUSD", longPct, shortPct, "test", longLots, shortLots)
}
