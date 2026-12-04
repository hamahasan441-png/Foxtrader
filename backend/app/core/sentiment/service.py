"""One Community Outlook scan for every instrument. No synthetic readings."""

from __future__ import annotations

import json
import os
import threading
import time
import urllib.error
import urllib.request
from collections.abc import Callable
from datetime import datetime, timezone

from app.core.sentiment.parse import Reading, parse_outlook_api, parse_outlook_html
from app.core.sentiment.store import SentimentStore

WIDGET = "https://widgets.myfxbook.com/widgets/outlook.html?type=0"
API = "https://www.myfxbook.com/api/get-community-outlook.json"
FREE_API_LIMIT = 100
PAID_API_LIMIT = 2_880
INTERVAL_SECONDS = 300

Fetch = Callable[[str], str]
_scan_lock = threading.Lock()


def fetch_text(url: str) -> str:
    last = "no response"
    for attempt in range(3):
        try:
            request = urllib.request.Request(
                url,
                headers={"User-Agent": "FoxTrader/1.0", "Accept": "text/html,application/json"},
            )
            with urllib.request.urlopen(request, timeout=12) as response:
                if response.status != 200:
                    last = f"HTTP {response.status}"
                else:
                    return response.read().decode("utf-8", "replace")
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last = str(exc)
        time.sleep(0.4 * (2**attempt))
    raise RuntimeError(last)


def scan(store: SentimentStore, fetch: Fetch = fetch_text, now_ms: int | None = None) -> None:
    """Collect one batch. A bad payload leaves the previous snapshots in place."""
    if not _scan_lock.acquire(blocking=False):
        return
    started = int(time.time() * 1000) if now_ms is None else now_ms
    try:
        readings, source = _load(store, fetch)
        stored = store.apply(readings, started)
        store.mark(
            ok=True,
            message=f"{len(readings)} instruments updated. {stored} changes.",
            count=len(readings),
            source=source,
            attempt_at=started,
        )
        store.note(f"{source} {len(readings)} symbols, {stored} changes", started)
    except Exception as exc:
        message = str(exc) or "scan failed"
        store.mark(ok=False, message=message, count=0, source="", attempt_at=started)
        store.note(message, started)
    finally:
        _scan_lock.release()


def board(
    store: SentimentStore,
    *,
    limit: int = 200,
    offset: int = 0,
    symbol: str | None = None,
) -> dict:
    status = store.status()
    rows = []
    for row in store.latest():
        if symbol and row["symbol"] != symbol:
            continue
        rows.append(
            {
                "symbol": row["symbol"],
                "longPct": row["long_pct"],
                "shortPct": row["short_pct"],
                "longVolume": row["long_volume"],
                "shortVolume": row["short_volume"],
                "longPositions": row["long_positions"],
                "shortPositions": row["short_positions"],
                "collectedAt": _iso(int(row["collected_at"])),
            }
        )
    events = [
        {
            "id": row["id"],
            "symbol": row["symbol"],
            "previousLong": row["previous_long"],
            "currentLong": row["current_long"],
            "previousShort": row["previous_short"],
            "currentShort": row["current_short"],
            "longChange": row["long_change"],
            "shortChange": row["short_change"],
            "detectedAt": _iso(int(row["detected_at"])),
            "candleTime": _iso(int(row["candle_time"])),
            "observedAt": None,
            "timeframe": "M1",
        }
        for row in store.events(limit=limit, offset=offset, symbol=symbol)
    ]
    points = [
        {
            "symbol": row["symbol"],
            "longPct": row["long_pct"],
            "shortPct": row["short_pct"],
            "collectedAt": _iso(int(row["collected_at"])),
        }
        for row in store.history(symbol=symbol, limit=500 if symbol else 96)
    ]
    return {
        "status": {
            "status": status.status,
            "message": status.message,
            "lastSuccessAt": (
                None if status.last_success_at is None else _iso(status.last_success_at)
            ),
            "lastAttemptAt": (
                None if status.last_attempt_at is None else _iso(status.last_attempt_at)
            ),
            "symbolCount": status.symbol_count,
            "source": status.source,
            "ageSec": status.age_sec,
        },
        "rows": rows,
        "events": events,
        "points": points,
        "log": store.log(),
    }


def start_collector(store: SentimentStore, fetch: Fetch = fetch_text) -> Callable[[], None]:
    stop = threading.Event()

    def loop() -> None:
        while not stop.is_set():
            scan(store, fetch)
            stop.wait(INTERVAL_SECONDS)

    threading.Thread(target=loop, name="fox-sentiment", daemon=True).start()
    return stop.set


def _load(store: SentimentStore, fetch: Fetch) -> tuple[list[Reading], str]:
    session = (os.environ.get("MYFXBOOK_SESSION") or "").strip()
    if session:
        paid = os.environ.get("MYFXBOOK_PAID") == "1"
        limit = PAID_API_LIMIT if paid else FREE_API_LIMIT
        day = datetime.now(timezone.utc).date().isoformat()
        used = store.api_used_today(day)
        if used + 1 <= limit:
            store.bump_api(day)
            raw = fetch(f"{API}?session={session}")
            payload = json.loads(raw)
            if isinstance(payload, dict) and payload.get("error") not in (True, "true"):
                readings, rejected = parse_outlook_api(payload)
                if readings:
                    if rejected:
                        store.note(f"api parser rejected {rejected}")
                    return readings, "Myfxbook API"
            store.note(f"api: {payload.get('message') if isinstance(payload, dict) else 'no body'}")
        else:
            store.note(f"api quota {used}/{limit}; using the public outlook widget")
    html = fetch(WIDGET)
    if not html or "Just a moment" in html:
        raise RuntimeError("Myfxbook returned a challenge page. Stored history was kept.")
    readings, rejected = parse_outlook_html(html)
    if len(readings) < 10:
        raise RuntimeError(
            f"Outlook parse failed ({len(readings)} instruments). Nothing was replaced."
        )
    if rejected > len(readings):
        store.note(f"parser rejected {rejected} rows")
    return readings, "Myfxbook Community Outlook"


def _iso(ms: int) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ms / 1000))
