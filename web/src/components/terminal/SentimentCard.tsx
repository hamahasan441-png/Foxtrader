import { useState } from "react";
import { enableBrowser, loadPrefs, savePrefs, signed, useSentiment } from "@/lib/sentiment/client";

export function SentimentCard({ symbol }: { symbol: string }) {
  const { board, error, alerts, dismiss } = useSentiment();
  const [prefs, setPrefs] = useState(loadPrefs);
  const [open, setOpen] = useState<string | null>(null);
  const row = board?.rows.find((item) => item.symbol === symbol) ?? null;
  const events = (board?.events ?? []).filter((event) => event.symbol === symbol).slice(0, 8);
  const selected = board?.events.find((event) => event.id === open) ?? null;
  const status = board?.status.status ?? "idle";
  const muted = prefs.muted.includes(symbol);

  function write(next: typeof prefs) {
    setPrefs(next);
    savePrefs(next);
  }

  return (
    <div className="border-b border-line-soft py-3 text-sm">
      <p className="text-fg">
        Myfxbook
        <span className={status === "live" ? "text-bull" : status === "idle" ? "text-muted" : "text-bear"}>
          {" "}
          · {status === "live" ? "live" : status === "stale" ? "stale" : status === "error" ? "error" : "waiting"}
        </span>
      </p>
      <p className="mt-1 text-xs text-muted">{error ?? board?.status.message ?? "Reading Community Outlook…"}</p>
      {row ? (
        <p className="mt-2 font-mono tabular-nums">
          <span className="text-bull">{row.longPct}% long</span>
          <span className="text-muted"> · </span>
          <span className="text-bear">{row.shortPct}% short</span>
        </p>
      ) : (
        <p className="mt-2 text-xs text-muted">No validated Outlook row for {symbol} yet.</p>
      )}
      <div className="mt-2 flex flex-wrap gap-2 text-xs">
        <button
          type="button"
          className="h-9 rounded border border-line px-2"
          onClick={() => write({ ...prefs, sound: !prefs.sound })}
        >
          Sound {prefs.sound ? "on" : "off"}
        </button>
        <button
          type="button"
          className="h-9 rounded border border-line px-2"
          onClick={() => {
            void enableBrowser(!prefs.browser).then(() => setPrefs(loadPrefs()));
          }}
        >
          Browser {prefs.browser ? "on" : "off"}
        </button>
        <button
          type="button"
          className="h-9 rounded border border-line px-2"
          onClick={() =>
            write({
              ...prefs,
              muted: muted ? prefs.muted.filter((item) => item !== symbol) : [...prefs.muted, symbol],
            })
          }
        >
          {muted ? "Muted" : "Alerts on"}
        </button>
      </div>
      <ul className="mt-2 flex flex-col gap-1">
        {events.map((event) => (
          <li key={event.id}>
            <button type="button" className="w-full text-left font-mono text-xs" onClick={() => setOpen(event.id)}>
              <span className={event.longChange >= 0 ? "text-bull" : "text-bear"}>L {signed(event.longChange)}</span>
              <span className="text-muted"> </span>
              <span className={event.shortChange >= 0 ? "text-bear" : "text-bull"}>S {signed(event.shortChange)}</span>
            </button>
          </li>
        ))}
        {!events.length && <li className="text-xs text-muted">No percentage change stored yet. The next scan compares against this snapshot.</li>}
      </ul>
      {selected && (
        <div className="mt-2 border-t border-line-soft pt-2 text-xs">
          <p className="font-medium">{selected.symbol} · sentiment change</p>
          <p className="font-mono">
            Long {selected.previousLong}% → {selected.currentLong}% ({signed(selected.longChange)} pp)
          </p>
          <p className="font-mono">
            Short {selected.previousShort}% → {selected.currentShort}% ({signed(selected.shortChange)} pp)
          </p>
          <p className="text-muted">Detected {selected.detectedAt.replace("T", " ").slice(0, 19)} UTC</p>
          <p className="text-muted">Source time was not provided. Marker time is the detection minute, not a made-up print.</p>
          <p className="text-muted">Source: Myfxbook Community Outlook</p>
        </div>
      )}
      {alerts.length > 0 && (
        <div className="mt-2 flex flex-col gap-1">
          {alerts.slice(0, 3).map((event) => (
            <button key={event.id} type="button" className="text-left text-xs text-fg" onClick={() => dismiss(event.id)}>
              {event.symbol} L {signed(event.longChange)} / S {signed(event.shortChange)} · dismiss
            </button>
          ))}
        </div>
      )}
    </div>
  );
}
