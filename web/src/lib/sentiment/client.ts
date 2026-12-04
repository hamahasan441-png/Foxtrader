import { useEffect, useState } from "react";
import type { SentimentBoard, SentimentChange } from "./board.ts";

type Listener = () => void;

const listeners = new Set<Listener>();
let board: SentimentBoard | null = null;
let error: string | null = null;
let alerts: SentimentChange[] = [];
let started = false;
let seenReady = false;
const seen = new Set<string>();

const PREFS_KEY = "fox-sentiment-prefs";
const SEEN_KEY = "fox-sentiment-seen";

export type SentimentPrefs = { sound: boolean; browser: boolean; muted: string[] };

export function loadPrefs(): SentimentPrefs {
  try {
    const raw = localStorage.getItem(PREFS_KEY);
    if (!raw) return { sound: false, browser: false, muted: [] };
    const parsed = JSON.parse(raw) as Partial<SentimentPrefs>;
    return {
      sound: Boolean(parsed.sound),
      browser: Boolean(parsed.browser),
      muted: Array.isArray(parsed.muted) ? parsed.muted.filter((item) => typeof item === "string") : [],
    };
  } catch {
    return { sound: false, browser: false, muted: [] };
  }
}

export function savePrefs(prefs: SentimentPrefs) {
  localStorage.setItem(PREFS_KEY, JSON.stringify(prefs));
}

function emit() {
  for (const listener of listeners) listener();
}

async function pull() {
  try {
    const response = await fetch("/api/sentiment");
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const next = (await response.json()) as SentimentBoard;
    if (!next?.status || !Array.isArray(next.rows) || !Array.isArray(next.events)) throw new Error("Bad sentiment payload");
    if (!Array.isArray(next.points)) next.points = [];
    board = next;
    error = null;
    const prefs = loadPrefs();
    if (seenReady) {
      const fresh = next.events.filter((event) => !seen.has(event.id) && !prefs.muted.includes(event.symbol));
      if (fresh.length) {
        alerts = [...fresh, ...alerts].slice(0, 8);
        if (prefs.sound) beep();
        if (prefs.browser) fresh.forEach(notify);
      }
    }
    for (const event of next.events) seen.add(event.id);
    seenReady = true;
    localStorage.setItem(SEEN_KEY, JSON.stringify([...seen].slice(-300)));
  } catch {
    error = "Sentiment feed did not respond";
  }
  emit();
}

function ensure() {
  if (started || typeof window === "undefined") return;
  started = true;
  try {
    const raw = localStorage.getItem(SEEN_KEY);
    if (raw != null) {
      seenReady = true;
      const ids = JSON.parse(raw) as unknown;
      if (Array.isArray(ids)) for (const id of ids) if (typeof id === "string") seen.add(id);
    }
  } catch {
    seenReady = true;
  }
  void pull();
  window.setInterval(() => void pull(), 20_000);
}

export function useSentiment() {
  const [tick, setTick] = useState(0);
  useEffect(() => {
    ensure();
    const listener = () => setTick((value) => value + 1);
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
    };
  }, []);
  return { board, error, alerts, dismiss, tick };
}

export function dismiss(id: string) {
  alerts = alerts.filter((event) => event.id !== id);
  emit();
}

export async function enableBrowser(on: boolean) {
  const prefs = loadPrefs();
  if (!on) {
    savePrefs({ ...prefs, browser: false });
    return;
  }
  if (typeof Notification === "undefined") return;
  const permission = Notification.permission === "granted" ? "granted" : await Notification.requestPermission();
  savePrefs({ ...prefs, browser: permission === "granted" });
}

function notify(event: SentimentChange) {
  if (typeof Notification === "undefined" || Notification.permission !== "granted") return;
  new Notification(`${event.symbol} sentiment`, {
    body: `Long ${signed(event.longChange)} pp · Short ${signed(event.shortChange)} pp`,
  });
}

function beep() {
  const context = new AudioContext();
  const tone = context.createOscillator();
  const gain = context.createGain();
  tone.frequency.value = 660;
  gain.gain.value = 0.04;
  tone.connect(gain);
  gain.connect(context.destination);
  tone.start();
  tone.stop(context.currentTime + 0.12);
}

export function signed(n: number) {
  return `${n > 0 ? "+" : ""}${n}`;
}
