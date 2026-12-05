package com.foxtrader.app.domain.sentiment

/**
 * Community Outlook reading. Percentages come from a parsed payload, never from price.
 */
data class OutlookReading(
    val symbol: String,
    val longPct: Double,
    val shortPct: Double,
    val source: String,
    val longLots: Double? = null,
    val shortLots: Double? = null,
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
            val reading = accept(
                symbol,
                longPct,
                shortPct,
                "Myfxbook Community Outlook",
                longLots = lots(chunk, "Long"),
                shortLots = lots(chunk, "Short"),
            ) ?: continue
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
            val reading = accept(
                symbol,
                longPct,
                shortPct,
                "FoxTrader sentiment API",
                longLots = numberField(window, "longVolume") ?: numberField(window, "longLots"),
                shortLots = numberField(window, "shortVolume") ?: numberField(window, "shortLots"),
            ) ?: continue
            bySymbol.putIfAbsent(reading.symbol, reading)
        }
        return bySymbol.values.toList()
    }

    fun forSymbol(readings: List<OutlookReading>, symbol: String): OutlookReading? {
        val wanted = normalize(symbol)
        return readings.firstOrNull { it.symbol == wanted }
    }

    fun normalize(symbol: String): String =
        symbol.uppercase().filter { it.isLetterOrDigit() || it == '.' }

    private fun side(chunk: String, name: String): Double? {
        val match = Regex("$name</td>\\s*<td>(\\d{1,3}(?:\\.\\d+)?)%", RegexOption.IGNORE_CASE).find(chunk)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    private fun lots(chunk: String, name: String): Double? {
        val match = Regex(
            "$name</td>\\s*<td>\\d{1,3}(?:\\.\\d+)?%</td>\\s*<td>([\\d,]+(?:\\.\\d+)?)\\s*Lots",
            RegexOption.IGNORE_CASE,
        ).find(chunk)
        return match?.groupValues?.getOrNull(1)?.replace(",", "")?.toDoubleOrNull()
    }

    private fun numberField(window: String, name: String): Double? {
        val match = Regex(""""$name"\s*:\s*(-?\d+(?:\.\d+)?)""").find(window)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.takeIf { it >= 0.0 }
    }

    private fun accept(
        symbol: String,
        longPct: Double,
        shortPct: Double,
        source: String,
        longLots: Double? = null,
        shortLots: Double? = null,
    ): OutlookReading? {
        val clean = normalize(symbol)
        if (clean.length !in 2..16) return null
        if (longPct < 0.0 || shortPct < 0.0 || longPct > 100.0 || shortPct > 100.0) return null
        if (kotlin.math.abs(longPct + shortPct - 100.0) > 2.0) return null
        return OutlookReading(clean, longPct, shortPct, source, longLots, shortLots)
    }
}
