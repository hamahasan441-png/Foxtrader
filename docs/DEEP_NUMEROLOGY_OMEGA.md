# Deep Numerology Omega V3 (DN-OMEGA-3.0.0)

Standalone experimental chart study for FoxTrader: **20 numerical engines**, causal
non-repainting signals, historical win/loss display and a real success-rate panel
computed only from stored records. Signals only — nothing here places orders or
sends alerts. Profitability is not claimed and not required.

**V3 (Precision Intelligence) changes the role of the study.** V1 emitted a signal for
every clustered touch. V3 separates discovery from trading decisions: a numerical
level is only a candidate; it becomes a signal only after a closed-candle
confirmation rule, independent-family counting, a zone lifecycle and a strict signal
governor allow it. Validation now requires costs to be recorded, a payoff-based
break-even win rate with a block-bootstrap confidence interval, and an effective
independent sample size. The chart has SMART, PRO and RESEARCH modes and shows the
real data state (never cached as live).

## 1. Files

| Layer | Path |
| --- | --- |
| Domain engines | `app/src/main/java/com/foxtrader/app/domain/usecase/deepnumerology/` |
| `NumerologyCore.kt` | DigitalRoot, ModularArithmetic, ThreeSixNine, Primes, Sequences, GoldenRatio, roundToTick |
| `GannGeometry.kt` | GannSquareOfNine, GannSquareOf144, HexagonalGeometry, DeepGeometry, PriceTimeSquaring, NumericalSymmetry |
| `CycleAnalysis.kt` | HarmonicResonance, FourierEngine, WaveletEngine, FractalMath, PhaseSync, NumericStats |
| `SymbolicRegression.kt` | `NumExpr` AST, `RegressionDataset`, evaluate / score / simplify / mutate / combine / canonical / describe |
| `NumericalEvolution.kt` | evolutionary search with budget, `ExperimentRecord`, holdout evaluation |
| `DeepNumerologyModels.kt` | enums, projections, zones, signals, forecasts, analysis, filters, `NumerologySpec` |
| `DeepNumerologySettings.kt` | settings, `sanitized()`, `parameterHash()`, `EvidenceGate`, `PerformanceStats`, `ForecastStats` |
| `DeepNumerologyCalibration.kt` | `ResonanceScoring`, `NumerologyStats` (Wilson, performance, forecasts, calibration, evidence gate) |
| `DeepNumerologyValidation.kt` | walk-forward, random control, Benjamini–Hochberg, Bonferroni, ablation, persistence baseline, unconditional up rate |
| `DeepNumerologyEngine.kt` | causal scan loop, zone sessions, governor calls, `NumerologyArchive.merge`, resolution |
| `NumerologyIntelligence.kt` (V3) | `EvidenceFamily` counting, `MarketContextEngine`, `ConfirmationRule`, `PriceReaction`, `SignalGovernor`, `ZoneSessionView`, `NumerologyViewFilter` |
| `NumerologyResearchLoop.kt` (V3) | purged walk-forward, Monte Carlo, price-action baseline, promotion gate, `NegativeKnowledgeRegistry`, representation sensitivity |
| `MarketDataState.kt` (V3, `domain/model`) | `MarketDataState` (LIVE/CONNECTING/RECONNECTING/DELAYED/STALE/CACHED/OFFLINE/ERROR) and `MarketDataStateClassifier` (classify, ageMs, ageLabel). The pre-existing `MarketDataFreshness` enum (LIVE/DELAYED/CACHED/SIMULATED) is unchanged for chart legend and strategy context. |
| `DeepNumerologyCodec.kt` | tolerant text codec for signals, forecasts, settings and research registry (V3 fields appended, old lines still decode) |
| `DeepNumerologyResearch.kt` | bounded symbolic research runner (engines 19–20) |
| Storage | `app/src/main/java/com/foxtrader/app/data/deepnumerology/DeepNumerologyStorage.kt` |
| ViewModel | `app/src/main/java/com/foxtrader/app/feature/deepnumerology/presentation/DeepNumerologyViewModel.kt` |
| Chart overlay | `app/src/main/java/com/foxtrader/app/feature/chart/presentation/components/layers/DeepNumerologyLayer.kt` |
| Chart panel | `app/src/main/java/com/foxtrader/app/feature/chart/presentation/components/DeepNumerologyChartPanel.kt` |
| Wiring | `ChartUiState.kt` (`IndicatorToggles.deepNumerology`), `IndicatorPanel.kt`, `IndicatorReadiness.kt` (`ChartStudyId.DEEP_NUMEROLOGY`), `ChartScreen.kt`, `CandleChart.kt` |
| Tests | `app/src/test/java/com/foxtrader/app/domain/usecase/deepnumerology/` (5 classes, 69 tests) and `app/src/test/java/com/foxtrader/app/feature/chart/presentation/DeepNumerologyWiringTest.kt` |

