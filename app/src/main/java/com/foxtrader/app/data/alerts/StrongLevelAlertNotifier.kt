package com.foxtrader.app.data.alerts

import com.foxtrader.app.domain.model.AlertChannel
import com.foxtrader.app.domain.model.AlertPriority
import com.foxtrader.app.domain.model.FoxAlert
import com.foxtrader.app.domain.usecase.stronglevel.ExitReason
import com.foxtrader.app.domain.usecase.stronglevel.PrepareCandidate
import com.foxtrader.app.domain.usecase.stronglevel.SignalSide
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelNotifier
import com.foxtrader.app.domain.usecase.stronglevel.StrongLevelSignal
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps Strong Level alerts onto the app's existing alert pipeline
 * ([AlertDispatcher] channels and the notification permission flow).
 * It only displays alerts; it contains no order-execution path.
 */
@Singleton
class StrongLevelAlertNotifier
    @Inject
    constructor(
        private val dispatcher: AlertDispatcher,
    ) : StrongLevelNotifier {
        override fun prepare(symbol: String, candidate: PrepareCandidate) {
            val side = if (candidate.side == SignalSide.BUY) "BUY" else "SELL"
            dispatch(
                title = "Strong level prepare · $symbol",
                body = "$side setup forming near ${fmt(candidate.level.price)} " +
                    "(${candidate.level.source.label} ${candidate.level.kind.name.lowercase()}). " +
                    "Distance ${fmt(candidate.distanceAtr)} ATR. Not confirmed yet.",
                priority = AlertPriority.MEDIUM,
                symbol = symbol,
            )
        }

        override fun signal(signal: StrongLevelSignal) {
            val dir = if (signal.side == SignalSide.BUY) "BUY" else "SELL"
            val late = if (signal.late) " (late catch-up)" else ""
            dispatch(
                title = "Strong level $dir · ${signal.symbol}$late",
                body = "Entry ${fmt(signal.entry)} · SL ${fmt(signal.sl)} · TP ${fmt(signal.tp)} · " +
                    "R:R 3 · ${signal.source.label} level ${fmt(signal.level)} · ATR ${fmt(signal.atr)}",
                priority = AlertPriority.HIGH,
                symbol = signal.symbol,
            )
        }

        override fun closed(signal: StrongLevelSignal) {
            val reason = when (signal.exitReason) {
                ExitReason.SL -> "Stop loss"
                ExitReason.TP -> "Take profit"
                ExitReason.TIME -> "Time exit"
                null -> "Closed"
            }
            val r = signal.rGross?.let { String.format(Locale.US, "%+.2fR", it) } ?: ""
            dispatch(
                title = "Strong level closed · ${signal.symbol} $reason",
                body = "${signal.side.name} from ${fmt(signal.entry)} closed at " +
                    "${signal.exitPrice?.let { fmt(it) } ?: "-"} · $r",
                priority = AlertPriority.MEDIUM,
                symbol = signal.symbol,
            )
        }

        private fun dispatch(title: String, body: String, priority: AlertPriority, symbol: String) {
            dispatcher.dispatch(
                FoxAlert(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    body = body,
                    priority = priority,
                    symbol = symbol,
                    dispatchedTo = listOf(AlertChannel.PUSH),
                    timestamp = System.currentTimeMillis(),
                )
            )
        }

        private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    }
