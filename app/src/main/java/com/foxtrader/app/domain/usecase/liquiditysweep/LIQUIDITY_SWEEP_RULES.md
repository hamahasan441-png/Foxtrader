# Liquidity Sweep — rule reference

A multi-timeframe scalping model: the market collects resting liquidity, traps the traders who chased the break,
and reverses. The engine trades the reversal, not the break.

## Provenance of these rules — read this first

The source document (`scribd.com/document/961716482`) is **view-restricted**; its full text was not retrievable.
What *was* publicly available is its own summary:

> The Liquidity Sweep strategy is a scalping model favored by prop and smart money traders, focusing on entering
> trades after price has collected liquidity and trapped breakout traders. The process involves identifying market
> bias, marking key liquidity levels, waiting for a liquidity sweep, entering on a retest, and managing stop loss
> and take profit effectively. This strategy emphasizes patience and reaction to market manipulation rather than
> chasing breakouts.

That gives the five steps and their order. **Everything below that summary — thresholds, windows, how a sweep is
confirmed, where the stop goes — is derived from the standard published liquidity-sweep methodology, not from the
source document.** Every one of those choices is a named parameter in `LiquiditySweepConfig`, so aligning the engine
to the document once its text is available is a settings change, not a rewrite. The table in §9 lists exactly which
values are assumptions.

A premium/discount filter (`requireDiscountForLongs`) used to be listed in the config but was never applied. It was
removed rather than left as a setting that does nothing.

---

## 1. The five steps

| Step | Where | What must be true |
|---|---|---|
| 1. Bias | HTF (+ MTF) | Higher-timeframe structure is directional; nothing trades against it |
| 2. Levels | MTF + HTF | Swing extremes, equal-level clusters, optionally the previous HTF range |
| 3. Sweep | Execution | Price trades beyond a marked level **and closes back** within the reclaim window |
| 4. Entry | Execution | Reclaim close, or a retest of the reclaimed level, or a CHOCH then the retest |
| 5. Risk | Execution | Stop beyond the swept extreme; target at opposing liquidity or a fixed multiple |

## 2. Multi-timeframe without a second data feed

The charted series is the **execution** timeframe. The two timeframes above it are **resampled from it** — the only
direction that adds no information the execution bars did not already carry.

This matters more than it looks. Fetching a second series introduces a feed that can disagree with the chart:
different provider, different session boundaries, different gap handling. Resampling cannot disagree, because there
is only one series. Chart, replay and backtest therefore see the same higher timeframe by construction.

Default ladder — two steps up, because one step is too close to carry an independent bias and three leaves levels a
scalp never reaches:

| Execution | Mid | Higher |
|---|---|---|
| 1m | 5m | 15m |
| 5m | 15m | 1H |
| 15m | 1H | 4H |
| 30m | 1H | 4H |
| 1H | 4H | 1D |
| 4H | 1D | 1W |
| 1D | 1W | 1M |

### The no-lookahead contract

`MultiTimeframeSeries` drops the unfinished trailing bucket and records, for every higher bar, the **execution index
at which it closed**. An unfinished higher-timeframe bar's high and low keep moving as the execution series
advances, so treating one as final — or reading a finished one before the execution series reached its close — is a
direct look-ahead. Detectors receive `closedPrefix(executionIndex)` rather than filtering for themselves, so no
detector can reach a bar the execution series had not yet arrived at.

## 3. Step 3 — what makes a sweep a sweep

Both halves are required:

- **Penetration** — the bar trades beyond the level by at least `minSweepPenetrationFraction`. This is the liquidity
  being collected.
- **Reclaim** — a bar closes back on the original side within `maxReclaimBars`. This is the proof it was *collected*
  rather than genuinely broken.

Without the reclaim, a sweep and an accepted break are indistinguishable, and the trap the model exists to trade
never happened. A break that closes beyond the level and *stays* there for a bar before returning is explicitly
rejected, however long ago the break began: that is a break with a pullback, which is the opposite signal.