Storage files live in `filesDir/deepnumerology/`:
`archive_<symbol>_<timeframe>_<provider>.txt` (immutable records),
`research_<symbol>_<timeframe>_<provider>.txt` (last experiment registry) and
`negative_<symbol>_<timeframe>_<provider>.txt` (Negative Knowledge Registry: rejected
families, parameter hashes and reasons). Settings live in SharedPreferences
`deep_numerology_settings`.

## 2. Strict non-repainting rules

- **Closed bars only.** The ViewModel uses the shared `ClosedCandleFeed` (real providers
  only; sample/synthetic candles are refused). A bar enters the scan only after it closes.
- **Pivots lag.** A swing pivot at bar `p` becomes an anchor only at bar `p + swingLookback`.
- **Causal context.** Cycle context is rebuilt on a fixed stride (`contextStride`, default 16)
  that depends only on the bar index `t`, never on where the data ends; the heavier fractal
  block refreshes every fourth context step. A unit test checks
  that running on a prefix of the series gives identical projection fields to running on the
  full series for every signal confirmed in the prefix.
- **Immutable first-shown records.** When a bar closes and a zone confirms, the signal's
  zone, engines, score, entry, stop, target, horizon, expiry, costs, parameter hash and
  feature snapshot are frozen in the record (`id = s|symbol|timeframe|confirmationTime|side`).
  Later runs may only add new records or fill the outcome of an open record once; a resolved
  outcome is never replaced (`NumerologyArchive.merge`).
- **Closed-candle confirmation.** A touch during bar `t` is not a signal. The confirmation
  rule is evaluated on the closed bar `t` only, with information available at its close
  (OHLC, ATR, EMA20/50, prior 20-bar high/low, session, spread), and the signal enters at
the close of `t`. A zone discovered on bar `t` cannot be touched or confirmed on `t`.
- **Independent evidence.** Engines are grouped into families (`EvidenceFamily`). Correlated
  formulas (for example Gann Square of 9 and Square of 144, or the cycle engines) count as
  one family. A zone needs at least 2 families and 2 engines; convergence uses families.
- **Forecasts are recorded before the outcome.** A later version is a new record; the
  original forecast keeps its fields.
- **Resolution is conservative.**
  - Same-bar stop and target → stop first.
  - Gap through stop → filled at the bar open.
  - Gap through target → filled at the bar open (favourable gap capped at target price? no:
    filled at the open, which can exceed the target).
  - Expiry without touch → closed at the horizon close: `EXPIRED_PROFIT`, `EXPIRED_LOSS` or
    `EXPIRED_FLAT`. Zero risk → `VOID`.
  - Costs: spread and commission (price units, round trip) are subtracted from R to give
    `rNet`; `rGross` keeps the pre-cost result.
- **Replay safe.** The overlay places everything by candle timestamp and draws only records
  confirmed at or before the last chart candle; future cycle windows are hidden while an
  older chart moment is shown.
- **Live vs backtest.** Signals first seen on the newest closed bar are `LIVE`; the rest are
  `HISTORICAL_BACKTEST`. The archive keeps the original kind; both are counted and shown
  separately.

## 3. The 20 engines — formulas and status

Ticks: `tick = tickSize` when set, otherwise `max(ATR(14)/144, price × 1e-7)`; every price
projection is rounded to the tick grid. `unit = 0.25 × ATR(14)` unless stated. Each engine
projects levels from confirmed swing anchors (latest low pivots project up, latest high
pivots project down).

