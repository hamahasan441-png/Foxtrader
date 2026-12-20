package com.foxtrader.app.domain.sentiment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MyfxbookOutlookTest {
    private val html = """
        <tr symbolId="1">
          <a href="https://www.myfxbook.com/community/outlook/EURUSD">EURUSD</a>
          <td>Short</td><td>18%</td><td>3,101.61 Lots</td><td>6732</td>
          <td>Long</td><td>81%</td><td>13437.91 Lots</td><td>27199</td>
        </tr>
        <tr symbolId="2">
          <a href="/outlook/USDJPY">USDJPY</a>
          <td>Short</td><td>150%</td>
        </tr>
        <tr symbolId="3">
          <a href="/outlook/EURDKK">EURDKK</a>
          <td>Short</td><td>0%</td><td>0 Lots</td><td>0</td>
          <td>Long</td><td>0%</td><td>0 Lots</td><td>0</td>
        </tr>
    """.trimIndent()

    @Test
    fun htmlKeepsARealSplitAndDropsBrokenRows() {
        val readings = MyfxbookOutlook.parseHtml(html)
        assertEquals(listOf("EURUSD"), readings.map { it.symbol })
        assertEquals(81.0, readings[0].longPct, 0.0)
        assertEquals(18.0, readings[0].shortPct, 0.0)
        assertEquals("Myfxbook Community Outlook", readings[0].source)
    }

    @Test
    fun apiUsesTheFirstRealRowForTheSymbol() {
        val json = """
            {"rows":[{"symbol":"EURUSD","longPct":78,"shortPct":21}],
             "events":[{"symbol":"EURUSD","longPct":1,"shortPct":1}]}
        """.trimIndent()
        val reading = MyfxbookOutlook.forSymbol(MyfxbookOutlook.parseApi(json), "eur/usd")
        assertEquals("EURUSD", reading?.symbol)
        assertEquals(78.0, reading?.longPct ?: 0.0, 0.0)
        assertEquals(21.0, reading?.shortPct ?: 0.0, 0.0)
        assertNull(MyfxbookOutlook.forSymbol(MyfxbookOutlook.parseApi("""{"symbols":[]}"""), "EURUSD"))
    }

    @Test
    fun apiHistoryIsOrderedPerSymbolAndConfirmedByTheLastScan() {
        val json = """
            {"status":{"status":"ok","lastSuccessAt":"2026-12-20T12:30:00Z"},
             "rows":[{"symbol":"EURUSD","longPct":70,"shortPct":30,"collectedAt":"2026-12-20T12:00:00Z"}],
             "events":[{"symbol":"EURUSD","previousLong":1}],
             "points":[
               {"symbol":"EURUSD","longPct":62,"shortPct":38,"collectedAt":"2026-12-20T11:00:00Z"},
               {"symbol":"GBPUSD","longPct":40,"shortPct":60,"collectedAt":"2026-12-20T11:30:00Z"},
               {"symbol":"EURUSD","longPct":150,"shortPct":38,"collectedAt":"2026-12-20T11:15:00Z"},
               {"symbol":"EURUSD","longPct":70,"shortPct":30,"collectedAt":"2026-12-20T12:00:00Z"}
             ]}
        """.trimIndent()
        val history = MyfxbookOutlook.parseApiHistory(json, "eur/usd")!!
        assertEquals("EURUSD", history.symbol)
        assertEquals(listOf(62.0, 70.0), history.points.map { it.longPct })
        assertEquals(java.time.Instant.parse("2026-12-20T11:00:00Z").toEpochMilli(), history.points[0].collectedAtMs)
        assertEquals(java.time.Instant.parse("2026-12-20T12:30:00Z").toEpochMilli(), history.confirmedThroughMs)
        assertNull(MyfxbookOutlook.parseApiHistory(json, "USDJPY"))
    }
}
