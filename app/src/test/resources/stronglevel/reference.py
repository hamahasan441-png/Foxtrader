"""Strong-Level Breakout + POI filter. Reference implementation (numpy/pandas only, deliberately simple loops).
Input: CSV/parquet of M1 MID candles, UTC open time: time,open,high,low,close.
Every decision at minute m uses only bars that closed before m, plus minute m's own price for the touch itself.
Usage: python reference.py m1.csv out_dir
"""
import sys, json
import numpy as np, pandas as pd

P = dict(atr_period=14, daily_k=2, h4_k=6, daily_expiry_min=60*1440, h4_expiry_min=40*1440, min_day_bars=301,
         arm_atr=1.5, sl_atr=3.0, rr=3.0, max_hold_min=1440, clear_atr=3.0, blackout_from=1230, blackout_to=1410,
         poi_body_atr=1.2, poi_break_bars=10, poi_lookback=6, poi_first_bar=30,
         poi_life_m1bars={"M15": 5*1380, "H1": 15*1380, "H4": 40*1380})


def bars(m, rule):                               # UTC-aligned bins
    g = m.resample(rule)
    b = pd.DataFrame(dict(o=g.open.first(), h=g.high.max(), l=g.low.min(), c=g.close.last())).dropna()
    b["close_time"] = b.index + pd.Timedelta(rule)
    return b


def daily(m):                                  # trading day = 22:00 UTC -> 22:00 UTC
    key = (m.index + pd.Timedelta("2h")).normalize()
    g = m.groupby(key)
    d = pd.DataFrame(dict(h=g.high.max(), l=g.low.min(), n=g.close.count()))
    d = d[d.n >= P["min_day_bars"]]
    d["close_time"] = d.index + pd.Timedelta("22h")
    return d


def wilder_atr(h, l, c, n):
    out, prev_c, a = np.empty(len(c)), c[0], None
    for i in range(len(c)):
        tr = max(h[i], prev_c) - min(l[i], prev_c)
        a = tr if a is None else a + (tr - a) / n
        out[i], prev_c = a, c[i]
    return out


def pivots(b, k):
    """(index, +1 high / -1 low). Strictly beyond the k bars on the left, at least equal to the k on the right."""
    h, l, out = b.h.values, b.l.values, []
    for i in range(k, len(b) - k):
        if h[i] > h[i-k:i].max() and h[i] >= h[i+1:i+k+1].max(): out.append((i, 1))
        if l[i] < l[i-k:i].min() and l[i] <= l[i+1:i+k+1].min(): out.append((i, -1))
    return out