| ID | Engine | Formula used for projections | Status |
| --- | --- | --- | --- |
| G01 | Gann Square of 9 | `P(θ) = (√P0 ± θ/180)²`, θ ∈ {22.5, 45, 67.5, 90, 135, 180, 225, 270, 360}° | Implemented, unit-tested, experimental |
| G02 | Gann Square of 144 | `P(k) = (√P0 ± k/72)²`; cells {12, 24, 48, 96, 120}. Cells 36/72/144 are excluded because they duplicate G01 angles 90/180/360° and would double-count convergence | Implemented, unit-tested, experimental |
| G03 | Hexagonal geometry | Centred hexagonal numbers `H(n)=3n(n−1)+1` at `P0 ± H(n)·unit`, n=1..4, plus 60°/120° Square-of-Nine projections | Implemented, unit-tested, experimental |
| G04 | Fibonacci | Retracements 0.236, 0.382, 0.5, 0.618, 0.786 of the latest confirmed swing leg; extensions 1.272, 1.618, 2.0, 2.618 both ways | Implemented, unit-tested, experimental |
| G05 | Lucas numbers | Lucas values 4, 7, 11, 18, 29, 47 at `P0 ± L·unit` | Implemented, unit-tested, experimental |
| G06 | Digital root | Tick indices near the anchor whose decimal digital root is 3, 6 or 9 (first 4 each side) | Implemented, unit-tested, experimental |
| G07 | Modular arithmetic | Tick indices ≡ 0 (mod 144), two levels each side | Implemented, unit-tested, experimental |
| G08 | 3-6-9 | Tick offsets that are multiples of 9 (3 levels) from the anchor | Implemented, unit-tested, experimental |
| G09 | Prime numbers | Prime tick offsets on a `ATR/8` grid | Implemented, unit-tested, experimental |
| G10 | Golden ratio | `P0 · φ^k`, k ∈ {−3..3} appropriate to the side; φ = (1+√5)/2 | Implemented, unit-tested, experimental |
| G11 | Deep geometry | Logarithmic spiral `P0·exp(bθ)`, `b = ln φ / (π/2)` (φ per quarter turn, 4 steps/turn), triangular and pentagonal number levels | Implemented, unit-tested, experimental |
| G12 | Harmonic resonance | Autocorrelation period on log closes (window 64–512), harmonic least-squares fit, coherence and stability, simple-ratio match. Cycle context only (no price levels) | Implemented, unit-tested, experimental |
| G13 | Fourier | Radix-2 FFT on log closes, peaks ≥ 3× median power, dominant period, spectral entropy. Cycle context only | Implemented, unit-tested, experimental |
| G14 | Wavelets | Multi-level detail decomposition of returns (4 levels, max 5), cross-scale energy ratio, transient when |z| ≥ 2.0. Cycle context only | Implemented, unit-tested, experimental |
| G15 | Fractal mathematics | Variance Hurst (max lag 64) with CI, R/S Hurst on returns, box-counting dimension, generalised Hurst, multifractal width, recurrence rate. Cycle context only | Implemented, unit-tested, experimental |
| G16 | Phase synchronisation | Analytic signal phase, price–cycle phase-locking value over 64 bars, circular coherence; aligned when lock ≥ 0.6 and phase difference is small. Cycle context only | Implemented, unit-tested, experimental |
| G17 | Price-time squaring | Bar index on the diagonal of the anchor range: `P0 ± (i − p)·(range/duration)`, plus 1× range and forward diagonal intersections | Implemented, unit-tested, experimental |
| G18 | Numerical symmetry | Reflection around the swing midpoint `2·axis − P0` and equal-leg repeat `P0 ± leg` | Implemented, unit-tested, experimental |
| G19 | Symbolic regression | Expression-tree search (add, sub, mul, div, lag, sin, cos, abs, log, min, max, constants) on causal features | Implemented, unit-tested, **research only**, off by default |
| G20 | Numerical evolution | Population search with tournament selection, mutation, crossover, complexity penalty and budget on the same grammar | Implemented, unit-tested, **research only**, off by default |

Status words used strictly:

- **Implemented** — code exists and runs.
- **Unit-tested** — deterministic unit tests pass on synthetic fixtures.
- **Experimental** — default state of engines 01–18. It produces chart signals and records
  but is not claimed to have predictive edge.
- **Validated** — an engine reaches this only after the evidence gate below passes on real
  stored records. **No engine has reached validated.**
- **Research only** — engines 19–20 never contribute to zones, signals or watches.
- **Rejected** — none removed. **Blocked** — real-market validation is blocked in this
  environment (no live provider history was downloaded; synthetic fixtures are not
  evidence), and visual UI review has not been done.

## 4. Scoring, zones and signals

**Resonance score (0–100, NOT a probability):**

```
score = 100 × (0.45·convergence + 0.25·reliability + 0.15·phaseAlignment + 0.15·stability)
convergence    = 1 − exp(−distinctEngines / 2.5)        (1→0.33, 2→0.55, 3→0.70, 4→0.80, 5→0.86)
reliability    = (wins + 2.5) / (resolved + 5)           beta-shrunk; 0.5 with no history
phaseAlignment = 1 when phase aligned; else 0.6 × 0.5·(cycleLock + scaleLock)
stability      = clamp(1 − halfSpreadAtr / (2·toleranceAtr), 0, 1)
```

