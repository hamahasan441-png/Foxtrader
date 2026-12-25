#!/usr/bin/env python3
"""Standalone SQLite verification for FoxTrader Room migrations v1 -> v11.

This intentionally does not depend on Gradle/Android. It mirrors the SQL in
FoxDatabase.kt and verifies the safety properties we care about: user-authored
rows survive, the unclassifiable legacy candle cache is cleared at v4, foreign
keys/indexes exist, and v10 execution audit defaults preserve legacy rows.

From v11 on nothing is mirrored by hand: the migration and the DAO queries are
read out of the Kotlin sources and the result is compared with the schema that
Room itself exported.
"""
from __future__ import annotations

import json
import re
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCAL = ROOT / "app/src/main/java/com/foxtrader/app/data/local"


def cols(db: sqlite3.Connection, table: str) -> dict[str, tuple]:
    return {row[1]: row for row in db.execute(f"PRAGMA table_info({table})")}


def indexes(db: sqlite3.Connection, table: str) -> set[str]:
    return {row[1] for row in db.execute(f"PRAGMA index_list({table})")}


def kotlin_strings(source: str) -> str:
    """Value of a Kotlin string expression made of literals joined with +."""
    return "".join(re.findall(r'"((?:[^"\\\\]|\\\\.)*)"', source))


def migration_sql(name: str) -> list[str]:
    """Every statement of one Migration object in FoxDatabase.kt, in order."""
    text = (LOCAL / "FoxDatabase.kt").read_text()
    body = text[text.index(f"val {name} ="):]
    body = body[: body.index("\n        }\n")]
    out = []
    for raw in re.findall(r'execSQL\(\s*("""[\s\S]*?"""|(?:"[^"\n]*"\s*\+?\s*)+)', body):
        out.append(raw.strip('"') if raw.startswith('"""') else kotlin_strings(raw))
    return out


def dao_query(dao: str, function: str) -> str:
    """SQL of the @Query annotation in front of [function]."""
    text = (LOCAL / "dao" / dao).read_text()
    before = text[: re.search(rf"fun {function}\(", text).start()]
    return kotlin_strings(before[before.rindex("@Query("):])


def shape(db: sqlite3.Connection, table: str) -> tuple:
    index_columns = {
        row[1]: (row[2], tuple(c[2] for c in db.execute(f"PRAGMA index_info({row[1]})")))
        for row in db.execute(f"PRAGMA index_list({table})")
        if not row[1].startswith("sqlite_autoindex")
    }
    # name, type, not-null, default, primary-key position
    return tuple(row[1:] for row in db.execute(f"PRAGMA table_info({table})")), index_columns


