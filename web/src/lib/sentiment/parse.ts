export type Reading = {
  symbol: string;
  longPct: number;
  shortPct: number;
  longVolume: number | null;
  shortVolume: number | null;
  longPositions: number | null;
  shortPositions: number | null;
};

const SYMBOL = /^[A-Z0-9.]{2,16}$/;

export function parseOutlookHtml(html: string): { readings: Reading[]; rejected: number } {
  const readings: Reading[] = [];
  let rejected = 0;
  const chunks = html.split(/symbolId="/);
  for (const chunk of chunks.slice(1)) {
    const symbol = chunk.match(/\/outlook\/([A-Z0-9.]+)/)?.[1];
    const short = side(chunk, "Short");
    const long = side(chunk, "Long");
    const reading = symbol && short && long ? build(symbol, long, short) : null;
    if (reading) readings.push(reading);
    else rejected += 1;
  }
  return { readings: dedupe(readings), rejected };
}

export function parseOutlookApi(payload: unknown): { readings: Reading[]; rejected: number } {
  const body = payload && typeof payload === "object" ? (payload as Record<string, unknown>) : {};
  const list = Array.isArray(body.symbols)
    ? body.symbols
    : Array.isArray(body.outlook)
      ? body.outlook
      : [];
  const readings: Reading[] = [];
  let rejected = 0;
  for (const row of list) {
    if (!row || typeof row !== "object") {
      rejected += 1;
      continue;
    }
    const item = row as Record<string, unknown>;
    const symbol = String(item.name ?? "")
      .replace(/[^A-Za-z0-9.]/g, "")
      .toUpperCase();
    const reading = build(symbol, {
      pct: num(item.longPercentage),
      volume: num(item.longVolume),
      positions: num(item.longPositions),
    }, {
      pct: num(item.shortPercentage),
      volume: num(item.shortVolume),
      positions: num(item.shortPositions),
    });
    if (reading) readings.push(reading);
    else rejected += 1;
  }
  return { readings: dedupe(readings), rejected };
}

function side(chunk: string, name: string) {
  const match = chunk.match(
    new RegExp(
      `${name}<\\/td>\\s*<td>(\\d{1,3}(?:\\.\\d+)?)%<\\/td>\\s*<td>([\\d,]+(?:\\.\\d+)?) Lots<\\/td>\\s*<td>([\\d,]+)<\\/td>`,
    ),
  );
  if (!match) return null;
  return {
    pct: Number(match[1]),
    volume: Number(match[2].replace(/,/g, "")),
    positions: Number(match[3].replace(/,/g, "")),
  };
}

function build(
  symbol: string,
  long: { pct: number | null; volume: number | null; positions: number | null },
  short: { pct: number | null; volume: number | null; positions: number | null },
): Reading | null {
  if (!SYMBOL.test(symbol) || long.pct == null || short.pct == null) return null;
  if (long.pct < 0 || short.pct < 0 || long.pct > 100 || short.pct > 100) return null;
  if (Math.abs(long.pct + short.pct - 100) > 2) return null;
  return {
    symbol,
    longPct: long.pct,
    shortPct: short.pct,
    longVolume: finite(long.volume),
    shortVolume: finite(short.volume),
    longPositions: whole(long.positions),
    shortPositions: whole(short.positions),
  };
}

function dedupe(readings: Reading[]) {
  const bySymbol = new Map<string, Reading>();
  for (const reading of readings) bySymbol.set(reading.symbol, reading);
  return [...bySymbol.values()];
}

function num(value: unknown) {
  const n = typeof value === "number" ? value : typeof value === "string" ? Number(value) : NaN;
  return Number.isFinite(n) ? n : null;
}

function finite(value: number | null) {
  return value != null && Number.isFinite(value) && value >= 0 ? value : null;
}

function whole(value: number | null) {
  return value != null && Number.isInteger(value) && value >= 0 ? value : null;
}