**Zones (V3 adaptive clustering).** All enabled-engine projections are sorted by price and
clustered greedily while the gap stays within `2 × tolerance`, `tolerance =
max(zoneToleranceAtr × ATR, 2 × tick)` (default 0.22 ATR). A zone is kept when the cluster
has at least **2 distinct engines in at least `minFamiliesPerZone` (default 2) independent
families** (maximum 14 zones per bar). Each zone is a persistent `ZoneSession` with a
stable id, first-seen bar/time, ATR-normalised centre and width, touch count, rejection
count, freshness score (1 at discovery, decays with age), lifecycle state and state
reason. A session is re-matched only to the nearest session of the same family set within
tolerance, so a drifting ATR no longer creates new zones every bar. Expiry after
`zoneExpiryBars` bars without a touch, invalidation after `invalidateBufferAtr` × ATR of
sustained closes beyond the zone, and maximum age `maxZoneAgeBars`. Only live, non-terminal
zones are exposed. Lifecycle:
`DISCOVERED → WATCHING → TOUCHED → CONFIRMED → VALIDATED → TRIGGERED → RESOLVED`, with
alternative terminals `REJECTED`, `INVALIDATED`, `EXPIRED`, `CONFLICTED`.

**Price reaction confirmation (V3).** For a qualifying zone (score ≥ `minResonanceScore`
default 52, fresh, not terminal, touched):

| Rule (`confirmationRule`, default REJECTION) | SUPPORT → BUY at close of bar `t` | RESISTANCE → SELL at close of bar `t` |
| --- | --- | --- |
| TOUCH_CLOSE | low ≤ zone high and close > zone high | high ≥ zone low and close < zone low |
| REJECTION | touch and close back above zone high and close ≥ open | touch and close back below zone low and close ≤ open |
| SWEEP_RECLAIM | low < zone low and close > zone high (stop run then reclaim) | high > zone high and close < zone low |
| DISPLACEMENT | touch and close above zone high and body ≥ 1.2 × ATR | touch and close below zone low and body ≥ 1.2 × ATR |

**Signal Governor (V3).** Deterministic rules, in order: one open signal per zone; at most
`maxOpenSignals` (default 2); no opposing open signal unless `allowHedge` (default false);
minimum bars between signals `minSignalSeparationBars` (default 3); entry must be at least
`minSignalSeparationAtr` × ATR from the last entry; the zone must have completed a genuine
reset after its last resolution (price moved `resetDistanceAtr` × ATR away); zone cooldown
`cooldownBars` after a win (default `horizonBars`) and `lossCooldownMultiplier` × that after
a loss (default 1.5); spread above `maxSpreadAtr` × ATR is rejected; data age above the
freshness limit is rejected; a recent blocked candidate with the same zone and direction
is not repeated (no refresh duplicates). Attempts and block reasons are counted in
`analysis.governor` (`GovernorStats`). Entry = confirmation close. Stop = beyond the zone
and the confirmation bar extreme, plus `stopBufferAtr × ATR` (default 0.25 ATR). Target =
`entry ± targetR × risk` (default 1.5R). Expiry = confirmation close + `horizonBars` bars
(default 24). If every engine in the zone currently passes the evidence gate, the signal
is created as `VALIDATED_SIGNAL`; otherwise `CONFIRMATION`. Costs include spread,
commission and slippage (`costPerUnit = spread + commission + slippage`).

**State machine.** `PROJECTED → WATCHING → INTERACTION → CONFIRMATION → VALIDATED_SIGNAL → RESOLVED`.
Watches at the newest closed bar are PROJECTED (within 1 ATR of the zone), INTERACTION
(the bar overlaps the zone), or WATCHING. A forecast starts at PROJECTED; on touch it
records the reaction direction; on expiry without touch it is resolved as missed. Only
`VALIDATED_SIGNAL` can follow the evidence gate; an engine starts experimental.

**Outcomes and display.** All confirmed signals are stored, wins and losses: green BUY /
red SELL arrows, ✓ win, ✗ loss, ◇ expired (distinct hollow diamond with sign), ○ open,
— void. Win rate = wins / (wins + losses) only. Expired, void and unresolved counts are
shown separately and excluded from win rate. Ambigous intrabar SL/TP is resolved stop-first;
zero-risk setups are VOID.

## 5. Forecasts and calibration