def verify_v11(db: sqlite3.Connection) -> None:
    before = {t: shape(db, t) for (t,) in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    for statement in migration_sql("MIGRATION_10_11"):
        db.execute(statement)

    exported = json.loads(next((ROOT / "app/schemas").rglob("11.json")).read_text())["database"]
    fresh = sqlite3.connect(":memory:")
    for entity in exported["entities"]:
        table = entity["tableName"]
        fresh.execute(entity["createSql"].replace("${TABLE_NAME}", table))
        for index in entity["indices"]:
            fresh.execute(index["createSql"].replace("${TABLE_NAME}", table))
    added = [e["tableName"] for e in exported["entities"] if e["tableName"].startswith("snr_")]
    assert len(added) == 8, added
    for table in added:
        assert shape(db, table) == shape(fresh, table), f"{table} differs from the entity"
    for table, old in before.items():
        assert shape(db, table) == old, f"{table} was changed by v11"

    # A signal is announced once: not again for the same row, not again for the
    # same zone under other settings, and never for a reconstructed one.
    claim = dao_query("SnrOmegaDao.kt", "claimAlert")
    columns = [row[1] for row in db.execute("PRAGMA table_info(snr_signals)")]

    def signal(**values: object) -> None:
        row = {c: "x" for c in columns}
        row.update(alertedAt=None, origin="LIVE", zoneId="z1", direction="BULLISH", timestamp=1000)
        row.update(values)
        db.execute(
            f"INSERT INTO snr_signals ({','.join(row)}) VALUES ({','.join('?' * len(row))})", list(row.values()),
        )

    def claimed(key: str, since: int = 900) -> int:
        return db.execute(claim, {"key": key, "since": since, "now": 5000}).rowcount

    signal(signalKey="live")
    signal(signalKey="old", origin="HISTORICAL", zoneId="z2")
    signal(signalKey="same-visit-other-settings", timestamp=1005)
    signal(signalKey="same-zone-sell", direction="BEARISH")
    signal(signalKey="same-zone-much-later", timestamp=9000)
    assert claimed("old") == 0, "a reconstructed signal was announced"
    assert claimed("live") == 1
    assert claimed("live") == 0, "one signal was announced twice"
    assert claimed("same-visit-other-settings") == 0, "a settings change repeated an alert"
    assert claimed("same-zone-sell") == 1
    assert claimed("same-zone-much-later", since=8900) == 1

    # Retention removes the oldest reconstructions and never a live signal.
    for i in range(5):
        signal(signalKey=f"h{i}", origin="HISTORICAL", timestamp=10 + i)
    db.execute(dao_query("SnrOmegaDao.kt", "pruneSignals"), {"keep": 3})
    left = {row[0] for row in db.execute("SELECT signalKey FROM snr_signals")}
    assert {"live", "same-zone-sell", "same-zone-much-later", "same-visit-other-settings"} <= left, left
    assert {"old", "h4", "h3"} <= left and not {"h0", "h1"} & left, left
    db.execute("INSERT INTO snr_signal_results (signalKey, exit, bars) VALUES ('gone','STOP',1), ('live','STOP',1)")
    db.execute(dao_query("SnrOmegaDao.kt", "pruneResults"))
    assert [r[0] for r in db.execute("SELECT signalKey FROM snr_signal_results")] == ["live"]


def main() -> int:
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys=ON")

    # v1
    db.executescript(
        """
        CREATE TABLE candles (
            symbol TEXT NOT NULL,
            timeframe TEXT NOT NULL,
            timestamp INTEGER NOT NULL,
            open REAL NOT NULL,
            high REAL NOT NULL,
            low REAL NOT NULL,
            close REAL NOT NULL,
            volume REAL NOT NULL,
            PRIMARY KEY(symbol, timeframe, timestamp)
        );
        CREATE INDEX index_candles_symbol_timeframe_timestamp
            ON candles(symbol, timeframe, timestamp);
        INSERT INTO candles VALUES ('EURUSD','M5',1,1.0,1.1,0.9,1.05,100.0);
        """
    )

    # 1 -> 2
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS journal_entries (
            id TEXT NOT NULL PRIMARY KEY, symbol TEXT NOT NULL,
            direction TEXT NOT NULL, timeframe TEXT NOT NULL,
            entryPrice REAL NOT NULL, exitPrice REAL, stopLoss REAL NOT NULL,
            takeProfit REAL NOT NULL, volume REAL NOT NULL, entryTime INTEGER NOT NULL,
            exitTime INTEGER, pnl REAL, rMultiple REAL, setupType TEXT NOT NULL,
            notes TEXT NOT NULL, rating INTEGER NOT NULL, emotionTag TEXT NOT NULL,
            screenshot TEXT, tags TEXT NOT NULL, updatedAt INTEGER NOT NULL
        );
        INSERT INTO journal_entries VALUES
          ('j1','XAUUSD','BUY','M15',2300,NULL,2290,2320,0.1,10,NULL,NULL,NULL,
           'SMT','keep-me',4,'CALM',NULL,'gold',11);
        """
    )

    # 2 -> 3
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS chart_drawings (
            id TEXT NOT NULL PRIMARY KEY, symbol TEXT NOT NULL, timeframe TEXT NOT NULL,
            type TEXT NOT NULL, points TEXT NOT NULL, color INTEGER NOT NULL,
            lineWidth REAL NOT NULL, isVisible INTEGER NOT NULL, label TEXT,
            createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
        );
        INSERT INTO chart_drawings VALUES
          ('d1','XAUUSD','M15','TREND','[]',1,1.0,1,'keep-me',10,11);
        """
    )

    # 3 -> 4: provenance is unknowable, so cached legacy candles must be purged.
    db.execute("ALTER TABLE candles ADD COLUMN source TEXT NOT NULL DEFAULT 'LIVE'")
    db.execute("DELETE FROM candles")
    assert db.execute("SELECT COUNT(*) FROM candles").fetchone()[0] == 0
    assert db.execute("SELECT notes FROM journal_entries WHERE id='j1'").fetchone()[0] == "keep-me"
    assert db.execute("SELECT label FROM chart_drawings WHERE id='d1'").fetchone()[0] == "keep-me"

    # 4 -> 5
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS alerts (
            id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL,
            priority TEXT NOT NULL, symbol TEXT, timestamp INTEGER NOT NULL,
            acknowledged INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS index_alerts_timestamp ON alerts(timestamp);
        CREATE INDEX IF NOT EXISTS index_alerts_acknowledged ON alerts(acknowledged);
        """
    )

    # 5 -> 6
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS watchlists (
            id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL,
            isDefault INTEGER NOT NULL, createdAt INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS watchlist_symbols (
            watchlistId TEXT NOT NULL, symbol TEXT NOT NULL, assetClass TEXT NOT NULL,
            position INTEGER NOT NULL, notes TEXT NOT NULL, addedAt INTEGER NOT NULL,
            PRIMARY KEY(watchlistId, symbol),
            FOREIGN KEY(watchlistId) REFERENCES watchlists(id)
                ON UPDATE NO ACTION ON DELETE CASCADE
        );
        CREATE INDEX IF NOT EXISTS index_watchlist_symbols_watchlistId_position
            ON watchlist_symbols(watchlistId, position);
        INSERT INTO watchlists VALUES ('w1','Main',1,1);
        INSERT INTO watchlist_symbols VALUES ('w1','EURUSD','FOREX',0,'keep-me',1);
        """
    )

    # 6 -> 7
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS litx_signals (
            id TEXT NOT NULL PRIMARY KEY, symbol TEXT NOT NULL, timeframe TEXT NOT NULL,
            direction TEXT NOT NULL, grade TEXT NOT NULL, score INTEGER NOT NULL,
            entry REAL NOT NULL, stopLoss REAL NOT NULL, takeProfit1 REAL NOT NULL,
            takeProfit2 REAL NOT NULL, riskReward REAL NOT NULL, rationale TEXT NOT NULL,
            createdAt INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS index_litx_signals_createdAt ON litx_signals(createdAt);
        CREATE INDEX IF NOT EXISTS index_litx_signals_symbol ON litx_signals(symbol);
        """
    )

    # 7 -> 8
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS execution_audit_log (
            idempotencyKey TEXT NOT NULL PRIMARY KEY, status TEXT NOT NULL,
            symbol TEXT NOT NULL, direction TEXT NOT NULL, volume REAL NOT NULL,
            entryPrice REAL NOT NULL, stopLoss REAL, takeProfit REAL,
            orderId TEXT, reasons TEXT NOT NULL, timestamp INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS index_execution_audit_log_timestamp
            ON execution_audit_log(timestamp);
        CREATE INDEX IF NOT EXISTS index_execution_audit_log_status
            ON execution_audit_log(status);
        INSERT INTO execution_audit_log VALUES
          ('legacy-key','UNKNOWN','EURUSD','BUY',0.1,1.1,NULL,NULL,NULL,'',123);
        """
    )

    # 8 -> 9
    db.execute("ALTER TABLE execution_audit_log ADD COLUMN realizedProfit REAL")

    # 9 -> 10
    db.execute("ALTER TABLE execution_audit_log ADD COLUMN executionScope TEXT NOT NULL DEFAULT ''")
    db.execute("ALTER TABLE execution_audit_log ADD COLUMN operationTag TEXT NOT NULL DEFAULT 'OPEN'")
    db.execute(
        "CREATE INDEX IF NOT EXISTS index_execution_audit_log_executionScope "
        "ON execution_audit_log(executionScope)"
    )

    audit_cols = cols(db, "execution_audit_log")
    assert "realizedProfit" in audit_cols
    assert "executionScope" in audit_cols and audit_cols["executionScope"][4] == "''"
    assert "operationTag" in audit_cols and audit_cols["operationTag"][4] == "'OPEN'"
    row = db.execute(
        "SELECT status, executionScope, operationTag, realizedProfit "
        "FROM execution_audit_log WHERE idempotencyKey='legacy-key'"
    ).fetchone()
    assert row == ("UNKNOWN", "", "OPEN", None), row
    assert "index_execution_audit_log_executionScope" in indexes(db, "execution_audit_log")

    # User-authored data survives the full chain.
    assert db.execute("SELECT COUNT(*) FROM journal_entries WHERE id='j1'").fetchone()[0] == 1
    assert db.execute("SELECT COUNT(*) FROM chart_drawings WHERE id='d1'").fetchone()[0] == 1
    assert db.execute("SELECT notes FROM watchlist_symbols WHERE watchlistId='w1'").fetchone()[0] == "keep-me"

    # Foreign-key behavior matches Room entity expectations.
    db.execute("DELETE FROM watchlists WHERE id='w1'")
    assert db.execute("SELECT COUNT(*) FROM watchlist_symbols WHERE watchlistId='w1'").fetchone()[0] == 0

    # 10 -> 11
    verify_v11(db)
    assert db.execute("SELECT COUNT(*) FROM journal_entries WHERE id='j1'").fetchone()[0] == 1

    print("ROOM_MIGRATION_V1_TO_V11: PASS")
    print("- legacy candle cache purged at v4: PASS")
    print("- journal/drawing/watchlist persistence: PASS")
    print("- watchlist FK cascade: PASS")
    print("- execution audit v8->v10 preservation/defaults/index: PASS")
    print("- v11 matches Room's exported schema, older tables untouched: PASS")
    print("- SNR OMEGA alert claim and retention queries: PASS")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (AssertionError, sqlite3.Error) as exc:
        print(f"ROOM_MIGRATION_V1_TO_V11: FAIL: {exc}", file=sys.stderr)
        raise SystemExit(1)
