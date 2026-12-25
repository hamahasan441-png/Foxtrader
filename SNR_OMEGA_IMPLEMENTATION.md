# SNR OMEGA: implementation

SNR OMEGA is FoxTrader's support and resistance engine. It finds zones, follows what price does at them, records predictions before the outcome is known, and confirms setups on closed candles. It runs entirely on the phone. It needs no backend, no language model and no Python.

**Read this first.** The frozen default was tested once on 18 months of XAUUSD M5 it had never seen. It showed **no edge**: 70 trades, average −0.039 R after costs, 95% interval −0.355 R to +0.291 R. The app says so next to every signal. Details: [SNR_OMEGA_VALIDATION.md](SNR_OMEGA_VALIDATION.md).

## 1. Missing dependency: the SNRZ Master Class PDF

The mission names the "SNRZ Master Class 2026" PDF as the authority for the textbook patterns. It was not supplied and is not in the repository. No definition was guessed.

`SnrzRulebook.kt` lists all 14 terms as `SOURCE_MISSING`. The panel says they are not detected.

| Textbook term | Status | Nearest generic behaviour (not a definition of the term) |
|---|---|---|
| Trend SNR, PO2, PO2 Inversion, SRR, RSS, GAP | Not implemented | None |
| Valid Support, Valid Resistance | Not implemented | Swing zone with confirmed displacement |
| Valid Inversion | Not implemented | Accepted break followed by departure |
| SBR, RBS | Not implemented | Broken support → resistance, broken resistance → support |
| Fresh, Tested, Failed zone | Not implemented | Never revisited; at least one encounter; accepted closes beyond the far edge |

To add one: enter its page and definition in the rulebook, add its detector to `SnrOmegaSession.discover`, add positive and negative tests, and raise `SNR_OMEGA_ENGINE_VERSION`. The holdout result then no longer applies, and the app shows "Not validated here" by itself.

## 2. Architecture audit

What existed and how it was used:

| Existing part | Finding | Decision |
|---|---|---|
| `SupportResistanceDetector` | A drawing aid. It clusters pivots over the whole visible window, so old zones change as bars arrive | Left untouched as the simple S/R overlay. Not used for signals |
| `SignalFusionEngine`, `SignalEvidenceReducer` | One place that combines LiTX, LiT, SMS and SMT and removes correlated votes | Extended. SNR OMEGA is listed as evidence with no vote |
| Master Decision, risk and psychology vetoes | Decide and block | Unchanged. SNR OMEGA reads the veto; it cannot influence it |
| `ConfirmedBarPolicy`, `SignalSeriesIntegrity`, `SignalIdentity` | Closed-bar, series and identity rules | Reused |
| `MarketRepository.loadOlderCandles` | Pages history from the selected provider | Reused for deep history |
| Backtest Lab | Runs any strategy function, next-bar-open fills | Reused. SNR OMEGA gets deeper history and its own cost assumption |
| Room v10 | Handwritten migrations | Migration 10 → 11 adds tables only |

The README mentions `SignalPipeline` and `MultiTimeframeAnalysisUseCase`. Neither exists in the source. Their place in the mission is taken by the fusion engine and by the higher-timeframe series inside the engine.

### One engine

```
closed candles ─► SnrOmegaSession (append one bar at a time)
                    ├─ SnrSeries         swings, ATR, trend; higher timeframes built from the same bars
                    ├─ ZoneTrack         lifecycle, encounters, reactions
                    ├─ SnrFeatureReader  approach / contact / context features
                    ├─ SnrEvidence       score and calibrated probability book
                    └─ SnrSignalDesk     setups, gates, results
                    ▼
              SnrOmegaAnalysis (immutable)
   chart · replay · scanner · Backtest Lab · fusion audit · AI note · alerts · Room
```

`SnrOmegaEngine` wraps the session. It continues the previous fold when the candle list only grew, and starts again otherwise. Both give the same answer, and tests compare them.

The 12 functional modules of the mission map to this code:

| Module | Where |
|---|---|
| 1 SNRZ pattern recognition | `SnrzRulebook` (blocked, see section 1) |
| 2 Zone discovery | `SnrSeries`, `SnrOmegaSession.discover/propose/confirmCandidates` |
| 3 Zone strength | `SnrOmegaSession.strengthOf` |
| 4 Lifecycle | `SnrLifecycle`, `SnrZoneTrack`, `advanceZone`, `retire` |
| 5 Multi-timeframe structure | Higher-timeframe series in `SnrSeries`, `SnrLadder` |
| 6 Liquidity context | Resting swing distance, sweep and reclaim. Price only, no order flow |
| 7 Pre-arrival pressure | `recordApproach`, approach features |
| 8 Momentum and volatility | `SnrFeatureReader` |
| 9 Breakout | `readBreak`, `followBreak`, `SnrSignalDesk.breakout` |
| 10 Reversal | `SnrSignalDesk.reversal` |
| 11 Confirmation and risk | `SnrSignalDesk.propose`, `SnrExecutionGate` |
| 12 Research and learning | `SnrCalibrationBook`, `SnrLabReport`, `SnrModelRegistry`, research harness |

## 3. Zone rules

All distances use ATR (plain average of the true range over 14 bars). "Near" is the edge price arrives at, "far" is the other edge.

| Step | Rule |
|---|---|
| Swing | An extreme with 3 closed bars on each side. Known only when the third bar after it closes |
| Band | From the extreme to the candle body, limited to 0.15–0.80 ATR of the swing's timeframe |
| Candidate → confirmed | Price moved ≥ 1.0 ATR (swing timeframe) away **and** closed ≥ 0.75 ATR (chart timeframe) clear of the near edge, within 12 swing-timeframe bars |
| One band, one zone | ≥ 50% overlap on the same side is one zone. Drawn bounds never move. A higher timeframe takes over; a lower one is recorded as confluence |
| Encounter | Begins when a bar touches the near edge. Ends when a close is 0.75 ATR away. Everything between is one encounter |
| Break | 2 closes ≥ 0.10 ATR beyond the far edge, or 1 close ≥ 0.75 ATR beyond. A wick is never a break |
| Flip | After a break, a close 0.75 ATR away creates the flipped zone. A close back above the near edge cancels it |
| Retirement | 400 swing-timeframe bars, 8 encounters, or more than 60 live zones |

On M5, zones come from H4 and D1. H4 and D1 candles are built from the M5 bars; one is used only after it has closed.

**Lifecycle.** CANDIDATE → CONFIRMED → FRESH → TESTED ⇄ STRENGTHENING / WEAKENING / CRITICAL / BREAK_PENDING → BROKEN → INVERTED or EXPIRED. `SnrLifecycle.allowedNext` lists every legal step, and the tracker refuses any other. Between the far edge and the 0.10 ATR buffer the state holds, so price on the line cannot make it flicker.

**Identity.** `provider:symbol:timeframe:originTimeframe:role:originTimestamp:generation`. The same candles give the same ids on every device.

## 4. Mathematical feature specification

`s` is +1 at support and −1 at resistance. ε prevents division by zero.

| Feature | Formula |
|---|---|
| Reaction | R = best move away from the near edge within 24 bars / ATR at the encounter |
| Reaction decay | D = 1 − R_latest / max(R_first, 0.10), limited to −1…1; unknown with fewer than two reactions |
| Efficiency | E = \|net move\| / Σ\|bar moves\| over 12 bars |
| Velocity | V = move toward the zone / (12 × ATR) |
| Acceleration | Velocity of the last 3 bars − velocity of the 3 before |
| Penetration | P = depth past the near edge / ATR at the encounter |
| Compression | Least-squares slope of bar range and of the capping extremes over the last 12 closed bars |
| Pullback decay | 1 − newest pullback / max(older pullback, 0.10 ATR) |
| Loitering | Share of the last 24 bars within 1 ATR of the zone |
| Volatility rank | Share of the last 500 ATR values below the current one; unknown under 100 values |
| Opposing distance | Distance to the nearest zone on the other side / ATR |
| Tick volume ratio | Volume / mean of the 12 bars before. A tick count, never called order flow. Unknown when the provider sends none |