## 4. Liquidity is consumed

**A shelf is swept once within `maxLevelAgeBars`.** Once the stops behind it have been run they are gone, and the shelf is no longer a place
liquidity rests. Without this the same level re-arms on every pullback that touches it: in measurement, removing
consumption inflated sweeps from 297 to 4 943 on the same 12 000 bars — a model firing sixteen times as often as the
one described, on setups that no longer exist.

The memory ends where a level's own life ends. A shelf remembered for good would block its price forever, and would
make old arrows depend on how much history is loaded.

Levels that describe the same shelf are also collapsed before any of this: an MTF swing high, an HTF swing high and
an equal-level cluster routinely land within a tick of each other, and left separate they are three chances for one
sweep to fire without adding a single new place stops actually rest.

## 5. Steps 4 and 5 — entry and risk

Entry modes, strictly ordered — each admits a subset of the one before, which is asserted by test:

| Mode | Waits for | Trade-off |
|---|---|---|
| Reclaim | nothing further | Earliest; takes reclaims that were themselves noise |
| **Retest** (default) | price returns toward the level and holds | Tighter stop; misses entries price never returns for |
| CHOCH + Retest | a change of character first, then the retest | Strongest confirmation; rarest |

Retest depth is measured as a fraction of the sweep leg rather than a fixed distance, so the rule means the same
thing on a two-pip scalp and a fifty-pip swing.

**The stop goes beyond the swept extreme**, because that is the price the market has already proved it rejected.
Anything tighter sits inside the noise the sweep just created. The target is the nearest opposing liquidity price has
not traded through since it was marked, falling back to a fixed multiple when there is none; a setup that cannot reach `minRiskReward` is
rejected rather than taken at a worse price.

## 6. Non-repaint

`analyze()` is a pure function of the closed-bar prefix: run over candles truncated at bar `t`, it returns exactly
what the full-series run reports for bars at or before `t`. Every event carries the bar it became knowable on — the
level, the bias, the sweep, the entry — and each is published on that bar, never on the bar it started forming.

A setup ends as soon as price trades at its stop, so no entry is published after that.

Loading older history does not change arrows further than `2 * maxLevelAgeBars` bars from the first loaded bar. Closer
than that, the levels before the first bar are missing, so arrows there can still change.

Signal identity is `symbol | timeframe | direction | level price | sweep bar | entry bar`: structural facts only, so
recalculation noise or a changed target cannot manufacture a second arrow for one confirmed sweep. On the chart the
same facts are written as times, not bar numbers, because bar numbers move when older history is loaded or the
oldest bars leave the window.

### Arrows on the chart are kept

The chart holds a moving window of bars, so the start of what the engine sees keeps changing. Two rules make sure an
arrow never moves or disappears once it was shown:

1. An arrow is taken only from `settledFromIndex` (`2 * maxLevelAgeBars`) on, where it no longer depends on how much
   older history is loaded. The first bars of the window get no new arrows; the status card says so.
2. Once taken it goes into the signal book (`LiquiditySweepSignalBook`), one per provider, symbol, timeframe and rule
   set, stored in a file. It is drawn from the book for as long as its bar is on the chart, after restarts too.

A signal first seen on the newest closed bar is marked live and, if alerts are on, sends one notification. An alert
for a bar that closed while the app was away is not sent.

## 7. Now, and what the signals did

The engine reports the newest bar, never the past:

| State | Meaning |
|---|---|
| `ENTRY_READY` | A signal confirmed on the newest closed bar |
| `WAIT_ENTRY` | A sweep with the bias has reclaimed; the entry may still form before `expiresAtIndex`, and trading the stop ends it |
| `IN_TRADE` | The newest signal has reached neither stop nor target |
| `BIAS_SET` | Bias known, nothing in progress: hunting a sweep |
| `LEVELS_MARKED` | No higher-timeframe bias yet |

