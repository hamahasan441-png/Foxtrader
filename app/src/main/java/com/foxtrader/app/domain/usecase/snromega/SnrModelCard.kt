package com.foxtrader.app.domain.usecase.snromega

import com.foxtrader.app.domain.model.Timeframe

/** What out-of-sample research says about one exact engine, model and configuration. */
enum class SnrValidation(val label: String) {
    /** Never tested out of sample on this market, timeframe or configuration. */
    UNTESTED("Not validated here"),

    /** Tested on an untouched holdout; the result cannot be told apart from zero. */
    NO_EDGE_FOUND("No edge found"),

    /** Net expectancy above zero on an untouched holdout, at normal and at doubled costs. */
    EDGE_CONFIRMED("Edge confirmed"),
}

data class SnrModelCard(
    val validation: SnrValidation,
    val summary: String,
    val engineVersion: String,
    val modelVersion: String,
    val configVersion: String,
) {
    /**
     * Whether this model may influence another engine's decision.
     *
     * Everything else can look at SNR OMEGA; nothing may be moved by it until a
     * holdout has earned that. There is no setting for this on purpose.
     */
    val mayVote: Boolean get() = validation == SnrValidation.EDGE_CONFIRMED
}

/** The one place that says how far SNR OMEGA is proven. Full report: SNR_OMEGA_VALIDATION.md. */
object SnrModelRegistry {

    /** `SnrOmegaConfig().version()` at the time of the holdout. A test pins the two together. */
    const val VALIDATED_CONFIG = "cfg-031bb1771b45476e"
    const val VALIDATED_SYMBOL = "XAUUSD"
    val VALIDATED_TIMEFRAME = Timeframe.M5

    /** Holdout 2024-07-01..2025-12-31, opened once, after code and settings were frozen. */
    object Holdout {
        const val TRADES = 70
        const val WIN_RATE = 0.371
        const val NET_R = -0.039
        const val NET_R_LOW = -0.355
        const val NET_R_HIGH = 0.291
        const val PROFIT_FACTOR = 0.94
        const val MAX_DRAWDOWN_R = 12.8
        const val LONGEST_LOSING_STREAK = 9
    }

    fun cardFor(symbol: String, timeframe: Timeframe, engine: String, model: String, config: String): SnrModelCard {
        val tested = engine == SNR_OMEGA_ENGINE_VERSION && model == SnrEvidence.MODEL_VERSION &&
            config == VALIDATED_CONFIG && timeframe == VALIDATED_TIMEFRAME &&
            symbol.filter { it.isLetterOrDigit() }.uppercase().startsWith(VALIDATED_SYMBOL)
        return if (tested) {
            SnrModelCard(
                SnrValidation.NO_EDGE_FOUND,
                "Holdout 2024-07 to 2025-12: ${Holdout.TRADES} trades, average ${Holdout.NET_R}R after costs, " +
                    "95% interval ${Holdout.NET_R_LOW}R to +${Holdout.NET_R_HIGH}R. Treat signals as study material.",
                engine, model, config,
            )
        } else {
            SnrModelCard(
                SnrValidation.UNTESTED,
                "Only XAUUSD M5 with the default settings was tested out of sample, and it showed no edge. " +
                    "This combination has not been tested at all.",
                engine, model, config,
            )
        }
    }
}
