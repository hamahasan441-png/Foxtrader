# Foxtrader Desk

Browser terminal for the same markets the Android app trades: FX, metals, and indices.

Candles come from the Dukascopy BID archive (`.bi5`) plus the live minute feed on `jetta.dukascopy.com`, so the chart includes the bar that is still forming. The hostname `datafeed.dukascopy.com` often answers 503; history is read from the archive address that still serves the files. **Asia Sweep Reclaim** reads closed candles only: the 00:00–07:00 UTC Asia range, then a London/New York wick through that range that closes back inside. A confirmed marker does not move. Meridian structure stays on the chart beside it. The blotter is a sample, not live fills.

```bash
cd web
npm install
npm run dev
```

Open the desk and wait for **Dukascopy connected**. Today's bar appears only after Dukascopy publishes that day's file.

Production build: `npm run build`. Output is `web/dist`. A static host still needs something serving `GET /api/market?symbol=EURUSD&timeframe=H1` with the same loader in `server/dukascopy.server.ts`, and `GET /api/sentiment` from `server/sentiment.server.ts`.

## Myfxbook Smart Sentiment

The desk polls Myfxbook Community Outlook every 5 minutes and stores snapshots in `web/data/sentiment.json` (not committed). The long/short bar sits directly under the price, above the candles. The default source is the public outlook widget, one request for every instrument. The official API allows 100 free requests per 24 hours, so a 5-minute schedule is not sent there unless `MYFXBOOK_SESSION` is set and the day's count is still under the limit. Set `MYFXBOOK_PAID=1` only when that session's paid allowance (2,880/day) applies. A failed or challenge page does not replace stored rows and is shown as stale, not live. Sentiment is not trading advice. Chart markers use the detection minute mapped onto the desk's existing M1, M5, M15, H1, H4, and D1 candles. Myfxbook does not send a source timestamp, so none is invented. There is no M30 candle feed on this desk.
