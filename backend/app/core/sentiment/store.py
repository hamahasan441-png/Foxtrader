"""Durable Community Outlook history. A failed scan never deletes stored rows."""

from __future__ import annotations

import sqlite3
import threading
import time
from dataclasses import dataclass

from app.core.sentiment.detect import detect_change, fingerprint
from app.core.sentiment.parse import Reading

_SCHEMA = """
CREATE TABLE IF NOT EXISTS sentiment_snapshots (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT NOT NULL,
    long_pct REAL NOT NULL,
    short_pct REAL NOT NULL,
    long_volume REAL,
    short_volume REAL,
    long_positions INTEGER,
    short_positions INTEGER,
    collected_at INTEGER NOT NULL,
    fingerprint TEXT NOT NULL,
    UNIQUE (symbol, fingerprint)
);
CREATE INDEX IF NOT EXISTS idx_sentiment_snap_symbol
    ON sentiment_snapshots (symbol, collected_at DESC);
CREATE TABLE IF NOT EXISTS sentiment_events (
    id TEXT PRIMARY KEY,
    symbol TEXT NOT NULL,
    previous_long REAL NOT NULL,
    current_long REAL NOT NULL,
    previous_short REAL NOT NULL,
    current_short REAL NOT NULL,
    long_change REAL NOT NULL,
    short_change REAL NOT NULL,
    detected_at INTEGER NOT NULL,
    candle_time INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sentiment_events_time
    ON sentiment_events (detected_at DESC);
CREATE TABLE IF NOT EXISTS sentiment_collector (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    status TEXT NOT NULL,
    message TEXT NOT NULL,
    last_success_at INTEGER,
    last_attempt_at INTEGER,
    symbol_count INTEGER NOT NULL DEFAULT 0,
    source TEXT NOT NULL DEFAULT '',
    api_day TEXT NOT NULL DEFAULT '',
    api_count INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS sentiment_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    at INTEGER NOT NULL,
    line TEXT NOT NULL
);
"""

_INTERVAL_MS = 300_000


@dataclass(frozen=True)
class CollectorStatus:
    status: str
    message: str
    last_success_at: int | None
    last_attempt_at: int | None
    symbol_count: int
    source: str
    age_sec: int | None


