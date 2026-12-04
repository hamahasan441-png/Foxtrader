export type OutlookReading = {
  collectedAt: number;
  longPct: number;
};

/**
 * Step the real Community Outlook long percentage onto candle opens.
 * A candle only sees a reading collected at or before that candle closes.
 * Candles before the first real reading stay empty. Nothing is interpolated
 * from price, and a later reading does not change an earlier candle.
 */
export function sentimentLine(
  candles: readonly { time: number }[],
  points: readonly OutlookReading[],
  barMs: number,
): { time: number; value: number }[] {
  if (!(barMs > 0)) return [];
  const readings = points
    .filter(
      (point) =>
        Number.isFinite(point.collectedAt) &&
        Number.isFinite(point.longPct) &&
        point.longPct >= 0 &&
        point.longPct <= 100,
    )
    .map((point) => ({ t: point.collectedAt, v: point.longPct }))
    .sort((a, b) => a.t - b.t || a.v - b.v);
  if (readings.length === 0) return [];
  const line: { time: number; value: number }[] = [];
  let cursor = 0;
  let held: number | null = null;
  for (const candle of candles) {
    if (!Number.isFinite(candle.time)) continue;
    const close = candle.time + barMs;
    while (cursor < readings.length && readings[cursor]!.t <= close) {
      held = readings[cursor]!.v;
      cursor += 1;
    }
    if (held == null) continue;
    const time = candle.time;
    const last = line[line.length - 1];
    if (last && last.time === time) {
      last.value = held;
      continue;
    }
    if (last && time < last.time) continue;
    line.push({ time, value: held });
  }
  return line;
}
