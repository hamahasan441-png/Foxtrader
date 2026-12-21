package com.foxtrader.app.domain.usecase.signalintel

import com.foxtrader.app.domain.model.Candle
import com.foxtrader.app.domain.model.LitAnalysis
import com.foxtrader.app.domain.model.LitConfig
import com.foxtrader.app.domain.model.LitHtfContext
import com.foxtrader.app.domain.model.LitLevel
import com.foxtrader.app.domain.model.LitSignal
import com.foxtrader.app.domain.model.LitStage
import com.foxtrader.app.domain.model.LIT_ANALYSIS_CONTEXT_BARS
import com.foxtrader.app.domain.model.Timeframe
import com.foxtrader.app.domain.model.asLitMayMadnessSignalConfig
import com.foxtrader.app.domain.usecase.AnalyzeMarketStructureUseCase
import com.foxtrader.app.domain.usecase.litx.DisplacementDetector
import com.foxtrader.app.domain.usecase.litx.PremiumDiscountCalculator
import com.foxtrader.app.domain.usecase.smc.SmcDetector
import javax.inject.Inject
import javax.inject.Singleton

/**
 * LiT May Madness — classic Liquidity Inducement execution engine on closed bars.
 *
 *   Break (BOS/CHOCH) with displacement -> extreme POI at the leg origin ->
 *   first pullback (IDM) swept -> POI tapped -> internal CHOCH inside the POI ->
 *   optional higher-timeframe bias -> structural target
 *
 * The rules live in [LitClassicSetup]. A signal is emitted only when its
 * confirmation candle is the newest closed candle, so the live chart, replay,
 * scanner and backtest share one non-repainting decision boundary.
 */
@Singleton
@Suppress("UNUSED_PARAMETER", "LongParameterList")
class LitEngine @Inject constructor(
    // The first six parameters are kept for source compatibility with existing
    // DI wiring and manual construction; the classic setup does not use them.
    smcDetector: SmcDetector,
    analyzeStructure: AnalyzeMarketStructureUseCase,
    displacementDetector: DisplacementDetector,
    premiumDiscount: PremiumDiscountCalculator,
    structureDetector: LitProStructureDetector = LitProStructureDetector(),
    sequenceValidator: LitSequenceValidator = LitSequenceValidator(),
    poiDivergenceDetector: LitPoiDivergenceDetector = LitPoiDivergenceDetector(),
) {

    private val setupFinder = LitClassicSetup(poiDivergenceDetector)

    /**
     * Analyse the closed candles in [candles]. [htf] is an optional
     * higher-timeframe series for the bias check; bars of it that had not
     * closed by the newest candle's close are ignored.
     */
    fun analyze(
        symbol: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        config: LitConfig = LitConfig(),
        htf: LitHtfContext? = null,
    ): LitAnalysis {
        val cfg = config.asLitMayMadnessSignalConfig()
        val windowStart = litMayMadnessWindowStart(candles.size)
        val window = if (windowStart == 0) candles else candles.subList(windowStart, candles.size)
        return analyzeWindow(symbol, timeframe, window, cfg, htf).withIndexOffset(windowStart)
    }

    private fun analyzeWindow(
        symbol: String,
        timeframe: Timeframe,
        candles: List<Candle>,
        config: LitConfig,
        htf: LitHtfContext?,
    ): LitAnalysis {
        val integrity = SignalSeriesIntegrity.validate(candles, MIN_BARS)
        if (!integrity.valid) {
            return LitAnalysis.empty(symbol, timeframe, integrity.reason ?: "Invalid market data.")
        }
        val cfg = config.sanitized()
        val outcome = setupFinder.find(
            candles = candles,
            timeframeMs = timeframe.minutes * 60_000L,
            cfg = cfg,
            htf = htf?.takeIf { it.timeframe.minutes > timeframe.minutes },
        )
        val setup = outcome.setup
            ?: return LitAnalysis(symbol, timeframe, outcome.stage, null, outcome.narrative, outcome.context)
        val signal = LitSignal(
            symbol = symbol,
            timeframe = timeframe,
            direction = setup.direction,
            entry = setup.entry,
            stopLoss = setup.stop,
            takeProfit = setup.target,
            confidence = setup.score,
            sweepIndex = setup.sweepIndex,
            shiftIndex = setup.breakIndex,
            confirmationIndex = setup.confirmationIndex,
            timestamp = candles[setup.confirmationIndex].timestamp,
            confirmations = setup.confirmations,
            rationale = setup.rationale,
            takeProfit2 = setup.target2,
        )
        return LitAnalysis(
            symbol = symbol,
            timeframe = timeframe,
            stage = LitStage.VALIDATED,
            signal = signal,
            narrative = setup.rationale,
            context = outcome.context,
        )
    }

    private companion object {
        const val MIN_BARS = 60
    }
}

/**
 * Where the analysis window starts.
 *
 * This is the engine's *context*, not the live window. They used to be the same
 * number, so shortening the live read to a hundred candles would also have
 * blinded the detector to the structure it needs — pivots, a break, a point of
 * interest — and the study would have gone quiet for a reason that has nothing
 * to do with the market.
 */
internal fun litMayMadnessWindowStart(candleCount: Int): Int =
    (candleCount - LIT_ANALYSIS_CONTEXT_BARS).coerceAtLeast(0)

private fun LitAnalysis.withIndexOffset(offset: Int): LitAnalysis {
    if (offset == 0) return this
    return copy(
        signal = signal?.let { confirmed ->
            confirmed.copy(
                sweepIndex = confirmed.sweepIndex + offset,
                shiftIndex = confirmed.shiftIndex + offset,
                confirmationIndex = confirmed.confirmationIndex + offset,
            )
        },
        context = context.copy(
            pullback = context.pullback?.withIndexOffset(offset),
            inducement = context.inducement?.withIndexOffset(offset),
            bos = context.bos?.withIndexOffset(offset),
            choch = context.choch?.withIndexOffset(offset),
            poi = context.poi?.copy(
                originIndex = context.poi.originIndex + offset,
                confirmationIndex = context.poi.confirmationIndex + offset,
            ),
            scob = context.scob?.copy(
                originIndex = context.scob.originIndex + offset,
                confirmationIndex = context.scob.confirmationIndex + offset,
            ),
        ),
    )
}

private fun LitLevel.withIndexOffset(offset: Int): LitLevel = copy(
    originIndex = originIndex + offset,
    confirmationIndex = confirmationIndex + offset,
)
