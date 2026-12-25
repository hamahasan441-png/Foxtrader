# Deep Numerology Omega (DN-OMEGA-1.0.0)

Standalone experimental chart study for FoxTrader: **20 numerical engines**, causal
non-repainting signals, historical win/loss display and a real success-rate panel
computed only from stored records. Signals only — nothing here places orders or
sends alerts. Profitability is not claimed and not required.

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
| `DeepNumerologyEngine.kt` | causal scan loop, `NumerologyArchive.merge`, resolution |
| `DeepNumerologyCodec.kt` | tolerant text codec for signals, forecasts, settings and research registry |
| `DeepNumerologyResearch.kt` | bounded symbolic research runner (engines 19–20) |
| Storage | `app/src/main/java/com/foxtrader/app/data/deepnumerology/DeepNumerologyStorage.kt` |
| ViewModel | `app/src/main/java/com/foxtrader/app/feature/deepnumerology/presentation/DeepNumerologyViewModel.kt` |
| Chart overlay | `app/src/main/java/com/foxtrader/app/feature/chart/presentation/components/layers/DeepNumerologyLayer.kt` |
| Chart panel | `app/src/main/java/com/foxtrader/app/feature/chart/presentation/components/DeepNumerologyChartPanel.kt` |
| Wiring | `ChartUiState.kt` (`IndicatorToggles.deepNumerology`), `IndicatorPanel.kt`, `IndicatorReadiness.kt` (`ChartStudyId.DEEP_NUMEROLOGY`), `ChartScreen.kt`, `CandleChart.kt` |
| Tests | `app/src/test/java/com/foxtrader/app/domain/usecase/deepnumerology/` (4 classes) and `app/src/test/java/com/foxtrader/app/feature/chart/presentation/DeepNumerologyWiringTest.kt` |

Storage files live in `filesDir/deepnumerology/`:
`archive_<symbol>_<timeframe>_<provider>.txt` (immutable records) and
`research_<symbol>_<timeframe>_<provider>.txt` (last experiment registry). Settings live
in SharedPreferences `deep_numerology_settings`.

## 2. Strict non-repainting rules

- **Closed bars only.** The ViewModel uses the shared `ClosedCandleFeed` (real providers
  only; sample/synthetic candles are refused). A bar enters the scan only after it closes.
- **Pivots lag.** A swing pivot at bar `p` becomes an anchor only at bar `p + swingLookback`.
- **Causal context.** Cycle context is rebuilt on a fixed stride (`contextStride`, default 8)
  that depends only on the bar index `t`, never on where the data ends. A unit test checks
  that running on a prefix of the series gives identical projection fields to running on the
  full series for every signal confirmed in the prefix.
- **Immutable first-shown records.** When a bar closes and a zone confirms, the signal's
  zone, engines, score, entry, stop, target, horizon, expiry, costs, parameter hash and
  feature snapshot are frozen in the record (`id = s|symbol|timeframe|confirmationTime|side`).
  Later runs may only add new records or fill the outcome of an open record once; a resolved
  outcome is never replaced (`NumerologyArchive.merge`).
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

**Zones.** All enabled-engine projections are sorted by price and clustered greedily while
the gap stays within `zoneToleranceAtr × ATR` (default 0.22 ATR). A zone is kept when at
least **2 distinct engines** are in the cluster (maximum 14 zones per bar). Centre = middle
of the cluster, half-width = max(tolerance, cluster half-spread). Role: SUPPORT below price,
RESISTANCE above price, NEUTRAL otherwise.

**Signal confirmation.** For a qualifying zone (score ≥ `minResonanceScore` default 52,
role SUPPORT or RESISTANCE):
SUPPORT → BUY when the bar touches the zone and closes above its high.
RESISTANCE → SELL when the bar touches the zone and closes below its low.
One signal per direction per bar; the same zone needs a gap of more than `horizonBars` after
its last signal and must have no open signal. Entry = confirmation close. Stop = beyond the
zone and the confirmation bar extreme, plus `stopBufferAtr × ATR` (default 0.25 ATR).
Target = `entry ± targetR × risk` (default 1.5R). Expiry = confirmation close +
`horizonBars` bars (default 24). If every engine in the zone currently passes the evidence
gate, the signal is created as `VALIDATED_SIGNAL`; otherwise `CONFIRMATION`.

**State machine.** `PROJECTED → WATCHING → INTERACTION → CONFIRMATION → VALIDATED_SIGNAL → RESOLVED`.
Watches at the newest closed bar are PROJECTED (within 1 ATR of the zone), INTERACTION
(the bar overlaps the zone), or WATCHING. A forecast starts at PROJECTED; on touch it
records the reaction direction; on expiry without touch it is resolved as missed. Only
`VALIDATED_SIGNAL` can follow the evidence gate; an engine starts experimental.

**Outcomes and display.** All confirmed signals are shown, wins and losses: green BUY /
red SELL arrows, ✓ win, ✗ loss, ◇ expired (distinct hollow diamond with sign), ○ open,
— void. Win rate = wins / (wins + losses) only. Expired, void and unresolved counts are
shown separately and excluded from win rate.

## 5. Forecasts and calibration

Each zone near price (within 2 ATR, score above threshold) records one forecast per zone
session before confirmation, and each confirmed signal records its paired forecast:
zone interval, earliest/latest interaction bar close, direction bias, uncertainty (ATR
half-width + 0.25), supporting sample, parameter hash and record kind. Resolution: touch →
`interacted = true` with reaction direction; expiry → `interacted = false`.