An unknown value is `NaN` and is left out. It is never replaced by a neutral number. Contact features (wick, close location, closes beyond, sweep, time inside) are a separate type and are `null` before contact, so they cannot leak into a pre-arrival prediction.

**Score.** Factor pushes in −1…1 times fixed weights (`SnrEvidence`), reported as breakout pressure and reversal evidence, 0–100. They do not add up to 100. They are scores and the app never shows them with a percent sign.

**Probability.** Barriers are 1 ATR outside each edge, first touch wins, 48 bars at most.

- The anchor is the chance that a random walk from the current price touches the hold barrier first: `(price − fail) / (hold − fail)`.
- The anchor is corrected by this series' own finished encounters, shrunk with a prior weight of 100.
- P(break) + P(hold) + P(unresolved) = 1. A 95% Wilson interval is attached.
- Before 60 similar finished cases the app shows only the score.
- One bar touching both barriers is AMBIGUOUS and counts as UNRESOLVED.

**Stages.** 3, 2 and 1 ATR before arrival, contact, and 3 bars after contact. Each is an immutable snapshot stored with its time, features and versions.

## 5. Signals

| Setup | Entry | Default |
|---|---|---|
| Support reversal BUY, resistance reversal SELL | Closed bar back out of the zone, closing in its top 40%, beyond the two bars before it | On |
| Resistance breakout BUY, support breakout SELL | First retest of the flipped zone holds | On |
| Same, on acceptance | The bar that completes the break | Off |

Stop: 0.25 ATR beyond the zone or the encounter's extreme. Target: 2 R, shortened to end 0.10 ATR before the next opposing zone.

Refusals have names, are counted, and are shown as the WAIT reason: warm-up, data gap, no encounter, no rejection, no structure response, too late (12 bars), score under 55, stop wider than 8 ATR, less than 1.3 R of room, opposite setups on one bar, duplicate, under 6 bars after the last signal.

**Three levels.** *Early warning*: price is near a zone; no direction is given. *Setup*: confirmed on a closed bar. *Executable*: also fresh data, a known and acceptable spread, and no risk veto. No bid/ask feed reaches the chart, so the spread is unknown and the normal best level is **Setup**. Nothing in SNR OMEGA places an order or prepares one.

**Alerts.** Off by default. An alert needs all of: a live frame, a bar that just closed, a completed veto check for that same bar, and a one-time claim in the database. The claim is written before the alert, so a crash can lose an alert but never repeat one.

## 6. Integration

| Part | What it does with SNR OMEGA |
|---|---|
| Chart | `SnrOmegaCoordinator.live`. Zones, stops, targets and results in `SnrOmegaLayer`. Tap a zone for its evidence |
| Replay | Same engine on the bars replay has shown. Cannot store or alert: `commit` accepts live frames only |
| Deep history | `SnrOmegaHistoryProvider`: 8 weeks on M5, starting on a Monday, so a restart finds the same zones. Refuses sample prices and a provider change during a download |
| Fusion | Listed in the audit. `mayVote` is false until a holdout confirms an edge, so it changes no decision |
| AI explanation | One sentence built by `SnrExplanation`. It cannot change the decision |
| Scanner (Strategies) | H1, only while the indicator is on, only a setup on the newest closed bar, shown as `/100` with its validation status |
| Backtest Lab | 1, 3, 6 or 12 months, adjustable cost, optional Master Decision scoring. Every run is stored |
| Settings | In the chart panel, saved with the other preferences. View and alert choices do not trigger a recompute |

**Settings and history.** Each record carries engine, model and configuration version. Changing a setting adds records under a new version and leaves the old ones. Live signals stay on the chart exactly as they were announced.

