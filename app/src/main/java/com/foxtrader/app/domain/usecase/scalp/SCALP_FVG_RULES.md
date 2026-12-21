# Scalp FVG: rules and evidence

Engine: `ScalpFvgEngine`, strategy type `SCALP_FVG`. The same code runs the live chart, the Strategy Tester and backtests.

## Entry rules
1. **Trend.** Build H1 bars from the chart candles and use only H1 bars that have closed. The trend is up when close > EMA50 > EMA200, and down for the mirror. With no clear trend there is no trade. The trend needs 200 closed H1 bars first.
2. **Session.** The gap must form between 07:00 and 17:00 UTC (London and New York).
3. **Displacement gap.** Bar k-1 has a body of at least 1.5 × ATR(14). It leaves a three-bar fair-value gap in the trend direction:
   - bullish: `low[k] > high[k-2]`;
   - bearish: `high[k] < low[k-2]`.
4. **Order.** Place a limit at the near edge of the gap: `low[k]` for a buy, `high[k]` for a sell.
5. **Stop.** Beyond the origin bar: `low[k-2] − 0.1 ATR` for a buy, or `high[k-2] + 0.1 ATR` for a sell.
   - Skip the setup if the stop is below 0.25% of price (the fee floor) or below 0.3 ATR.
6. **Target.** 2 × risk.
7. **Expiry.** The first touch within 12 bars fills the order. A later touch does not count.

The signal appears on the fill bar, with the gap edge as its entry. If that bar also reaches the stop, the signal is still emitted, so a backtest counts the loss.

## Evidence
- **Data:** Binance 5m candles, Dec 2025 – Dec 2026, for BTC, ETH, SOL, XRP, BNB, DOGE, EURUSDT and PAXGUSDT. M15 bars are built from them.
- **Method:** parameters were chosen on the first 8 months, then checked on the last 4.
- **Simulation:** one trade at a time per symbol. If the stop and the target fall in the same bar, the stop counts first. Trades still open after 8 hours close at market.

| Setting | Trades | R per trade | Wins | Symbols positive |
|---|---|---|---|---|
| M15, fee 0.02% per side | 1007 | +0.110 | 43% | 6/8 |
| M15, fee 0.05% per side | 1007 | +0.015 | 41% | 3/8 |
| M15, no fee | 1007 | +0.173 | 43% | 7/8 |
| M5, fee 0.02% per side | 1652 | +0.012 | 38% | 5/8 |
| M15 without the H1 trend | 2384 | −0.002 | 39% | 4/8 |
| M15 without the session filter | 1846 | +0.011 | 41% | 4/8 |

- **Kotlin parity:** this engine replayed over the same M15 data gave 988 trades at +0.097R per trade.
- **Robustness:** the result holds when the settings move a little (displacement 1.25–1.5, expiry 6–24 bars, target 2–3R, minimum stop 0.15–0.4%).
- **Forex and gold: no edge.** HistData 1m data (Jan 2022 – Mar 2025) for XAUUSD, EURUSD, GBPUSD and USDJPY was tested with 0.005% cost per side. The first two years were in-sample, the last year out-of-sample.

| Setting | Trades (in / out) | R per trade (in / out) |
|---|---|---|
| M15, same rules, no minimum stop | 959 / 499 | −0.030 / −0.020 |
| M15, cost 0.01% per side | 959 / 499 | −0.092 / −0.098 |
| M5, same rules | 1846 / 955 | −0.086 / −0.181 |

  Only USDJPY was positive. Treat Scalp FVG as a crypto strategy.
- **Limits:**
  - The edge needs low costs: limit entries and a maker-fee or tight-spread account.
  - On M5, fees take almost all of it.
  - One year of data is not a guarantee. Re-test before trading real money.