Each zone near price (within 2 ATR, score above threshold) records at most one forecast per
zone session before confirmation, and each confirmed signal records its paired forecast
(maximum 2 new forecasts per bar; the archive compacts forecasts to the newest
`MAX_FORECASTS_RETAINED = 4000` plus all unresolved ones): zone interval, earliest/latest
interaction bar close, direction bias, uncertainty (ATR half-width + 0.25), supporting
sample, parameter hash and record kind. Probabilities are computed at most once per bar
and only when a record needs them. Resolution: touch → `interacted = true` with reaction
direction; expiry → `interacted = false`.

Probabilities are shown **only** when the in-run resolved sample is at least
`MIN_CALIBRATION_SAMPLE = 10` (resolved forecasts for interaction/up/down probabilities;
closed signals of the same direction for continuation). Below that they are `null` and the
panel shows `n=<sample>` instead. Forecast metrics recomputed from records: interaction
rate, directional accuracy, Brier score, expected calibration error over 5 equal-width
bins, timing error in bars, zone projection error in ATR, false non-profit rate.

## 6. Evidence gate: experimental → validated

Computed per engine from immutable resolved records only (including all engines in each
signal's zone, losses included):

1. Costs must be recorded: if `requireCosts` (default **true**) the combined spread +
   commission + slippage must be > 0, otherwise the gate refuses ("costs not recorded").
2. Resolved records ≥ `minSamplesForValidation` (default **30**) and binary wins+losses ≥ 30.
3. Payoff-based break-even win rate: `BE = avgLoss / (avgWin + avgLoss)` on **net** R
   (defaults to 0 when there are no losses). The required win rate is
   `max(BE, minWinRateLowerBound)` (default floor 0.0 — no universal 50%).
4. 95% Wilson score lower bound of win rate ≥ required win rate.
5. Mean net R ≥ `max(minExpectancyR, 0)` and the lower bound of a deterministic moving-block
   bootstrap 95% CI of mean net R > 0 (20-day block length scaled to sample, 400 resamples).
6. Effective independent sample size (serial-dependence adjusted, `n_eff = n·(1−ρ)/(1+ρ)`
   with lag-1 autocorrelation of net R clamped to [−0.5, 0.95]) is reported; payoff gate
   uses the Wilson lower bound with `n_eff` as effective sample.

If evidence is insufficient the signal stays `CONFIRMATION` (experimental). Confidence is
never fabricated: the panel shows the Wilson interval, n, n_eff, break-even win rate and
the net expectancy CI. `NumerologyStats.evaluateGate` returns reason strings such as
"needs 30", "lower bound" and "Disabled".

During the online scan, only signals resolved **earlier in the same run** are counted.
Validation and benchmark routines live in `DeepNumerologyValidation`:
walk-forward (60% in-sample / 40% out-of-sample by confirmation time, robust only when the
out-of-sample slice has enough binary outcomes, non-negative expectancy and profit factor
≥ 1 or no losses), random control angles, Benjamini–Hochberg and Bonferroni corrections,
ablation (`Δ` score without one engine), persistence baseline (no-change forecast) and
unconditional up rate. These are measurement tools; passing them does not make a result a
recommendation.

## 7. Symbolic research (engines 19–20)

- Off by default (`researchEnabled = false`). Toggled in the panel.
- Causal features: `ret1` (last return), `sin20`, `cos20` (time phase), `dev5` (deviation
  from 5-bar mean / close), `dr9` (digital root of bar index / 9), `range` ((high−low)/close).
  Target: next-bar return, warmup 26 bars. Chronological split 60% train / 20% validation /
  20% holdout.
- Budget defaults: population 20, 6 generations, 240 evaluations, 800 ms, ≤ 360 bars,
  ≤ 3 runs per session, fixed seed 20260101. Runs on the IO dispatcher only and never blocks
  inference. The holdout is read once after selection and never used to choose a champion.
- Experiment registry: every accepted or rejected candidate is a record with id, formula,
  generation, seed, dataset hash, train/validation scores, baseline (0.0), accepted flag,
  reason and timestamp. Last report is saved per symbol/timeframe/provider. Reloaded reports
  keep formula, scores and records; the parsed expression tree (`gene`) is rebuilt only by a
  new run.
- Research output never enters zones, signals, watches or gated validation.

## 8. Chart integration

- Chip **Deep Numerology (20 engines)** in the indicator panel. Toggle field
  `IndicatorToggles.deepNumerology` (default `false`), readiness `ChartStudyId.DEEP_NUMEROLOGY`
  (time bars only; M1–D1). Any other timeframe shows an explanatory message.
- **Display modes (V3):** enum names are kept for stored-settings compatibility:
  `SMART` (label SMART), `GEOMETRY` (label **PRO**) and `DEEP_X_RAY` (label **RESEARCH**).
  - **SMART (default)** — only validated BUY/SELL arrows (and open trades), only active
    support/resistance zones, boxes only for open trades, capped at 12 latest visible
    records. Experimental and rejected history is hidden. A "Live signals paused" tag is
    drawn when the data state is not actionable.
  - **PRO (enum `GEOMETRY`)** — validated history, zones, outcome markers, entry/SL/TP lines for the open
    trade and the latest 40 visible records; rejected signals are filtered out.
  - **RESEARCH (enum `DEEP_X_RAY`)** — all records including rejected and experimental candidates, with the
    statistical sections (per-engine status, ablation, research log, governor counters,
    forecasts, calibration, negative knowledge) and a filter toggle for rejected records;
    capped at 60 visible records per viewport.
- **Viewport culling.** `DeepNumerologyLayer` uses a binary search to the visible timestamp
  range plus a minimum-pixels-per-signal spacing test, so panning a long history does not
  draw thousands of labels. Labels are collision-skipped by the shared `drawLabels` helper.
- **Data state.** The ViewModel stores `HighWinSource.state` (`MarketDataState`),
  `lastUpdateMs` and `actionable`; the panel header shows the real state and data age (for
  example "LIVE · 12s", "CACHED · 4m") and the chart overlay pauses actionable drawing when
  `source.actionable` is false (`DeepNumerologyAnalysis` passed with
  `deepNumerologyActionable = false`). Cached, stale or offline data is never labelled live.
- Panel: compact header with data state, live watches, open signal with live R (only when
  actionable), compact gross/net/break-even/n_eff, expanded sections for display, real
  results with filters, forecast accuracy and calibration bins, cycle/phase context, active
  zones with lifecycle state, signal list with pagination ("Show more"), 20-engine status
  and ablation, research log, negative knowledge, governor counters, settings (horizon,
  target, stop buffer, zone width, min score, spread, commission, slippage, max spread ATR,
  require costs, confirmation rule, cooldown, loss cooldown multiplier, max open, min
  families, research budget and seed) and info. Cost warning is shown while spread,
  commission and slippage are all 0.
- ViewModel loads closed candles for the chart symbol **and chart timeframe** via
  `ClosedCandleFeed`, recalculates on each new closed candle and on settings changes, saves
  archive and research records (archive is loaded once per run and written only when its
  content key changes), and recalculates with `preferLiveKind = state.actionable`.

## 9. V3 research loop (`NumerologyResearchLoop`)

These functions are pure and deterministic (seedable), callable from tests, research or a
future UI job. They do not trade or emit signals.

- `purgedWalkForward(signals, barMs, folds, embargoBars, minSamples)` — chronological folds
  over resolved signals; training labels whose outcome window overlaps the test start, plus
  `embargoBars`, are purged. Returns per-fold train/purged/OOS counts and an OOS report
  with a `robust` flag (enough OOS outcomes, positive expectancy, profit factor ≥ 1, and
  effective sample ≥ half of `minSamples`).
- `monteCarlo(signals, iterations, seed)` — trade-order bootstrap of net R: mean, 5%/95%
  quantiles, worst drawdown and risk of a negative mean.
- `priceActionBaseline(signals)` — compares the numerology mean net R with a matched
  always-long / always-short price-action baseline on the same records; returns the
  incremental contribution of the numerical layer.
- `shouldPromote(report, maxPValue)` — champion/challenger rule combining OOS robustness,
  Monte Carlo sign and multiple-testing corrected significance.
- `NegativeKnowledgeRegistry` — records rejected families/parameter hashes with reasons,
  persists to `negative_<symbol>_<timeframe>_<provider>.txt`, and makes `isRejected`
  checks available before a candidate is re-tested.
- `representationSensitivity(signals, tick)` — re-evaluates entry/stop/target rounding and
  pip/point representation shifts to show whether an apparent edge survives a change of
  price representation.
- `ablate` in `DeepNumerologyValidation` now removes whole independent families, so a
  correlated formula's removal gives a delta of zero.

## 10. Reproducibility and verification record (V3)

### 10.1 Standalone domain verification

Kotlin 2.0.20, JDK 17, JUnit 4.13.2, compiling `Candle.kt`, `MarketDataState.kt`, all
`domain/usecase/deepnumerology/*.kt` and the 5 domain test classes:

```
kotlinc -jvm-target 17 -cp junit.jar:hamcrest.jar:kotlinx-serialization-core.jar -d out \
  com/foxtrader/app/domain/model/Candle.kt \
  com/foxtrader/app/domain/model/MarketDataState.kt \
  app/src/main/java/com/foxtrader/app/domain/usecase/deepnumerology/*.kt \
  app/src/test/java/com/foxtrader/app/domain/usecase/deepnumerology/*.kt
java -cp out:junit.jar:hamcrest.jar:kotlinx-serialization-core.jar org.junit.runner.JUnitCore \
  ...NumerologyMathTest ...DeepNumerologyEngineTest ...DeepNumerologyStatsAndResearchTest \
  ...DeepNumerologyCodecAndResearchTest ...DeepNumerologyV3Test
```

Result: **69 tests, 0 failures** (`NumerologyMathTest` 18, `DeepNumerologyEngineTest` 17,
`DeepNumerologyStatsAndResearchTest` 14, `DeepNumerologyCodecAndResearchTest` 6,
`DeepNumerologyV3Test` 14). Two existing test fixtures were deliberately adapted to V3
rules: `DeepNumerologyStatsAndResearchTest.sig()` now records a spread (the gate refuses
uncosted signals), and `DeepNumerologyEngineTest.archiveMerge...` marks the newest
unresolved record explicitly as open because the V3 governor does not confirm a signal on
the last bar.

The new V3 tests cover: evidence families and independent-family counting; the four
confirmation rules (positive and negative cases); the governor (one open per zone, max
open, opposing conflict, separation, reset re-entry, win/loss cooldown, spread rejection,
stale data rejection, refresh duplicate prevention, deterministic decisions); cost-aware
payoff gate (break-even, Wilson lower bound, block bootstrap, costs-not-recorded,
insufficient sample); serial-dependence effective sample and bootstrap determinism; purged
walk-forward label exclusion and embargo; Monte Carlo, price-action baseline and promotion
rule; representation sensitivity; engine invariants over a 900-bar synthetic fixture
(unique ids, no duplicates, no opposing open trades, per-zone/max-open limits, blocked
reasons, observable zones, age/touch invariants, forecast archive bound, replay
determinism, archive merge idempotence, no validated signals without costs, refresh
idempotence); SMART/PRO/RESEARCH filters; the live data state classifier and age labels;
V3 codec round trip and legacy decode of old signal/settings lines.

### 10.2 Android verification (this upgrade)

Toolchain installed for this check: Temurin JDK 17, Android SDK command-line tools,
platform `android-36`, build-tools 35.0.0/34.0.0, Gradle 8.9 (wrapper), Kotlin 2.0.20.

- `./gradlew :app:compileDebugKotlin -x lint` — **BUILD SUCCESSFUL**. The first run exposed
  one real conflict (the new freshness helper reused the existing `MarketDataFreshness`
  name); the helper was renamed to `MarketDataStateClassifier` and the full app debug
  Kotlin compile then passed.
- `./gradlew :app:testDebugUnitTest` (filters: `...usecase.deepnumerology.*`,
  `...DeepNumerologyWiringTest`, `...MarketDataFreshnessResolverTest`, `...feature.highwin.*`)
  — **84 tests, 0 failures, 0 errors**: `NumerologyMathTest` 18, `DeepNumerologyEngineTest`
  17, `DeepNumerologyStatsAndResearchTest` 14, `DeepNumerologyCodecAndResearchTest` 6,
  `DeepNumerologyV3Test` 14, `DeepNumerologyWiringTest` 5, `MarketDataFreshnessResolverTest`
  4, `HighWinViewModelTest` 6. With the default JaCoCo coverage verification attached, that
  filtered run fails the project-wide coverage thresholds (0.16 < 0.25 domain, 0.00 < 0.25
  chart) because only a subset of tests ran; rerunning the same test task with
  `-x jacocoDomainCoverageVerification -x jacocoChartCoverageVerification` gives
  **BUILD SUCCESSFUL**.
- Related existing chart tests (`IndicatorReadinessTest` 6, `IndicatorTogglesSuiteTest` 7,
  `ChartUiStateTest` 7) — **20 tests, 0 failures**.
- Final combined re-run after the last edit (display-mode UI labels `GEOMETRY` → "PRO",
  `DEEP_X_RAY` → "RESEARCH", enum names unchanged for stored settings):
  `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest` with all filters above and
  `-x lint -x jacocoDomainCoverageVerification -x jacocoChartCoverageVerification` —
  **BUILD SUCCESSFUL in 2m 58s, 104 tests, 0 failures, 0 errors**.

Not done in this environment: install and launch on a device/emulator, visual inspection
of the new panel and chart modes, instrumentation tests, real-provider live sessions.

### 10.3 Performance and backtest measurements (same synthetic workload)

Workload: deterministic seeded synthetic candles (geometric random walk with slowly moving
volatility), `n = 6000` bars of 15 minutes, default settings, single JVM, JDK 17, `-Xmx2g`.
The same `Bench.kt` fixture and report code is compiled once against the pre-upgrade
classes and once against V3 classes. Numbers are single-run wall times on a shared cloud
VM; treat them as indicative, not as device benchmarks.

| Metric (6,000 bars, default settings) | V1 baseline (before) | V3 (after) |
| --- | --- | --- |
| Full scan wall time (first run) | 122,010 ms | 2,588 ms |
| Wall time, other runs (JIT warm / with costs / with previous archive / 100k input capped to 6k) | > 240 s timeout (re-run with costs did not finish) | 2,408–2,940 ms (earlier runs); 2,874–4,650 ms in the final run under heavier VM load |
| Confirmed signals | 7,171 | 551 (−92.3%) |
| Forecasts retained | 40,829 | 2,090 (−94.9%) |
| Archive size | 27,535 KB | 1,738 KB (−93.7%) |
| Wins / losses | 2,510 / 4,307 | 185 / 322 |
| Win rate | 36.82% | 36.49% |
| Expired profit / loss | 235 / 108 | 34 / 9 |
| Gross R (0 costs, as configured) | −458.5 R | −31.4 R |
| Net R (0 costs) | −458.5 R | −31.4 R |
| Net R with costs (spread 0.2, commission 0.1, slippage 0) | not measured (timeout) | −46.1 R (vs −31.4 R gross) |
| Profit factor | 0.894 | 0.903 |
| Max drawdown (R) | 472.97 | 53.72 |
| Max signals in one bar | 2 | 1 |
| Validated engines / signals | 0 | 0 |

Interpretation: V3 removes the pathological growth of signals, forecasts and archive size
on a random-walk-like series and cuts the scan time by roughly 40× on this JVM, but it does
**not** turn the synthetic series into a profitable strategy (win rate 36.5 %, gross and net
R negative). No engine reaches validated status; V3's own tests show the gate refuses
uncosted and thin evidence. A profitable real-market edge is not claimed.

A JVM Flight Recorder profile of V3 pointed to `Primes.sieve` (full scan over a 60k cached
sieve on every projection), string keys in `buildProjections`, an unbounded per-bar
recomputation of probabilities, and `FractalMath.boxCountingDimension` hash collisions;
those were fixed (binary-search slicing, Long keys, per-bar snapshot, mixed box key). The
remaining cost after those fixes is spread across projection building, zone clustering,
session matching and probabilities.

## 11. Limitations

- No real-market validation data was downloaded here: all test evidence is synthetic.
  Win rates, calibration and gates on real symbols must be accumulated from real provider
  history; until then every inference engine stays experimental.
- The 50,000/100,000-candle and long-running-session performance targets were not measured
  as separate runs: the engine caps its scan at `MAX_BARS = 6000`, so larger inputs are
  truncated (the 100k-input probe confirms the cap but does not measure full 50k/100k
  processing). High-frequency tick streams, repeated zoom/pan and instrument switching were
  not benchmarked.
- The live data pipeline (Dukascopy/JForex adapters, tick normalizer, reconnection, backoff,
  heartbeat, gap recovery) was not rebuilt or tested against real providers. Closed-bar
  freshness classification now exists and is wired into the Deep Numerology panel and the
  shared `ClosedCandleFeed`, but the eight-state machine does not yet report
  CONNECTING/RECONNECTING/OFFLINE from the provider layer, and market sessions/exchange
  calendars are not modelled (a closed market looks like STALE).
- The Android resource governor (CPU/RAM/battery/thermal-aware throttling of research) was
  not implemented.
- The background symbolic research runner (engines 19–20) was not connected to the new
  research loop functions (`purgedWalkForward`, Monte Carlo, promotion rule); they exist as
  tested pure functions. Research still runs as before.
- Ambiguous intrabar SL/TP uses the conservative stop-first assumption; tick-level
  resolution is not available.
- No device/emulator visual review of the SMART/PRO/RESEARCH chart modes, panel pagination
  or the paused-state tag was done.
- One working timeframe per run (the chart timeframe); higher-timeframe context is limited
  to the causal 20-bar structure and EMA/ATR context computed on the same series.
- Cycle engines (12–16) give context, phase alignment and cycle windows, not price levels.
- Scores, probabilities and results are descriptive statistics of stored records, not
  trading advice. Signals only: there is no order, alert or broker integration.
