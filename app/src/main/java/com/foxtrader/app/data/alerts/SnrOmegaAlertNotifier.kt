package com.foxtrader.app.data.alerts

import android.content.Context
import com.foxtrader.app.R
import com.foxtrader.app.domain.model.AlertChannel
import com.foxtrader.app.domain.model.AlertPriority
import com.foxtrader.app.domain.model.Direction
import com.foxtrader.app.domain.model.FoxAlert
import com.foxtrader.app.domain.usecase.snromega.SnrModelCard
import com.foxtrader.app.domain.usecase.snromega.model.SnrSignal
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Announces a confirmed SNR OMEGA setup through the app's normal alert pipeline.
 *
 * It says what the model's holdout showed, in the notification itself, because
 * that is where a trader decides. It has no way to place an order.
 */
@Singleton
class SnrOmegaAlertNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatcher: AlertDispatcher,
) {
    fun setup(signal: SnrSignal, card: SnrModelCard?) {
        val side = context.getString(
            if (signal.direction == Direction.BULLISH) R.string.snr_side_buy else R.string.snr_side_sell,
        )
        dispatcher.dispatch(
            FoxAlert(
                // The signal's own id, so a repeated dispatch replaces the notification instead of adding one.
                id = signal.id,
                title = context.getString(R.string.snr_alert_title, side, signal.symbol, signal.timeframe.label),
                body = context.getString(
                    R.string.snr_alert_body,
                    signal.setup.label, price(signal.entry), price(signal.stopLoss), price(signal.takeProfit),
                    signal.evidence, card?.validation?.label.orEmpty(),
                ),
                priority = AlertPriority.MEDIUM,
                symbol = signal.symbol,
                dispatchedTo = listOf(AlertChannel.PUSH),
                timestamp = System.currentTimeMillis(),
            ),
        )
    }

    private fun price(value: Double): String =
        String.format(Locale.US, if (value >= 100.0) "%.2f" else "%.5f", value)
}
