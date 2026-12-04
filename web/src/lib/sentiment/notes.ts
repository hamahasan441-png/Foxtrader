import type { SentimentEvent } from "./detect.ts";

export type SentimentMarker = {
  id: string;
  t: number;
  text: string;
  tone: "up" | "down";
  eventIds: string[];
};

export function markerTone(longChange: number, shortChange: number): "up" | "down" {
  const bullish = longChange - shortChange;
  if (bullish > 0) return "up";
  if (bullish < 0) return "down";
  return longChange >= 0 ? "up" : "down";
}

export function alignCandle(time: number, tfMs: number) {
  if (!Number.isFinite(time) || !(tfMs > 0)) return time;
  return Math.floor(time / tfMs) * tfMs;
}

export function markersFor(events: SentimentEvent[], tfMs: number): SentimentMarker[] {
  const groups = new Map<number, SentimentEvent[]>();
  for (const event of events) {
    const t = alignCandle(event.candleTime, tfMs);
    const list = groups.get(t) ?? [];
    list.push(event);
    groups.set(t, list);
  }
  return [...groups.entries()]
    .sort((a, b) => a[0] - b[0])
    .map(([t, list]) => {
      const ordered = [...list].sort((a, b) => a.detectedAt - b.detectedAt);
      const text = ordered.map(label).join(" · ");
      return {
        id: `${ordered[0]!.symbol}:${t}`,
        t,
        text: text.length > 48 ? `${ordered.length}` : text,
        tone: markerTone(
          ordered.reduce((sum, event) => sum + event.longChange, 0),
          ordered.reduce((sum, event) => sum + event.shortChange, 0),
        ),
        eventIds: ordered.map((event) => event.id),
      };
    });
}

function label(event: SentimentEvent) {
  const parts: string[] = [];
  if (event.longChange !== 0) parts.push(`L${signed(event.longChange)}`);
  if (event.shortChange !== 0) parts.push(`S${signed(event.shortChange)}`);
  return parts.join(" ") || "0";
}

function signed(n: number) {
  return `${n > 0 ? "+" : ""}${n}`;
}
