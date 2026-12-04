import { mkdir, readFile, rename, writeFile } from "node:fs/promises";
import path from "node:path";
import { detectChange, fingerprint, type SentimentEvent } from "../src/lib/sentiment/detect.ts";
import { parseOutlookApi, parseOutlookHtml, type Reading } from "../src/lib/sentiment/parse.ts";
import type { SentimentBoard, SentimentChange, SentimentPoint, SentimentRow, SentimentStatus } from "../src/lib/sentiment/board.ts";

const WIDGET = "https://widgets.myfxbook.com/widgets/outlook.html?type=0";
const API = "https://www.myfxbook.com/api/get-community-outlook.json";
const INTERVAL_MS = 300_000;
const FREE_API_LIMIT = 100;
const PAID_API_LIMIT = 2_880;
const FILE = path.resolve(import.meta.dirname, "../data/sentiment.json");

type Snapshot = Reading & { collectedAt: string; fingerprint: string };

type Store = {
  snapshots: Snapshot[];
  events: SentimentChange[];
  status: SentimentStatus;
  log: string[];
  apiDay: string;
  apiCount: number;
};

const empty = (): Store => ({
  snapshots: [],
  events: [],
  status: {
    status: "idle",
    message: "No scan yet",
    lastSuccessAt: null,
    lastAttemptAt: null,
    symbolCount: 0,
    source: "",
    ageSec: null,
  },
  log: [],
  apiDay: "",
  apiCount: 0,
});

let store = empty();
let loaded: Promise<void> | null = null;
let timer: ReturnType<typeof setInterval> | undefined;
let boot: Promise<SentimentStatus> | null = null;
let running = false;

function note(line: string) {
  store.log.push(`${new Date().toISOString()} ${line}`);
  if (store.log.length > 40) store.log.splice(0, store.log.length - 40);
}

async function loadStore() {
  loaded ??= (async () => {
    try {
      const parsed = JSON.parse(await readFile(FILE, "utf8")) as Store;
      if (parsed && Array.isArray(parsed.snapshots) && Array.isArray(parsed.events) && parsed.status) {
        store = { ...empty(), ...parsed, snapshots: parsed.snapshots, events: parsed.events };
      }
    } catch {
      /* first run, or a file the process cannot read — do not invent rows */
    }
  })();
  await loaded;
}

async function saveStore() {
  await mkdir(path.dirname(FILE), { recursive: true });
  const tmp = `${FILE}.tmp`;
  await writeFile(tmp, JSON.stringify(store));
  await rename(tmp, FILE);
}

export async function readBoard(): Promise<SentimentBoard> {
  await loadStore();
  await ensureCollector();
  return publicBoard();
}

async function ensureCollector() {
  if (!boot) {
    boot = scan("startup").catch((error) => failStatus(error));
    timer = setInterval(() => void scan("interval"), INTERVAL_MS);
  }
  await boot;
}

async function scan(reason: string): Promise<SentimentStatus> {
  if (running) return publicBoard().status;
  running = true;
  const started = new Date();
  try {
    const loadedReadings = await loadReadings();
    const stored = apply(loadedReadings.readings, started);
    store.status = {
      status: "live",
      message: `${loadedReadings.readings.length} instruments updated. ${stored} changes.`,
      lastSuccessAt: started.toISOString(),
      lastAttemptAt: started.toISOString(),
      symbolCount: loadedReadings.readings.length,
      source: loadedReadings.source,
      ageSec: 0,
    };
    note(`${reason}: ${loadedReadings.source} ${loadedReadings.readings.length} symbols, ${stored} changes`);
    await saveStore();
    return publicBoard().status;
  } catch (error) {
    const message = error instanceof Error ? error.message : "Scan failed";
    store.status = {
      ...store.status,
      status: store.status.lastSuccessAt ? "stale" : "error",
      message,
      lastAttemptAt: started.toISOString(),
      ageSec: ageOf(store.status.lastSuccessAt),
    };
    note(`${reason}: ${message}`);
    try {
      await saveStore();
    } catch {
      /* keep the last good memory if the disk write fails */
    }
    return publicBoard().status;
  } finally {
    running = false;
  }
}

async function loadReadings(): Promise<{ readings: Reading[]; source: string }> {
  const session = process.env.MYFXBOOK_SESSION?.trim();
  if (session) {
    const limit = process.env.MYFXBOOK_PAID === "1" ? PAID_API_LIMIT : FREE_API_LIMIT;
    const day = new Date().toISOString().slice(0, 10);
    const used = store.apiDay === day ? store.apiCount : 0;
    if (used + 1 <= limit) {
      store.apiDay = day;
      store.apiCount = used + 1;
      const api = await fetchJson(`${API}?session=${encodeURIComponent(session)}`);
      if (api && api.error !== true && api.error !== "true") {
        const parsed = parseOutlookApi(api);
        if (parsed.readings.length > 0) return { readings: parsed.readings, source: "Myfxbook API" };
        note(`api parser rejected ${parsed.rejected}`);
      } else note(`api: ${String(api?.message ?? "no body")}`);
    } else note(`api quota ${used}/${limit}; using the public outlook widget`);
  }
  const html = await fetchText(WIDGET);
  if (!html || html.includes("Just a moment")) {
    throw new Error("Myfxbook returned a protected page. Stored history was kept and is not shown as live.");
  }
  const parsed = parseOutlookHtml(html);
  if (parsed.readings.length < 10) {
    throw new Error(`Outlook parse failed (${parsed.readings.length} instruments). Stored history was not replaced.`);
  }
  return { readings: parsed.readings, source: "Myfxbook Community Outlook" };
}

