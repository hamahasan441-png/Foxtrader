"""Community Outlook parsing, change detection, and durable history."""

from app.core.sentiment.detect import detect_change
from app.core.sentiment.parse import Reading, parse_outlook_api, parse_outlook_html
from app.core.sentiment.service import board, scan
from app.core.sentiment.store import SentimentStore

ROW = """
<tr symbolId="1">
  <td><a href="https://www.myfxbook.com/community/outlook/EURUSD">EURUSD</a>
    <input value="<table>
      <tr><td>Short</td><td>18%</td><td>3,101.61 Lots</td><td>6732</td></tr>
      <tr><td>Long</td><td>81%</td><td>13437.91 Lots</td><td>27199</td></tr>
    </table>">
  </td>
</tr>
<tr symbolId="2">
  <td><a href="https://www.myfxbook.com/community/outlook/GBPUSD">GBPUSD</a>
    <input value="<table>
      <tr><td>Short</td><td>40%</td><td>10 Lots</td><td>4</td></tr>
      <tr><td>Long</td><td>60%</td><td>20 Lots</td><td>6</td></tr>
    </table>">
  </td>
</tr>
"""


def _many(html: str) -> str:
    extra = []
    for index, symbol in enumerate(
        ("USDJPY", "XAUUSD", "USDCAD", "AUDUSD", "NZDUSD", "EURJPY", "GBPJPY", "USDCHF")
    ):
        extra.append(
            f'<tr symbolId="{index + 3}"><a href="/outlook/{symbol}">{symbol}</a>'
            "<td>Short</td><td>30%</td><td>1 Lots</td><td>1</td>"
            "<td>Long</td><td>70%</td><td>2 Lots</td><td>2</td></tr>"
        )
    return html + "".join(extra)


def test_html_keeps_valid_rows_and_strips_volume_commas():
    readings, rejected = parse_outlook_html(ROW)
    assert rejected == 0
    eurusd = next(row for row in readings if row.symbol == "EURUSD")
    assert eurusd.long_pct == 81
    assert eurusd.short_volume == 3101.61
    assert eurusd.long_positions == 27199


def test_empty_and_broken_rows_do_not_wipe_valid_ones():
    html = (
        ROW
        + '<tr symbolId="9"><a href="/outlook/USDJPY">USDJPY</a>'
        + "<td>Short</td><td>150%</td></tr>"
        + '<tr symbolId="8"><a href="/outlook/FB">FB</a>'
        + "<td>Short</td><td>0%</td><td>0.50 Lots</td><td>1</td>"
        + "<td>Long</td><td>100%</td><td>0.50 Lots</td><td>1</td></tr>"
        + '<tr symbolId="7"><a href="/outlook/EURDKK">EURDKK</a>'
        + "<td>Short</td><td>0%</td><td>0 Lots</td><td>0</td>"
        + "<td>Long</td><td>0%</td><td>0 Lots</td><td>0</td></tr>"
    )
    readings, rejected = parse_outlook_html(html)
    symbols = {row.symbol for row in readings}
    assert "EURUSD" in symbols
    assert "FB" in symbols
    assert "EURDKK" not in symbols
    assert "USDJPY" not in symbols
    assert rejected == 2


def test_api_payload_and_unchanged_snapshot_create_no_event():
    readings, _ = parse_outlook_api(
        {
            "symbols": [
                {
                    "name": "XAUUSD",
                    "longPercentage": 62,
                    "shortPercentage": 38,
                    "longVolume": 10,
                    "shortVolume": 4,
                    "longPositions": 3,
                    "shortPositions": 2,
                }
            ]
        }
    )
    assert readings[0].symbol == "XAUUSD"
    same = readings[0]
    assert detect_change(same, same, 1_700_000_000_000) is None
    moved = Reading(
        same.symbol,
        66,
        34,
        same.long_volume,
        same.short_volume,
        same.long_positions,
        same.short_positions,
    )
    minute = 1_700_000_000_000 - (1_700_000_000_000 % 60_000)
    first = detect_change(same, moved, minute + 5_000)
    again = detect_change(same, moved, minute + 40_000)
    assert first is not None and again is not None
    assert first.long_change == 4
    assert first.short_change == -4
    assert first.candle_time == again.candle_time
    assert first.id == again.id


def test_failed_scan_keeps_history_and_duplicate_change_is_ignored(tmp_path):
    store = SentimentStore(str(tmp_path / "sentiment.db"))
    page = _many(ROW)

    def first(_url: str) -> str:
        return page

    scan(store, first, now_ms=1_700_000_000_000)
    assert store.snapshot_count() >= 10
    assert store.status(1_700_000_000_000).status == "live"
    kept = store.snapshot_count()

    def challenge(_url: str) -> str:
        return "Just a moment"

    scan(store, challenge, now_ms=1_700_000_300_000)
    assert store.snapshot_count() == kept
    assert store.status(1_700_000_300_000).status == "stale"

    def shifted(_url: str) -> str:
        return page.replace(">81%<", ">85%<").replace(">18%<", ">14%<")

    scan(store, shifted, now_ms=1_700_000_600_000)
    scan(store, shifted, now_ms=1_700_000_600_000)
    eurusd = [row for row in store.events(symbol="EURUSD")]
    assert len(eurusd) == 1
    assert eurusd[0]["long_change"] == 4
    assert eurusd[0]["current_long"] == 85
    points = board(store, symbol="EURUSD")["points"]
    longs = [point["longPct"] for point in points]
    assert 81 in longs
    assert 85 in longs
    assert all(point["symbol"] == "EURUSD" for point in points)
