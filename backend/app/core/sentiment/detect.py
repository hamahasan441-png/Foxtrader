"""Detect a real percentage-point change. Rounding under 0.05pp is not an event."""

from __future__ import annotations

from dataclasses import dataclass

from app.core.sentiment.parse import Reading


@dataclass(frozen=True)
class SentimentEvent:
    id: str
    symbol: str
    previous_long: float
    current_long: float
    previous_short: float
    current_short: float
    long_change: float
    short_change: float
    detected_at: int
    candle_time: int


def fingerprint(reading: Reading) -> str:
    return "|".join(
        [
            _num(reading.long_pct),
            _num(reading.short_pct),
            "" if reading.long_volume is None else _num(reading.long_volume),
            "" if reading.short_volume is None else _num(reading.short_volume),
            "" if reading.long_positions is None else str(reading.long_positions),
            "" if reading.short_positions is None else str(reading.short_positions),
        ]
    )


def detect_change(previous: Reading, current: Reading, detected_at: int) -> SentimentEvent | None:
    if previous.symbol != current.symbol:
        return None
    long_change = _round(current.long_pct - previous.long_pct)
    short_change = _round(current.short_pct - previous.short_pct)
    if long_change == 0 and short_change == 0:
        return None
    candle_time = detected_at - (detected_at % 60_000)
    return SentimentEvent(
        id=(
            f"{current.symbol}:{_num(previous.long_pct)}:{_num(previous.short_pct)}:"
            f"{_num(current.long_pct)}:{_num(current.short_pct)}:{candle_time}"
        ),
        symbol=current.symbol,
        previous_long=previous.long_pct,
        current_long=current.long_pct,
        previous_short=previous.short_pct,
        current_short=current.short_pct,
        long_change=long_change,
        short_change=short_change,
        detected_at=detected_at,
        candle_time=candle_time,
    )


def _round(value: float) -> float:
    return round(value * 10) / 10


def _num(value: float) -> str:
    return str(int(value)) if float(value).is_integer() else str(value)
