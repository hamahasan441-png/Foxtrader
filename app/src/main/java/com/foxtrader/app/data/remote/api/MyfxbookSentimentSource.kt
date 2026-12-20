package com.foxtrader.app.data.remote.api

import com.foxtrader.app.BuildConfig
import com.foxtrader.app.domain.sentiment.MyfxbookOutlook
import com.foxtrader.app.domain.sentiment.OutlookHistory
import com.foxtrader.app.domain.sentiment.OutlookReading
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * One Community Outlook read for the chart indicator.
 * The FoxTrader API is preferred. The public widget is used only when that API
 * has no reading, and the widget body is reused for five minutes.
 */
object MyfxbookSentimentSource {
    private const val WIDGET = "https://widgets.myfxbook.com/widgets/outlook.html?type=0"
    private const val CACHE_MS = 300_000L

    private val http = OkHttpClient.Builder()
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private var widgetBody: String? = null
    private var widgetAt: Long = 0L

    fun load(symbol: String, nowMs: Long = System.currentTimeMillis()): OutlookReading {
        val wanted = MyfxbookOutlook.normalize(symbol)
        if (wanted.length < 2) error("No symbol")
        apiReading(wanted)?.let { return it }
        val html = widget(nowMs)
        if (html.contains("Just a moment")) error("Myfxbook returned a challenge page")
        return MyfxbookOutlook.forSymbol(MyfxbookOutlook.parseHtml(html), wanted)
            ?: error("No Myfxbook reading for $wanted")
    }

    /**
     * Stored Community Outlook history for the LiT sentiment check. The API
     * history is preferred; without it the live widget reading is used, and
     * it applies only from [nowMs] on, so older candles get no reading.
     */
    fun loadHistory(symbol: String, nowMs: Long = System.currentTimeMillis()): OutlookHistory {
        val wanted = MyfxbookOutlook.normalize(symbol)
        if (wanted.length < 2) error("No symbol")
        apiBody(wanted)?.let { body ->
            MyfxbookOutlook.parseApiHistory(body, wanted)?.let { return it }
        }
        val html = widget(nowMs)
        if (html.contains("Just a moment")) error("Myfxbook returned a challenge page")
        val reading = MyfxbookOutlook.forSymbol(MyfxbookOutlook.parseHtml(html), wanted)
            ?: error("No Myfxbook reading for $wanted")
        return MyfxbookOutlook.historyOf(reading, nowMs)
    }

    private fun apiReading(symbol: String): OutlookReading? {
        val body = apiBody(symbol) ?: return null
        return MyfxbookOutlook.forSymbol(MyfxbookOutlook.parseApi(body), symbol)
    }

    private fun apiBody(symbol: String): String? {
        val base = BuildConfig.FOXTRADER_BASE_URL.trim()
        if (base.isEmpty()) return null
        val root = if (base.endsWith("/")) base else "$base/"
        val body = runCatching { get("${root}api/v1/sentiment?symbol=$symbol") }.getOrNull() ?: return null
        if (body.contains("Just a moment")) return null
        return body
    }

    private fun widget(nowMs: Long): String {
        synchronized(lock) {
            val cached = widgetBody
            if (cached != null && nowMs - widgetAt < CACHE_MS) return cached
        }
        val fresh = get(WIDGET)
        synchronized(lock) {
            widgetBody = fresh
            widgetAt = nowMs
        }
        return fresh
    }

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "FoxTrader/1.0")
            .header("Accept", "text/html,application/json")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            return response.body?.string()?.takeIf { it.isNotBlank() } ?: error("Empty outlook")
        }
    }
}
