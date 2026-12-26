package com.foxtrader.app.di

import com.foxtrader.app.domain.usecase.ai.AgentOrchestrator
import com.foxtrader.app.domain.usecase.ai.agents.IctAgent
import com.foxtrader.app.domain.usecase.ai.agents.LiquiditySweepAgent
import com.foxtrader.app.domain.usecase.ai.agents.LitAgent
import com.foxtrader.app.domain.usecase.ai.agents.MarketStructureAgent
import com.foxtrader.app.domain.usecase.ai.agents.NewsAgent
import com.foxtrader.app.domain.usecase.ai.agents.OrderFlowAgent
import com.foxtrader.app.domain.usecase.ai.agents.PsychologyAgent
import com.foxtrader.app.domain.usecase.ai.agents.RiskAgent
import com.foxtrader.app.domain.usecase.ai.agents.SmartMoneyAgent
import com.foxtrader.app.domain.usecase.ai.agents.StrategyAgent
import com.foxtrader.app.domain.usecase.ai.agents.TrendAgent
import com.foxtrader.app.domain.usecase.ai.agents.VolumeAgent
import com.foxtrader.app.domain.usecase.ai.provider.AiProviderClient
import com.foxtrader.app.domain.usecase.ai.provider.NoOpAiProviderClient
import com.foxtrader.app.domain.usecase.liquiditysweep.LiquiditySweepEngine
import com.foxtrader.app.domain.usecase.preferences.AppPreferences
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Assembles the multi-agent AI reasoning layer.
 *
 * Provides a singleton [AgentOrchestrator] with ALL 12 reasoning agents
 * pre-registered. The Liquidity Sweep agent reads the settings the chart's
 * Liquidity Sweep study runs with, so Master AI sees the same indicator. The [com.foxtrader.app.domain.usecase.ai.MasterDecisionEngine]
 * has an `@Inject` constructor and is provided automatically.
 *
 * Also binds [AiProviderClient] to [NoOpAiProviderClient] as the default
 * (offline-only) implementation. When a user configures an external provider
 * via Settings, the feature code switches dynamically; the DI binding here
 * ensures every injection site receives a safe no-op by default.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AiModule {

    @Binds
    @Singleton
    abstract fun bindAiProviderClient(impl: NoOpAiProviderClient): AiProviderClient

    companion object {

        @Provides
        @Singleton
        fun provideAgentOrchestrator(
            marketStructureAgent: MarketStructureAgent,
            trendAgent: TrendAgent,
            volumeAgent: VolumeAgent,
            orderFlowAgent: OrderFlowAgent,
            smartMoneyAgent: SmartMoneyAgent,
            ictAgent: IctAgent,
            litAgent: LitAgent,
            riskAgent: RiskAgent,
            psychologyAgent: PsychologyAgent,
            newsAgent: NewsAgent,
            strategyAgent: StrategyAgent,
            liquiditySweepEngine: LiquiditySweepEngine,
            appPreferences: AppPreferences,
        ): AgentOrchestrator = AgentOrchestrator().apply {
            registerAgent(marketStructureAgent)
            registerAgent(trendAgent)
            registerAgent(volumeAgent)
            registerAgent(orderFlowAgent)
            registerAgent(smartMoneyAgent)
            registerAgent(ictAgent)
            registerAgent(litAgent)
            registerAgent(
                LiquiditySweepAgent(
                    engine = liquiditySweepEngine,
                    config = { appPreferences.liquiditySweepConfig.value },
                ),
            )
            registerAgent(riskAgent)
            registerAgent(psychologyAgent)
            registerAgent(newsAgent)
            registerAgent(strategyAgent)
        }
    }
}