**Champion and challenger.** The only shipped model is the random-walk anchor with calibration. Two challengers (logistic regression, gradient boosting) failed validation and are not in the app. `SnrModelRegistry` ties the validation claim to one exact engine, model, configuration, symbol and timeframe; there is no switch to override it.

## 7. Database migration 10 → 11

Eight new tables and their indices. No existing table is read, changed or dropped, and no destructive fallback exists.

| Table | Content | Rule |
|---|---|---|
| `snr_zones` | Zone history | Updated while the zone lives |
| `snr_encounters` | One row per visit | Unique per zone and ordinal |
| `snr_snapshots`, `snr_outcomes` | Predictions, and what followed | Insert only |
| `snr_signals` | LIVE or HISTORICAL, with `alertedAt` | Key: provider, symbol, timeframe, time, direction, model, configuration |
| `snr_signal_results` | Exit and gross R | Insert only |
| `snr_versions` | Full configuration behind each version | Insert only |
| `snr_reports` | Lab experiments and the shipped holdout | Insert only |

`scripts/verify_room_migrations.py` runs the real SQL from version 1 to 11 and compares the result with Room's exported schema. An instrumented test for 10 → 11 was added, but no emulator was available to run it.

## 8. File inventory

**New, main code** (under `app/src/main/java/com/foxtrader/app/`)
- `domain/usecase/snromega/`: engine, 15 files plus `model/SnrOmegaModels.kt`. No Android imports.
- `domain/repository/SnrOmegaRepository.kt`, `data/repository/SnrOmegaRepositoryImpl.kt`, `data/mapper/SnrOmegaMapper.kt`, `data/local/dao/SnrOmegaDao.kt`, `data/local/entity/SnrOmegaEntities.kt`
- `data/alerts/SnrOmegaAlertNotifier.kt`
- `feature/snromega/presentation/`: `SnrOmegaCoordinator`, `SnrOmegaHistoryProvider`, `SnrOmegaScanner`, `SnrOmegaView`
- `feature/chart/presentation/components/SnrOmegaChartPanel.kt`, `components/layers/SnrOmegaLayer.kt`

**Changed.** `FoxDatabase` and the two DI modules; `ChartSignal`, `SignalIdentity`, `SignalComputer`, `SignalFusionEngine`, `SignalEvidenceReducer`, `AppPreferences`; `ChartViewModel`, `ChartUiState`, `ChartScreen`, `CandleChart`, `IndicatorPanel`, `IndicatorReadiness`, `LiveSignalArchive`, `ChartSignalLayer`; Backtest Lab (3 files); Strategies (3 files); `strings.xml`; `scripts/verify_room_migrations.py`; database schema `11.json`; `app/build.gradle.kts` (more test memory, only when the research harness has a data file); `README.md`.

**Tests.** 16 new test classes (one of them the research harness, skipped without data), 1 changed unit test, 1 extended instrumented test.

## 9. Known limitations

1. The SNRZ textbook patterns are missing (section 1).
2. No edge was found. Only XAUUSD M5 with the default settings was tested out of sample; everything else is untested.
3. No provider sends a historical or live spread to the chart. The live level therefore stops at Setup, and the Lab uses an assumed cost (1.5 basis points, 12 for crypto) that you can change.
4. The random-walk anchor assumes price moves continuously. At a market open with a gap it is less accurate.
5. A fast tick stream can cancel the AI run again and again. The veto then never completes for that bar and no SNR OMEGA alert is sent. The setup is still stored and drawn.
6. Alerts work while the chart runs. There is no background scan for SNR OMEGA.
7. `BacktestEngine` applies its spread to stops only, not to fills, and its default costs are sized for forex. This was so before. SNR OMEGA runs avoid it by charging the whole cost as slippage; other strategies are unchanged.
8. Lab history depends on the provider. A run that gets less than you asked for shows its real first and last day.
9. The chart, panel, gestures, rotation and process death were not tested on a device or emulator.
