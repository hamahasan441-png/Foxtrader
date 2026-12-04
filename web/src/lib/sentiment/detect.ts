import type { Reading } from "./parse.ts";

export type SentimentEvent = {
  id: string;
  symbol: string;
  previousLong: number;
  currentLong: number;
  previousShort: number;
  currentShort: number;
  longChange: number;
  shortChange: number;
  detectedAt: number;
  candleTime: number;
};

export function detectChange(previous: Reading, current: Reading, detectedAt: number): SentimentEvent | null {
  if (previous.symbol !== current.symbol) return null;
  const longChange = round(current.longPct - previous.longPct);
  const shortChange = round(current.shortPct - previous.shortPct);
  if (longChange === 0 && shortChange === 0) return null;
  const candleTime = Math.floor(detectedAt / 60_000) * 60_000;
  return {
    id: `${current.symbol}:${previous.longPct}:${previous.shortPct}:${current.longPct}:${current.shortPct}:${candleTime}`,
    symbol: current.symbol,
    previousLong: previous.longPct,
    currentLong: current.longPct,
    previousShort: previous.shortPct,
    currentShort: current.shortPct,
    longChange,
    shortChange,
    detectedAt,
    candleTime,
  };
}

export function fingerprint(reading: Reading) {
  return [
    reading.longPct,
    reading.shortPct,
    reading.longVolume ?? "",
    reading.shortVolume ?? "",
    reading.longPositions ?? "",
    reading.shortPositions ?? "",
  ].join("|");
}

function round(n: number) {
  return Math.round(n * 10) / 10;
}
