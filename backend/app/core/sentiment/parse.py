"""Parse Myfxbook Community Outlook HTML and the official JSON shape.

Invalid rows are rejected individually. A bad row never removes a valid one.
Empty 0/0 instruments are rejected because they are not a real positioning split.
"""

from __future__ import annotations

import re
from dataclasses import dataclass

_SYMBOL = re.compile(r"^[A-Z0-9.]{2,16}$")


@dataclass(frozen=True)
class Reading:
    symbol: str
    long_pct: float
    short_pct: float
    long_volume: float | None
    short_volume: float | None
    long_positions: int | None
    short_positions: int | None


def parse_outlook_html(html: str) -> tuple[list[Reading], int]:
    readings: list[Reading] = []
    rejected = 0
    for chunk in html.split('symbolId="')[1:]:
        symbol_match = re.search(r"/outlook/([A-Z0-9.]+)", chunk)
        short = _side(chunk, "Short")
        long = _side(chunk, "Long")
        reading = None
        if symbol_match and short and long:
            reading = _build(
                symbol_match.group(1),
                long[0],
                short[0],
                long[1],
                short[1],
                long[2],
                short[2],
            )
        if reading is None:
            rejected += 1
        else:
            readings.append(reading)
    return _dedupe(readings), rejected


def parse_outlook_api(payload: object) -> tuple[list[Reading], int]:
    body = payload if isinstance(payload, dict) else {}
    rows = body.get("symbols")
    if not isinstance(rows, list):
        rows = body.get("outlook")
    if not isinstance(rows, list):
        rows = []
    readings: list[Reading] = []
    rejected = 0
    for row in rows:
        if not isinstance(row, dict):
            rejected += 1
            continue
        symbol = re.sub(r"[^A-Za-z0-9.]", "", str(row.get("name") or "")).upper()
        reading = _build(
            symbol,
            _num(row.get("longPercentage")),
            _num(row.get("shortPercentage")),
            _num(row.get("longVolume")),
            _num(row.get("shortVolume")),
            _num(row.get("longPositions")),
            _num(row.get("shortPositions")),
        )
        if reading is None:
            rejected += 1
        else:
            readings.append(reading)
    return _dedupe(readings), rejected


def _side(chunk: str, name: str) -> tuple[float, float, float] | None:
    pattern = (
        rf"{re.escape(name)}</td>\s*<td>(\d{{1,3}}(?:\.\d+)?)%</td>\s*"
        rf"<td>([\d,]+(?:\.\d+)?) Lots</td>\s*<td>([\d,]+)</td>"
    )
    found = re.search(pattern, chunk, re.IGNORECASE)
    if not found:
        return None
    return (
        float(found.group(1)),
        float(found.group(2).replace(",", "")),
        float(found.group(3).replace(",", "")),
    )


def _build(
    symbol: str,
    long_pct: float | None,
    short_pct: float | None,
    long_volume: float | None,
    short_volume: float | None,
    long_positions: float | None,
    short_positions: float | None,
) -> Reading | None:
    if not _SYMBOL.match(symbol) or long_pct is None or short_pct is None:
        return None
    if min(long_pct, short_pct) < 0 or max(long_pct, short_pct) > 100:
        return None
    if abs(long_pct + short_pct - 100) > 2:
        return None
    return Reading(
        symbol=symbol,
        long_pct=float(long_pct),
        short_pct=float(short_pct),
        long_volume=_finite(long_volume),
        short_volume=_finite(short_volume),
        long_positions=_whole(long_positions),
        short_positions=_whole(short_positions),
    )


def _dedupe(readings: list[Reading]) -> list[Reading]:
    by_symbol: dict[str, Reading] = {}
    for reading in readings:
        by_symbol[reading.symbol] = reading
    return list(by_symbol.values())


def _num(value: object) -> float | None:
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, (int, float)):
        return float(value) if value == value else None
    if isinstance(value, str):
        try:
            return float(value.replace(",", ""))
        except ValueError:
            return None
    return None


def _finite(value: float | None) -> float | None:
    if value is None or value != value or value < 0:
        return None
    return float(value)


def _whole(value: float | None) -> int | None:
    if value is None or value != value or value < 0 or int(value) != value:
        return None
    return int(value)
