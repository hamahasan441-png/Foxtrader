package com.foxtrader.app.feature.chart.presentation

import com.foxtrader.app.domain.model.LitSentimentMode
import com.foxtrader.app.domain.sentiment.OutlookHistory
import com.foxtrader.app.domain.sentiment.SentimentLitGate

/**
 * What the chart needs to tag LiT May Madness arrows with crowd sentiment.
 * [history] is null until a reading has loaded; [message] explains why.
 */
data class LitSentimentState(
    val history: OutlookHistory? = null,
    val mode: LitSentimentMode = LitSentimentMode.LABEL,
    val crowdPct: Int = SentimentLitGate.DEFAULT_CROWD_PCT,
    val message: String = "",
)
