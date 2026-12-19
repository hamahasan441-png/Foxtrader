package com.foxtrader.app.domain.usecase.stronglevel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * Golden test against the supplied kit in `app/src/test/resources/stronglevel/`:
 * `xauusd_m1_utc_mid.csv` -> `expected_levels.csv` (73 rows),
 * `expected_pois.csv` (359 rows), `expected_signals.csv` (33 rows).
 *
 * Times must match exactly; prices within 0.001.
 * An empty time in the POI file means "not within this data".
 */
class StrongLevelGoldenTest {

    private val fmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private fun resource(name: String): String? =
        javaClass.getResourceAsStream("/stronglevel/$name")?.bufferedReader()?.use { it.readText() }

    private fun ts(ms: Long?): String =
        if (ms == null) "" else fmt.format(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC))

    private fun parseTime(text: String): Long =
        LocalDateTime.parse(text, fmt).toInstant(ZoneOffset.UTC).toEpochMilli()

    private data class Csv(val header: List<String>, val rows: List<List<String>>) {
        fun col(name: String): Int = header.indexOf(name)
    }

    private fun parseCsv(text: String): Csv {
        val lines = text.trim().lines().filter { it.isNotEmpty() }
        val header = lines.first().split(",")
        val rows = lines.drop(1).map { it.split(",") }
        return Csv(header, rows)
    }

    private fun assertClose(message: String, expected: String, actual: Double, tol: Double = 0.001) {
        if (expected.isEmpty()) {
            assertTrue("$message: expected empty, got $actual", actual.isNaN())
        } else {
            val e = expected.toDouble()
            assertTrue("$message: expected $e got $actual", abs(e - actual) <= tol)
        }
    }

    @Test
    fun goldenMatchesExpectedLevelsPoisAndSignals() {
        val input = resource("xauusd_m1_utc_mid.csv")
        assumeTrue(
            "Kit input xauusd_m1_utc_mid.csv was not supplied with the prompt; golden test cannot run.",
            input != null,
        )
        val expectedLevelsText = resource("expected_levels.csv")
        val expectedPoisText = resource("expected_pois.csv")
        val expectedSignalsText = resource("expected_signals.csv")
        assertNotNull(expectedLevelsText)
        assertNotNull(expectedPoisText)
        assertNotNull(expectedSignalsText)

        val engine = StrongLevelEngine("XAUUSD", StrongLevelConfig())
        val lines = input!!.trim().lines()
        val header = lines.first().split(",")
        val iTime = header.indexOf("time")
        val iOpen = header.indexOf("open")
        val iHigh = header.indexOf("high")
        val iLow = header.indexOf("low")
        val iClose = header.indexOf("close")
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val p = line.split(",")
            engine.feedClosedCandle(
                M1Candle(
                    timeUtcMs = parseTime(p[iTime]),
                    open = p[iOpen].toDouble(),
                    high = p[iHigh].toDouble(),
                    low = p[iLow].toDouble(),
                    close = p[iClose].toDouble(),
                )
            )
        }

        // ---- levels: 73 rows
        val expLevels = parseCsv(expectedLevelsText!!)
        val levels = engine.levels()
        assertEquals("levels row count", 73, expLevels.rows.size)
        assertEquals("levels row count (engine)", expLevels.rows.size, levels.size)
        for (i in expLevels.rows.indices) {
            val r = expLevels.rows[i]
            val a = levels[i]
            assertEquals("levels[$i].source", r[0], a.source.name)
            assertEquals("levels[$i].kind", r[1], a.kind.name)
            assertClose("levels[$i].price", r[2], a.price)
            assertEquals("levels[$i].pivot_time", r[3], ts(a.pivotTimeUtcMs))
            assertEquals("levels[$i].active_from", r[4], ts(a.activeFromUtcMs))
            assertEquals("levels[$i].expiry", r[5], a.expiryMinutes.toString())
        }

        // ---- POIs: 359 rows
        val expPois = parseCsv(expectedPoisText!!)
        val pois = engine.pois()
        assertEquals("POI row count", 359, expPois.rows.size)
        assertEquals("POI row count (engine)", expPois.rows.size, pois.size)
        for (i in expPois.rows.indices) {
            val r = expPois.rows[i]
            val a = pois[i]
            assertEquals("pois[$i].tf", r[0], a.timeframe.name)
            assertEquals("pois[$i].type", r[1], a.type.name)
            assertClose("pois[$i].low", r[2], a.low)
            assertClose("pois[$i].high", r[3], a.high)
            assertEquals("pois[$i].candle_time", r[4], ts(a.candleTimeUtcMs))
            assertEquals("pois[$i].active_from", r[5], ts(a.activeFromUtcMs))
            assertEquals("pois[$i].first_touch", r[6], ts(a.firstTouchUtcMs))
            assertEquals("pois[$i].invalidated", r[7], ts(a.invalidatedUtcMs))
        }

        // ---- signals: 33 rows (22 OK, 6 OPPOSING_POI, 5 CONCURRENT; 13 SL, 5 TP, 4 TIME; +4.241R gross)
        val expSignals = parseCsv(expectedSignalsText!!)
        val signals = engine.signals()
        assertEquals("signal row count", 33, expSignals.rows.size)
        assertEquals("signal row count (engine)", expSignals.rows.size, signals.size)
        assertEquals(22, signals.count { it.status == SignalStatus.OK })
        assertEquals(6, signals.count { it.status == SignalStatus.OPPOSING_POI })
        assertEquals(5, signals.count { it.status == SignalStatus.CONCURRENT })
        assertEquals(0, signals.count { it.status == SignalStatus.BLACKOUT })
        assertEquals(13, signals.count { it.exitReason == ExitReason.SL })
        assertEquals(5, signals.count { it.exitReason == ExitReason.TP })
        assertEquals(4, signals.count { it.exitReason == ExitReason.TIME })
        val totalR = signals.sumOf { it.rGross ?: 0.0 }
        assertTrue("total R gross $totalR should be +4.241", abs(totalR - 4.241) <= 0.001)
        for (i in expSignals.rows.indices) {
            val r = expSignals.rows[i]
            val a = signals[i]
            assertEquals("signals[$i].time", r[0], ts(a.timeUtcMs))
            assertEquals("signals[$i].side", r[1], a.side.name)
            assertClose("signals[$i].level", r[2], a.level)
            assertEquals("signals[$i].source", r[3], a.source.name)
            assertEquals("signals[$i].pivot_time", r[4], ts(a.pivotTimeUtcMs))
            assertClose("signals[$i].atr", r[5], a.atr)
            if (r[6].isEmpty()) assertTrue("signals[$i].poi_distance_atr expected empty", a.poiDistanceAtr == null)
            else assertClose("signals[$i].poi_distance_atr", r[6], a.poiDistanceAtr ?: Double.NaN)
            assertEquals("signals[$i].status", r[7], a.status.name)
            assertClose("signals[$i].entry", r[8], a.entry)
            assertClose("signals[$i].sl", r[9], a.sl)
            assertClose("signals[$i].tp", r[10], a.tp)
            assertEquals("signals[$i].taken", r[11], if (a.taken) "True" else "False")
            assertEquals("signals[$i].exit_time", r[12], ts(a.exitTimeUtcMs))
            if (r[13].isEmpty()) assertTrue("signals[$i].exit_price expected empty", a.exitPrice == null)
            else assertClose("signals[$i].exit_price", r[13], a.exitPrice ?: Double.NaN)
            assertEquals("signals[$i].exit_reason", r[14], a.exitReason?.name ?: "")
            if (r[15].isEmpty()) assertTrue("signals[$i].r_gross expected empty", a.rGross == null)
            else assertClose("signals[$i].r_gross", r[15], a.rGross ?: Double.NaN)
        }
    }
}
