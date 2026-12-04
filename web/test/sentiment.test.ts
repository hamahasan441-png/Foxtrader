import assert from "node:assert/strict";
import test from "node:test";
import { detectChange } from "../src/lib/sentiment/detect.ts";
import { alignCandle, markersFor } from "../src/lib/sentiment/notes.ts";
import { parseOutlookApi, parseOutlookHtml } from "../src/lib/sentiment/parse.ts";
import { sentimentLine } from "../src/lib/sentiment/series.ts";

const ROW = `
<tr symbolId="1">
  <td><a href="https://www.myfxbook.com/community/outlook/EURUSD">EURUSD</a>
    <input value="<table>
      <tr><td>Short</td><td>18%</td><td>3101.61 Lots</td><td>6732</td></tr>
      <tr><td>Long</td><td>81%</td><td>13437.91 Lots</td><td>27199</td></tr>
    </table>">
  </td>
</tr>
<tr symbolId="2">
  <td><a href="https://www.myfxbook.com/community/outlook/GBPUSD">GBPUSD</a>
    <input value="<table>
      <tr><td>Short</td><td>40%</td><td>10 Lots</td><td>4</td></tr>
      <tr><td>Long</td><td>60%</td><td>20 Lots</td><td>6</td></tr>
    </table>">
  </td>
</tr>`;

test("public outlook html keeps only valid instruments", () => {
  const parsed = parseOutlookHtml(ROW);
  assert.equal(parsed.rejected, 0);
  assert.equal(parsed.readings.length, 2);
  assert.equal(parsed.readings[0]!.symbol, "EURUSD");
  assert.equal(parsed.readings[0]!.longPct, 81);
  assert.equal(parsed.readings[0]!.shortVolume, 3101.61);
  assert.equal(parsed.readings[0]!.longPositions, 27199);
});

test("a broken percentage is rejected and does not wipe the valid row", () => {
  const parsed = parseOutlookHtml(`${ROW}<tr symbolId="3"><td><a href="/outlook/USDJPY">USDJPY</a> Short</td><td>150%</td></tr>`);
  assert.equal(parsed.readings.length, 2);
  assert.equal(parsed.rejected, 1);
});

test("api payload uses the documented community outlook fields", () => {
  const parsed = parseOutlookApi({
    error: false,
    symbols: [{ name: "XAUUSD", longPercentage: 62, shortPercentage: 38, longVolume: 10, shortVolume: 4, longPositions: 3, shortPositions: 2 }],
  });
  assert.equal(parsed.readings[0]!.symbol, "XAUUSD");
  assert.equal(parsed.readings[0]!.shortPct, 38);
});

test("unchanged sentiment creates no event and a real change is in percentage points", () => {
  const previous = { symbol: "EURUSD", longPct: 61, shortPct: 39, longVolume: 1, shortVolume: 1, longPositions: 1, shortPositions: 1 };
  const same = { ...previous };
  assert.equal(detectChange(previous, same, Date.UTC(2026, 11, 4, 12, 5)), null);
  const next = { ...previous, longPct: 65, shortPct: 35 };
  const event = detectChange(previous, next, Date.UTC(2026, 11, 4, 12, 5, 20));
  assert.equal(event?.longChange, 4);
  assert.equal(event?.shortChange, -4);
  assert.equal(event?.candleTime, Date.UTC(2026, 11, 4, 12, 5));
  assert.equal(detectChange(previous, next, Date.UTC(2026, 11, 4, 12, 5, 40))?.id, event?.id);
});

test("empty outlook rows are dropped and a two-letter symbol is kept", () => {
  const html = `
    <tr symbolId="9"><td><a href="/outlook/FB">FB</a>
      <td>Short</td><td>0%</td><td>0.00 Lots</td><td>0</td>
      <td>Long</td><td>100%</td><td>0.50 Lots</td><td>1</td>
    </tr>
    <tr symbolId="8"><td><a href="/outlook/EURDKK">EURDKK</a>
      <td>Short</td><td>0%</td><td>0.00 Lots</td><td>0</td>
      <td>Long</td><td>0%</td><td>0.00 Lots</td><td>0</td>
    </tr>`;
  const parsed = parseOutlookHtml(html);
  assert.deepEqual(parsed.readings.map((row) => row.symbol), ["FB"]);
  assert.equal(parsed.rejected, 1);
});

test("events in one candle stay separate and share one chart marker", () => {
  const base = { symbol: "EURUSD", longVolume: null, shortVolume: null, longPositions: null, shortPositions: null };
  const first = detectChange(
    { ...base, longPct: 61, shortPct: 39 },
    { ...base, longPct: 65, shortPct: 35 },
    Date.UTC(2026, 11, 4, 12, 6, 10),
  );
  const second = detectChange(
    { ...base, longPct: 65, shortPct: 35 },
    { ...base, longPct: 66, shortPct: 34 },
    Date.UTC(2026, 11, 4, 12, 9, 10),
  );
  assert.ok(first && second);
  assert.notEqual(first.id, second.id);
  assert.equal(alignCandle(first.candleTime, 300_000), alignCandle(second.candleTime, 300_000));
  const markers = markersFor([first, second], 300_000);
  assert.equal(markers.length, 1);
  assert.equal(markers[0]!.eventIds.length, 2);
  assert.equal(markers[0]!.tone, "up");
  assert.match(markers[0]!.text, /L\+4/);
  assert.match(markers[0]!.text, /L\+1/);
});

test("the sentiment line holds a real reading and does not rewrite a closed candle", () => {
  const bar = 60_000;
  const open = Date.UTC(2026, 11, 4, 12, 0, 0);
  const candles = [0, 1, 2, 3].map((index) => ({ time: open + index * bar }));
  const first = sentimentLine(candles, [{ collectedAt: open + bar + 5_000, longPct: 81 }], bar);
  assert.deepEqual(first.map((point) => point.value), [81, 81, 81]);
  assert.equal(first[0]!.time, candles[1]!.time);
  const next = sentimentLine(
    candles,
    [
      { collectedAt: open + bar + 5_000, longPct: 81 },
      { collectedAt: open + 3 * bar + 5_000, longPct: 85 },
    ],
    bar,
  );
  assert.equal(next[0]!.value, 81);
  assert.equal(next[1]!.value, 81);
  assert.equal(next[2]!.value, 85);
  assert.equal(sentimentLine(candles, [{ collectedAt: open, longPct: 150 }], bar).length, 0);
});

