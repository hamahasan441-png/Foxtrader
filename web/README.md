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

The production collector lives in the FastAPI service (`GET /api/v1/sentiment`), stored in SQLite (`FOX_SENTIMENT_DB` or the main database). It runs every five minutes inside the API process when `FOX_SENTIMENT_COLLECT=1` (the default). Set `FOX_BACKEND_URL` for the desk, for example `http://127.0.0.1:8000`, and the dev server proxies `/api/sentiment` to that API instead of collecting on its own. Without that variable the desk still collects during local development. The long/short bar sits directly under the price. The Myfxbook indicator is the chart pane under the candles: it plots the stored long percentage and holds that value until the next real reading. Candles from before the first reading stay empty. It does not use price to invent a percentage. The default source is the public outlook widget, one request for every instrument. The official API allows 100 free requests per 24 hours, so a 5-minute schedule is not sent there unless `MYFXBOOK_SESSION` is set and the day's count is still under the limit. Set `MYFXBOOK_PAID=1` only when that session's paid allowance (2,880/day) applies. A failed or challenge page does not replace stored rows and is shown as stale, not live. Sentiment is not trading advice. Chart markers use the detection minute mapped onto the desk's existing M1, M5, M15, H1, H4, and D1 candles. Myfxbook does not send a source timestamp, so none is invented. There is no M30 candle feed on this desk.