Probabilities are shown **only** when the in-run resolved sample is at least
`MIN_CALIBRATION_SAMPLE = 10` (resolved forecasts for interaction/up/down probabilities;
closed signals of the same direction for continuation). Below that they are `null` and the
panel shows `n=<sample>` instead. Forecast metrics recomputed from records: interaction
rate, directional accuracy, Brier score, expected calibration error over 5 equal-width
bins, timing error in bars, zone projection error in ATR, false non-profit rate.

## 6. Evidence gate: experimental → validated

Computed per engine from immutable resolved records only (including all engines in each
signal's zone, losses included):

1. Resolved records ≥ `minSamplesForValidation` (default **30**) and binary wins+losses ≥ 30.
2. 95% Wilson score lower bound of win rate ≥ `minWinRateLowerBound` (default **0.50**).
3. Mean net R (`rNet` if present, else `rGross`) ≥ `minExpectancyR` (default **0.0**).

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
- Display modes: **SMART** (arrows, risk/reward boxes, entry/SL/TP lines, outcome marks),
  **GEOMETRY** (zones, prioritised projection levels, cycle windows, arrows), **DEEP X-RAY**
  (adds score breakdown labels, forecast boxes with probability or sample size, cycle
  windows and detailed open-signal levels).
- Panel: live watches, open signal with live R, compact win rate with 95% CI and net R,
  expanded sections for display, real results with filters (outcome, side, record kind,
  horizon), forecast accuracy and calibration bins, cycle/phase context, active zones,
  signal list (wins, losses, expired, void, open), 20-engine status and ablation, research
  log, settings (horizon, target, stop buffer, zone width, min score, spread, commission,
  research budget and seed) and info. Cost warning is shown while spread and commission are 0.
- ViewModel loads closed candles for the chart symbol **and chart timeframe** via
  `ClosedCandleFeed`, recalculates on each new closed candle and on settings changes, and
  saves archive and research records.

## 9. Reproducibility and verification record

Standalone domain verification (no Android SDK needed) was run with Kotlin 2.0.20, JDK 17,
JUnit 4.13.2, compiling the domain sources with only `Candle.kt`:

```
kotlinc -jvm-target 17 -cp junit.jar:hamcrest.jar -d out \
  com/foxtrader/app/domain/model/Candle.kt \
  app/src/main/java/com/foxtrader/app/domain/usecase/deepnumerology/*.kt \
  app/src/test/java/com/foxtrader/app/domain/usecase/deepnumerology/*.kt
java -cp out:junit.jar:hamcrest.jar:kotlin-stdlib.jar org.junit.runner.JUnitCore \
  ...NumerologyMathTest ...DeepNumerologyEngineTest ...DeepNumerologyStatsAndResearchTest ...DeepNumerologyCodecAndResearchTest
```

Result: **55 tests, 0 failures** in the standalone run (`NumerologyMathTest` 18,
`DeepNumerologyEngineTest` 17, `DeepNumerologyStatsAndResearchTest` 14,
`DeepNumerologyCodecAndResearchTest` 6); the same suites plus 5 wiring tests pass in the
Gradle Android run (section above). The tests cover
explicit formulas, deterministic fixtures, first-forecast probability being null below the
calibration sample, gate blocking below 30 samples, archive immutability, same-bar SL-first
and gap fills, expiry classification, cost-adjusted R, Wilson intervals and filters,
walk-forward / multiple-testing / ablation / baselines, codec round trips and tolerance to
damaged lines, research budget, determinism and isolation from signals, and prefix
invariance of confirmed signals.

Android verification (JDK 17, Android SDK, Gradle 8.9):

- `./gradlew :app:compileDebugKotlin` — **BUILD SUCCESSFUL**: the complete app debug Kotlin
  sources compile with the Deep Numerology domain, storage, ViewModel, chart layer, panel and
  wiring.
- `./gradlew :app:testDebugUnitTest --tests "com.foxtrader.app.domain.usecase.deepnumerology.*"
  --tests "com.foxtrader.app.feature.chart.presentation.DeepNumerologyWiringTest"` — **60 tests,
  0 failures, 0 errors** (`NumerologyMathTest` 18, `DeepNumerologyEngineTest` 17,
  `DeepNumerologyStatsAndResearchTest` 14, `DeepNumerologyCodecAndResearchTest` 6,
  `DeepNumerologyWiringTest` 5). The JaCoCo follow-on tasks were excluded on this machine
  because their `org.jacoco.ant` artifact was not cached for offline resolution; the test task
  itself passed.
- Related existing chart tests (`IndicatorReadinessTest` 6, `IndicatorTogglesSuiteTest` 7,
  `ChartUiStateTest` 7) — **20 tests, 0 failures**.

UI rendering was not viewed on a device or emulator in this environment: panel layout,
label collisions and small-screen scrolling are unverified visually. On-device run with a real
provider was not done, so live accumulation of real-market records is unverified.

## 10. Limitations

- One working timeframe per run (the chart timeframe); no combined multi-timeframe
  fingerprint, although the study works on every chart timeframe from M1 to D1.
- No real-market validation data was downloaded here: all test evidence is synthetic.
  Win rates, calibration and gates on real symbols must be accumulated from real provider
  history; until then every inference engine stays experimental.
- Cycle engines (12–16) give context, phase alignment and cycle windows, not price levels.
- Visual layout (label collisions, small-screen scrolling) was not inspected on a device.
- Scores, probabilities and results are descriptive statistics of stored records, not
  trading advice. Signals only: there is no order, alert or broker integration.