class SentimentStore:
    def __init__(self, path: str) -> None:
        self._path = path
        self._lock = threading.RLock()
        with self._connect() as db:
            db.executescript(_SCHEMA)
            db.execute(
                "INSERT INTO sentiment_collector (id, status, message) "
                "VALUES (1, 'idle', 'No scan yet') "
                "ON CONFLICT(id) DO NOTHING"
            )

    def apply(self, readings: list[Reading], collected_at: int) -> int:
        """Insert new fingerprints and change events. Returns the number of new events."""
        changes = 0
        with self._lock, self._connect() as db:
            previous = {
                row["symbol"]: row
                for row in db.execute(
                    """
                    SELECT symbol, long_pct, short_pct, long_volume, short_volume,
                           long_positions, short_positions, fingerprint
                    FROM sentiment_snapshots
                    WHERE id IN (SELECT MAX(id) FROM sentiment_snapshots GROUP BY symbol)
                    """
                )
            }
            for reading in readings:
                print_id = fingerprint(reading)
                prior = previous.get(reading.symbol)
                if prior is not None and prior["fingerprint"] == print_id:
                    continue
                inserted = db.execute(
                    """
                    INSERT INTO sentiment_snapshots (
                        symbol, long_pct, short_pct, long_volume, short_volume,
                        long_positions, short_positions, collected_at, fingerprint
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(symbol, fingerprint) DO NOTHING
                    """,
                    (
                        reading.symbol,
                        reading.long_pct,
                        reading.short_pct,
                        reading.long_volume,
                        reading.short_volume,
                        reading.long_positions,
                        reading.short_positions,
                        collected_at,
                        print_id,
                    ),
                )
                if inserted.rowcount != 1 or prior is None:
                    if inserted.rowcount == 1:
                        previous[reading.symbol] = _row_from_reading(reading, print_id)
                    continue
                event = detect_change(_reading(prior), reading, collected_at)
                if event is None:
                    continue
                wrote = db.execute(
                    """
                    INSERT INTO sentiment_events (
                        id, symbol, previous_long, current_long, previous_short, current_short,
                        long_change, short_change, detected_at, candle_time
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO NOTHING
                    """,
                    (
                        event.id,
                        event.symbol,
                        event.previous_long,
                        event.current_long,
                        event.previous_short,
                        event.current_short,
                        event.long_change,
                        event.short_change,
                        event.detected_at,
                        event.candle_time,
                    ),
                )
                if wrote.rowcount == 1:
                    changes += 1
                    previous[reading.symbol] = _row_from_reading(reading, print_id)
        return changes

    def mark(self, *, ok: bool, message: str, count: int, source: str, attempt_at: int) -> None:
        with self._lock, self._connect() as db:
            if ok:
                db.execute(
                    """
                    UPDATE sentiment_collector
                    SET status = 'live', message = ?, symbol_count = ?, source = ?,
                        last_attempt_at = ?, last_success_at = ?
                    WHERE id = 1
                    """,
                    (message, count, source, attempt_at, attempt_at),
                )
            else:
                db.execute(
                    """
                    UPDATE sentiment_collector
                    SET status = CASE WHEN last_success_at IS NULL THEN 'error' ELSE 'stale' END,
                        message = ?, last_attempt_at = ?
                    WHERE id = 1
                    """,
                    (message, attempt_at),
                )

    def note(self, line: str, at: int | None = None) -> None:
        stamp = int(time.time() * 1000) if at is None else at
        with self._lock, self._connect() as db:
            db.execute("INSERT INTO sentiment_log (at, line) VALUES (?, ?)", (stamp, line))
            db.execute(
                """
                DELETE FROM sentiment_log
                WHERE id NOT IN (SELECT id FROM sentiment_log ORDER BY id DESC LIMIT 200)
                """
            )

    def api_used_today(self, day: str) -> int:
        with self._lock, self._connect() as db:
            row = db.execute(
                "SELECT api_day, api_count FROM sentiment_collector WHERE id = 1"
            ).fetchone()
        if row is None or row["api_day"] != day:
            return 0
        return int(row["api_count"])

    def bump_api(self, day: str) -> None:
        with self._lock, self._connect() as db:
            db.execute(
                """
                UPDATE sentiment_collector
                SET api_count = CASE WHEN api_day = ? THEN api_count + 1 ELSE 1 END,
                    api_day = ?
                WHERE id = 1
                """,
                (day, day),
            )

    def status(self, now_ms: int | None = None) -> CollectorStatus:
        now = int(time.time() * 1000) if now_ms is None else now_ms
        with self._lock, self._connect() as db:
            row = db.execute("SELECT * FROM sentiment_collector WHERE id = 1").fetchone()
        if row is None:
            return CollectorStatus("idle", "No scan yet", None, None, 0, "", None)
        last = row["last_success_at"]
        age = None if last is None else max(0, (now - int(last)) // 1000)
        status = row["status"]
        if status == "live" and age is not None and age > (_INTERVAL_MS // 1000) + 90:
            status = "stale"
        return CollectorStatus(
            status=status,
            message=row["message"],
            last_success_at=row["last_success_at"],
            last_attempt_at=row["last_attempt_at"],
            symbol_count=int(row["symbol_count"]),
            source=row["source"] or "",
            age_sec=age,
        )

    def latest(self) -> list[sqlite3.Row]:
        with self._lock, self._connect() as db:
            return db.execute(
                """
                SELECT symbol, long_pct, short_pct, long_volume, short_volume,
                       long_positions, short_positions, collected_at
                FROM sentiment_snapshots
                WHERE id IN (SELECT MAX(id) FROM sentiment_snapshots GROUP BY symbol)
                ORDER BY symbol
                """
            ).fetchall()

    def events(
        self,
        *,
        limit: int = 200,
        offset: int = 0,
        symbol: str | None = None,
    ) -> list[sqlite3.Row]:
        limit = max(1, min(500, limit))
        offset = max(0, offset)
        sql = """
            SELECT id, symbol, previous_long, current_long, previous_short, current_short,
                   long_change, short_change, detected_at, candle_time
            FROM sentiment_events
        """
        args: list[object] = []
        if symbol:
            sql += " WHERE symbol = ?"
            args.append(symbol)
        sql += " ORDER BY detected_at DESC LIMIT ? OFFSET ?"
        args.extend([limit, offset])
        with self._lock, self._connect() as db:
            return db.execute(sql, args).fetchall()

    def history(self, *, symbol: str | None = None, limit: int = 96) -> list[sqlite3.Row]:
        """Real snapshots only, oldest first. A missing symbol returns nothing."""
        keep = max(1, min(500, limit))
        with self._lock, self._connect() as db:
            if symbol:
                return db.execute(
                    """
                    SELECT symbol, long_pct, short_pct, collected_at
                    FROM (
                        SELECT symbol, long_pct, short_pct, collected_at
                        FROM sentiment_snapshots
                        WHERE symbol = ?
                        ORDER BY collected_at DESC
                        LIMIT ?
                    )
                    ORDER BY collected_at ASC
                    """,
                    (symbol, keep),
                ).fetchall()
            return db.execute(
                """
                SELECT symbol, long_pct, short_pct, collected_at
                FROM sentiment_snapshots AS snap
                WHERE (
                    SELECT COUNT(*) FROM sentiment_snapshots AS newer
                    WHERE newer.symbol = snap.symbol AND newer.id > snap.id
                ) < ?
                ORDER BY collected_at ASC
                """,
                (keep,),
            ).fetchall()

    def log(self, limit: int = 12) -> list[str]:
        with self._lock, self._connect() as db:
            rows = db.execute(
                "SELECT at, line FROM sentiment_log ORDER BY id DESC LIMIT ?",
                (max(1, min(40, limit)),),
            ).fetchall()
        return [f"{_iso(row['at'])} {row['line']}" for row in reversed(rows)]

    def snapshot_count(self) -> int:
        with self._lock, self._connect() as db:
            row = db.execute("SELECT COUNT(*) AS n FROM sentiment_snapshots").fetchone()
        return int(row["n"])

    def _connect(self) -> sqlite3.Connection:
        db = sqlite3.connect(self._path, timeout=5)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA journal_mode=WAL")
        return db


def _row_from_reading(reading: Reading, print_id: str) -> dict[str, object]:
    return {
        "symbol": reading.symbol,
        "long_pct": reading.long_pct,
        "short_pct": reading.short_pct,
        "long_volume": reading.long_volume,
        "short_volume": reading.short_volume,
        "long_positions": reading.long_positions,
        "short_positions": reading.short_positions,
        "fingerprint": print_id,
    }


def _reading(row: sqlite3.Row | dict) -> Reading:
    return Reading(
        symbol=row["symbol"],
        long_pct=float(row["long_pct"]),
        short_pct=float(row["short_pct"]),
        long_volume=None if row["long_volume"] is None else float(row["long_volume"]),
        short_volume=None if row["short_volume"] is None else float(row["short_volume"]),
        long_positions=None if row["long_positions"] is None else int(row["long_positions"]),
        short_positions=None if row["short_positions"] is None else int(row["short_positions"]),
    )


def _iso(ms: int) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ms / 1000))
