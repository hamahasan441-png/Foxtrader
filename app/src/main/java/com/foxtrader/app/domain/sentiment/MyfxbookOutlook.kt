package com.foxtrader.app.domain.sentiment

/**
 * Community Outlook reading. Percentages come from a parsed payload, never from price.
 */
data class OutlookReading(
    val symbol: String,
    val longPct: Double,
    val shortPct: Double,
    val source: String,
)

/**
 * Reads Myfxbook Community Outlook HTML and the FoxTrader sentiment JSON.
 * A row that is not a real long/short split is dropped.
 */
object MyfxbookOutlook {
    private val symbolInHtml = Regex("/outlook/([A-Z0-9.]+)")
    private val symbolField = Regex(""""symbol"\s*:\s*"([A-Z0-9.]{2,16})"""")
    private val longField = Regex(""""longPct"\s*:\s*(-?\d+(?:\.\d+)?)""")
    private val shortField = Regex(""""shortPct"\s*:\s*(-?\d+(?:\.\d+)?)""")

    fun parseHtml(html: String): List<OutlookReading> {
        val bySymbol = LinkedHashMap<String, OutlookReading>()
        for (chunk in html.split("symbolId=\"").drop(1)) {
            val symbol = symbolInHtml.find(chunk)?.groupValues?.getOrNull(1) ?: continue
            val shortPct = side(chunk, "Short") ?: continue
            val longPct = side(chunk, "Long") ?: continue
            val reading = accept(symbol, longPct, shortPct, "Myfxbook Community Outlook") ?: continue
            bySymbol[reading.symbol] = reading
        }
        return bySymbol.values.toList()
    }

    fun parseApi(json: String): List<OutlookReading> {
        val bySymbol = LinkedHashMap<String, OutlookReading>()
        for (match in symbolField.findAll(json)) {
            val symbol = match.groupValues[1]
            val window = json.substring(match.range.first, minOf(json.length, match.range.last + 420))
            val longPct = longField.find(window)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
            val shortPct = shortField.find(window)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
            val reading = accept(symbol, longPct, shortPct, "FoxTrader sentiment API") ?: continue
            bySymbol.putIfAbsent(reading.symbol, reading)
        }
        return bySymbol.values.toList()
    }

    /**
     * Stored snapshots for [symbol] from the FoxTrader sentiment API, oldest
     * first. Uses the `points` history and the current `rows` entry. Returns
     * null when the payload holds no real reading for the symbol.
     */
    fun parseApiHistory(json: String, symbol: String): OutlookHistory? {
        val wanted = normalize(symbol)
        val byTime = java.util.TreeMap<Long, OutlookPoint>()
        for (section in listOf("rows", "points")) {
            for (obj in objectsIn(json, section)) {
                val rowSymbol = symbolField.find(obj)?.groupValues?.getOrNull(1) ?: continue
                if (normalize(rowSymbol) != wanted) continue
                val longPct = longField.find(obj)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
                val shortPct = shortField.find(obj)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
                val at = collectedField.find(obj)?.groupValues?.getOrNull(1)?.let(::epochMs) ?: continue
                accept(rowSymbol, longPct, shortPct, "FoxTrader sentiment API") ?: continue
                byTime[at] = OutlookPoint(at, longPct, shortPct)
            }
        }
        if (byTime.isEmpty()) return null
        val newest = byTime.lastKey()
        val confirmed = lastSuccessField.find(json)?.groupValues?.getOrNull(1)?.let(::epochMs)
        return OutlookHistory(
            symbol = wanted,
            points = byTime.values.toList(),
            confirmedThroughMs = maxOf(newest, confirmed ?: newest),
            source = "FoxTrader sentiment API",
        )
    }

    /** A single live reading, known only from [atMs] on. */
    fun historyOf(reading: OutlookReading, atMs: Long): OutlookHistory = OutlookHistory(
        symbol = reading.symbol,
        points = listOf(OutlookPoint(atMs, reading.longPct, reading.shortPct)),
        confirmedThroughMs = atMs,
        source = reading.source,
    )

    fun forSymbol(readings: List<OutlookReading>, symbol: String): OutlookReading? {
        val wanted = normalize(symbol)
        return readings.firstOrNull { it.symbol == wanted }
    }

    fun normalize(symbol: String): String =
        symbol.uppercase().filter { it.isLetterOrDigit() || it == '.' }

    private val collectedField = Regex(""""collectedAt"\s*:\s*"([^"]{10,40})"""")
    private val lastSuccessField = Regex(""""lastSuccessAt"\s*:\s*"([^"]{10,40})"""")
    private val flatObject = Regex("""\{[^{}]*\}""")

    /** Flat objects inside the JSON array named [key]; the API's rows hold no nesting. */
    private fun objectsIn(json: String, key: String): List<String> {
        val start = Regex(""""$key"\s*:\s*\[""").find(json) ?: return emptyList()
        val end = json.indexOf(']', start.range.last + 1).takeIf { it >= 0 } ?: return emptyList()
        return flatObject.findAll(json.substring(start.range.last + 1, end)).map { it.value }.toList()
    }

    private fun epochMs(iso: String): Long? =
        runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull()

    private fun side(chunk: String, name: String): Double? {
        val match = Regex("$name</td>\\s*<td>(\\d{1,3}(?:\\.\\d+)?)%", RegexOption.IGNORE_CASE).find(chunk)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    private fun accept(symbol: String, longPct: Double, shortPct: Double, source: String): OutlookReading? {
        val clean = normalize(symbol)
        if (clean.length !in 2..16) return null
        if (longPct < 0.0 || shortPct < 0.0 || longPct > 100.0 || shortPct > 100.0) return null
        if (kotlin.math.abs(longPct + shortPct - 100.0) > 2.0) return null
        return OutlookReading(clean, longPct, shortPct, source)
    }
}