def run(m):
    t = m.index.values.astype("datetime64[m]").astype(np.int64)
    ns = m.index.values.astype("datetime64[ns]").astype(np.int64)
    o, h, l, c = (m[k].values for k in ("open", "high", "low", "close"))
    n = len(m)
    first_after = lambda ts: int(np.searchsorted(ns, pd.Timestamp(ts).value))
    tf = {"M15": bars(m, "15min"), "H1": bars(m, "1h"), "H4": bars(m, "4h")}
    # U = ATR(14) of the last COMPLETED M15 bar, as known at each minute
    b = tf["M15"]; U = np.full(n, np.nan)
    for ct, a in zip(b.close_time, wilder_atr(b.h.values, b.l.values, b.c.values, P["atr_period"])):
        i = first_after(ct)
        if i < n: U[i] = a
    U = pd.Series(U).ffill().values

    # ---- levels
    levels = []
    for src, q, k, ex in (("D1", daily(m), P["daily_k"], P["daily_expiry_min"]), ("H4", tf["H4"], P["h4_k"], P["h4_expiry_min"])):
        for i, kind in pivots(q, k):
            a = first_after(q.close_time.iloc[i + k])
            if a < n and U[a] > 0:
                levels.append(dict(source=src, kind="HIGH" if kind > 0 else "LOW", price=float((q.h if kind > 0 else q.l).iloc[i]),
                                   pivot_time=q.index[i], active_from=a, expiry=ex))
    levels.sort(key=lambda x: (x["active_from"], x["price"], x["expiry"]))

    # ---- POIs (order blocks left by a displacement + FVG + 10-bar break)
    pois = []
    for name, q in tf.items():
        O, H, L, C = (q[x].values for x in "ohlc"); A = wilder_atr(H, L, C, P["atr_period"])
        for i in range(P["poi_first_bar"], len(q)):          # i = third candle, i-1 = displacement
            if abs(C[i-1] - O[i-1]) < P["poi_body_atr"] * A[i-2]: continue
            d = 1 if C[i-1] > O[i-1] else -1
            w = slice(i - 1 - P["poi_break_bars"], i - 1)
            if d > 0 and not (L[i] > H[i-2] and C[i-1] > H[w].max()): continue
            if d < 0 and not (H[i] < L[i-2] and C[i-1] < L[w].min()): continue
            for j in range(i - 2, i - 2 - P["poi_lookback"], -1):
                if (C[j] - O[j]) * d < 0:
                    a = first_after(q.close_time.iloc[i])
                    if a < n: pois.append([name, d, L[j], H[j], a, q.index[j]])
                    break
    for z in pois:                                           # first touch / invalidation minute
        _, d, lo, hi, a, _ = z
        end = min(n, a + P["poi_life_m1bars"][z[0]])
        hit = np.where(l[a:end] <= hi)[0] if d > 0 else np.where(h[a:end] >= lo)[0]
        bad = np.where(c[a:end] < lo)[0] if d > 0 else np.where(c[a:end] > hi)[0]
        inv = a + bad[0] if len(bad) else end
        ft = a + hit[0] if len(hit) and a + hit[0] <= inv else n
        z += [ft, inv]

    # ---- level state machine
    touches = []
    for x in levels:
        p, side = x["price"], 0
        for i in range(x["active_from"], n - 1):
            if t[i] - t[x["active_from"]] > x["expiry"]: break
            if side > 0 and h[i] >= p or side < 0 and l[i] <= p:
                gap = o[i] > p if side > 0 else o[i] < p
                if not gap: touches.append((i, side, x))
                break                                        # level is consumed either way
            if side == 0:
                if c[i] <= p - P["arm_atr"] * U[i]: side = 1
                elif c[i] >= p + P["arm_atr"] * U[i]: side = -1
    touches.sort(key=lambda z: (z[0], z[1]))
    seen, sig = set(), []
    for i, side, x in touches:
        if (i, side) in seen: continue
        seen.add((i, side)); p, u = x["price"], U[i]
        dist = [((z[2] - p) if side > 0 else (p - z[3])) / u for z in pois
                if z[1] == -side and z[4] < i and z[6] >= i and z[7] >= i and ((z[2] > p) if side > 0 else (z[3] < p))]
        near = min(dist) if dist else None
        mod = m.index[i].hour * 60 + m.index[i].minute
        why = "BLACKOUT" if P["blackout_from"] <= mod < P["blackout_to"] else "OPPOSING_POI" if near is not None and near <= P["clear_atr"] else "OK"
        sig.append(dict(time=m.index[i], side="BUY" if side > 0 else "SELL", level=p, source=x["source"], pivot_time=x["pivot_time"], atr=u,
                        poi_distance_atr=near, status=why, entry=p, sl=p - side * P["sl_atr"] * u, tp=p + side * P["sl_atr"] * P["rr"] * u))
    # ---- follow-up of accepted signals, gross (no spread/slippage), one open trade at a time
    free = -1
    for x in sig:
        x.update(taken=False, exit_time=None, exit_price=None, exit_reason=None, r_gross=None)
        if x["status"] != "OK": continue
        i0 = first_after(x["time"]); d = 1 if x["side"] == "BUY" else -1
        if i0 <= free: x["status"] = "CONCURRENT"; continue
        x["taken"] = True; free = n
        for i in range(i0, n):
            px = why = None
            if i > i0 and t[i] - t[i0] >= P["max_hold_min"]: px, why = o[i], "TIME"
            if d * ((l[i] if d > 0 else h[i]) - x["sl"]) <= 0:                      # stop is checked first
                px, why = (o[i] if i > i0 and d * (o[i] - x["sl"]) < 0 else x["sl"]), "SL"
            elif i > i0 and d * ((h[i] if d > 0 else l[i]) - x["tp"]) >= 0: px, why = x["tp"], "TP"
            if why:
                x.update(exit_time=m.index[i], exit_price=px, exit_reason=why, r_gross=d * (px - x["entry"]) / (P["sl_atr"] * x["atr"])); free = i
                break
    return levels, pois, sig


if __name__ == "__main__":
    f, out = sys.argv[1:3]
    m = pd.read_parquet(f) if f.endswith("parquet") else pd.read_csv(f, parse_dates=["time"]).set_index("time")
    lv, po, sg = run(m)
    tm = m.index
    pd.DataFrame([dict(x, active_from=tm[x["active_from"]]) for x in lv]).round(5).to_csv(f"{out}/expected_levels.csv", index=False)
    pd.DataFrame([dict(tf=z[0], type="DEMAND" if z[1] > 0 else "SUPPLY", low=z[2], high=z[3], candle_time=z[5], active_from=tm[z[4]],
                       first_touch=tm[z[6]] if z[6] < len(tm) else None, invalidated=tm[z[7]] if z[7] < len(tm) else None) for z in po]).round(5).to_csv(f"{out}/expected_pois.csv", index=False)
    S = pd.DataFrame(sg); S.round(5).to_csv(f"{out}/expected_signals.csv", index=False)
    print(len(lv), "levels", len(po), "POIs", S.status.value_counts().to_dict())