function apply(readings: Reading[], collectedAt: Date) {
  const previous = new Map<string, Snapshot>();
  for (const row of store.snapshots) previous.set(row.symbol, row);
  let changes = 0;
  for (const reading of readings) {
    const print = fingerprint(reading);
    const prior = previous.get(reading.symbol);
    if (prior?.fingerprint === print) continue;
    const snapshot: Snapshot = { ...reading, collectedAt: collectedAt.toISOString(), fingerprint: print };
    store.snapshots.push(snapshot);
    previous.set(reading.symbol, snapshot);
    if (!prior) continue;
    const event = detectChange(prior, reading, collectedAt.getTime());
    if (!event || store.events.some((row) => row.id === event.id)) continue;
    store.events.push(toChange(event));
    changes += 1;
  }
  if (store.snapshots.length > 4_000) store.snapshots.splice(0, store.snapshots.length - 4_000);
  if (store.events.length > 1_000) store.events.splice(0, store.events.length - 1_000);
  return changes;
}

function toChange(event: SentimentEvent): SentimentChange {
  return {
    id: event.id,
    symbol: event.symbol,
    previousLong: event.previousLong,
    currentLong: event.currentLong,
    previousShort: event.previousShort,
    currentShort: event.currentShort,
    longChange: event.longChange,
    shortChange: event.shortChange,
    detectedAt: new Date(event.detectedAt).toISOString(),
    candleTime: new Date(event.candleTime).toISOString(),
    observedAt: null,
    timeframe: "M1",
  };
}

function publicBoard(): SentimentBoard {
  const latest = new Map<string, Snapshot>();
  for (const row of store.snapshots) latest.set(row.symbol, row);
  const rows: SentimentRow[] = [...latest.values()]
    .map((row) => ({
      symbol: row.symbol,
      longPct: row.longPct,
      shortPct: row.shortPct,
      longVolume: row.longVolume,
      shortVolume: row.shortVolume,
      longPositions: row.longPositions,
      shortPositions: row.shortPositions,
      collectedAt: row.collectedAt,
    }))
    .sort((a, b) => a.symbol.localeCompare(b.symbol));
  const status = { ...store.status, ageSec: ageOf(store.status.lastSuccessAt) };
  if (status.status === "live" && status.ageSec != null && status.ageSec > INTERVAL_MS / 1000 + 90) status.status = "stale";
  return {
    status,
    rows,
    events: [...store.events].reverse().slice(0, 200),
    points: outlookPoints(),
    log: store.log.slice(-12),
  };
}

function outlookPoints(): SentimentPoint[] {
  const grouped = new Map<string, Snapshot[]>();
  for (const row of store.snapshots) {
    const list = grouped.get(row.symbol) ?? [];
    list.push(row);
    grouped.set(row.symbol, list);
  }
  const points: SentimentPoint[] = [];
  for (const list of grouped.values()) {
    for (const row of list.slice(-96)) {
      points.push({
        symbol: row.symbol,
        longPct: row.longPct,
        shortPct: row.shortPct,
        collectedAt: row.collectedAt,
      });
    }
  }
  return points;
}

function ageOf(iso: string | null) {
  if (!iso) return null;
  const time = Date.parse(iso);
  if (!Number.isFinite(time)) return null;
  return Math.max(0, Math.round((Date.now() - time) / 1000));
}

function failStatus(error: unknown): SentimentStatus {
  return {
    status: "error",
    message: error instanceof Error ? error.message : "Scan failed",
    lastSuccessAt: store.status.lastSuccessAt,
    lastAttemptAt: new Date().toISOString(),
    symbolCount: store.status.symbolCount,
    source: store.status.source,
    ageSec: ageOf(store.status.lastSuccessAt),
  };
}

async function fetchText(url: string) {
  let last = "unavailable";
  for (let attempt = 0; attempt < 3; attempt += 1) {
    try {
      const response = await fetch(url, {
        headers: { accept: "text/html,application/json", "user-agent": "FoxTrader/1.0" },
        signal: AbortSignal.timeout(12_000),
      });
      if (response.ok) return await response.text();
      last = `HTTP ${response.status}`;
    } catch (error) {
      last = error instanceof Error ? error.message : last;
    }
    await new Promise((resolve) => setTimeout(resolve, 400 * 2 ** attempt + Math.floor(Math.random() * 200)));
  }
  note(last);
  return null;
}

async function fetchJson(url: string) {
  const text = await fetchText(url);
  if (!text) return null;
  try {
    return JSON.parse(text) as { error?: boolean | string; message?: string };
  } catch {
    return null;
  }
}