Each signal's outcome is read from the bars after its entry and kept apart from the signal, which never changes.
Doubts go against the trade: a bar that reaches stop and target counts as the stop, a bar that opens beyond the stop
fills at its open, a gap beyond the target is only credited the target, and the entry bar itself is not counted. The
record adds these up in R, before spread and commission. It describes the loaded bars; it is not a forecast.

The record also gives the median stop in percent of price, and the status card turns it into what a round trip
costing 0.10% of price takes from every trade. Results are counted in R while costs are paid on price, so the tighter
the stop, the more of each R the cost eats: against a 0.10% stop, a 0.10% round trip is a whole R.

### Measured once on real data

BTCUSDT spot, 5-minute bars from data.binance.vision, January to December 2025 (105,120 bars), run through this
engine with each configuration below; 15-minute and 1-hour series are resampled from the same bars. "Net" takes 0.10%
of price per round trip off every trade. "First/second half" splits the year to show whether a result holds.

| Series | Configuration | Signals | Reached target | Gross R / trade | Net R / trade | First half | Second half |
|---|---|---|---|---|---|---|---|
| 5m | default (retest, HTF bias) | 869 | 21.4% | +0.06 | −0.86 | +0.19 | −0.08 |
| 5m | HTF and MTF bias agree | 496 | 23.4% | +0.18 | −0.76 | +0.29 | +0.06 |
| 5m | fixed 2R target | 938 | 33.7% | +0.01 | −0.86 | +0.04 | −0.02 |
| 15m | default | 272 | 18.0% | −0.17 | −0.69 | −0.02 | −0.32 |
| 15m | fixed 2R target | 304 | 35.2% | +0.06 | −0.43 | +0.10 | +0.01 |
| 1h | default | 81 | 24.7% | +0.21 | −0.03 | −0.12 | +0.48 |
| 1h | reclaim entry | 148 | 18.9% | +0.34 | −0.02 | +0.01 | +0.64 |

What this says: on one year of one market, before costs the model is near break-even on 5m and 15m, with results
that change sign between halves; after a 0.10% round trip it loses on every series tried, because its stops are a
small fraction of price. No configuration was tuned on these numbers, and none of them is a promise for another
market or year. Read the record the app shows for the market and timeframe in front of you.

## 8. Master AI

`LiquiditySweepAgent` runs this engine with the chart's settings on closed bars only and reports to the agent
orchestrator. A signal on the newest closed bar, a signal entered within the entry window that is still open, or a
setup waiting for its entry votes for its direction with the `LIQUIDITY_SWEEP` and `SWEEP` tags, which the Master
Decision Engine counts as its liquidity-sweep confluence. Anything else is neutral, with the status in its narrative.

Its confidence is the record: the share of finished signals that reached their target, with one win and one loss
added, once at least 20 have finished; 50 before that. A waiting setup never counts for more than 50, because its
entry may never come.

## 9. Which numbers are assumptions

These are the values to revisit against the source document. All are settings.

| Parameter | Default | Basis |
|---|---|---|
| Timeframe ladder | two steps up | Assumption |
| `minSweepPenetrationFraction` | 0.00002 | Assumption |
| `maxReclaimBars` | 3 | Assumption |
| `retestDepthFraction` | 0.5 | Assumption |
| `entryWindowBars` | 12 | Assumption |
| `riskReward` / `minRiskReward` | 2.0 / 1.5 | Assumption |
| `maxActiveLevelsPerSide` | 6 | Assumption |
| `levelClusterFraction` | 0.0004 | Assumption |
| `stopBufferFraction` | 0.0001 | Assumption |
| Settling distance `2 * maxLevelAgeBars` | 1 000 | From the level lifetime and shelf memory |
| Agent minimum sample | 20 finished signals | Assumption |
| Step order, sweep-and-reclaim, stop behind the extreme | — | **From the source summary** |
