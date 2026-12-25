# FOXTRADER — Master Engineering Upgrade Report (Precision Intelligence V3)

Date: 2026-12-25. Branch: `freebuff/32a26c27917142b2371990ab` (uncommitted working tree).
Scope actually executed in this environment: repository audit of the Deep Numerology
pipeline, chart overlay/panel, closed-candle feed, storage and ViewModel; V3 engine and
research-loop implementation; Android compile and JVM unit-test verification using a
locally installed JDK 17 + Android SDK + Gradle 8.9 toolchain. Provider adapters
(Dukascopy, JForex, Myfxbook), the full tick pipeline, a device/emulator run and the
resource governor were **not** implemented or tested; they are listed as limitations.

Prioritised task list used during the audit:

| Priority | Finding | Status |
| --- | --- | --- |
| P0 | Invalid signals: any touch became a signal; correlated formulas counted as independent evidence; no governor | Fixed in V3 domain engine |
| P0 | Validation accepted zero-cost results and used a fixed 50 % win-rate floor; thin/serial-dependent samples | Fixed in V3 statistics gate |
| P0 | Zone identity depended on ATR → zones re-created constantly, 40,829 forecasts / 27.5 MB archive per 6,000 bars | Fixed (persistent zone sessions, bounded forecasts, archive compaction) |
| P1 | Full-history scan took 122 s for 6,000 bars (O(n²) loops, sieve re-filter, string keys, hash collisions) | Reduced to ~2.4–4.6 s on the same JVM; still a full scan |
| P1 | Chart drew every historical overlay/label; panel always fully expanded | Viewport culling, mode caps, label collision skip, pagination |
| P1 | Cached/stale data not clearly marked; no actionable flag | State classifier wired to feed, panel and overlay |
| P1 | Archive loaded/parsed and saved on every run | Loaded once per run, saved only on content change |
| P2 | No purged walk-forward, Monte Carlo, price-action baseline, negative knowledge | Added as tested pure functions in `NumerologyResearchLoop` (not yet wired to the background research runner) |
| P3 | Live provider states, reconnect/backoff/heartbeat, resource governor, 50k/100k incremental scan | Not done (see Limitations) |

## 1. Root causes discovered

1. **Zone identity was not persistent.** V1 derived a zone id from `center / tolerance`
   while tolerance depended on the current ATR. As ATR moved, the same level got a new id,
   so sessions (and their forecasts) multiplied: 40,829 forecasts for 6,000 bars.
2. **A numerical level became a signal almost automatically.** V1 emitted a signal for any
   clustered touch that closed beyond the zone. There was no confirmation rule, no
   independent evidence count (Gann Square of 9 and Square of 144, or the cycle engines,
   counted as separate "confirmations"), no per-zone/open-trade limit, and no cooldown.
   Result on a seeded random-walk fixture: 7,171 signals, 36.8 % win rate, negative R.
3. **Statistical gate was easy to satisfy incorrectly.** It required 30 records, a 50 %
   Wilson lower bound and non-negative net R, but did not require recorded costs, did not
   compare the win rate with a payoff-based break-even, ignored serial dependence and
   computed no confidence interval for expectancy.
4. **Quadratic and allocation-heavy analysis loop.** Every bar scanned all prior
   forecasts/signals; probabilities re-filtered both lists per forecast/signal;
   `Primes.sieve` filtered a 60,000-entry sieve on every projection; projection de-duplication
   used a `String` key per projection; `FractalMath.boxCountingDimension` packed box keys so
   that `Long.hashCode()` returned only the column index and the `HashSet` treeified; cycle
   context (including the heavy fractal block) was rebuilt frequently. One 6,000-bar scan
   took 122 s after warm-up (earlier 6,000-bar attempt exceeded 5 CPU-minutes).
5. **Chart and panel had no budget.** The overlay iterated over all records and drew labels
   for all of them; the panel rendered every section expanded with no pagination.
6. **Data freshness was ambiguous.** The shared `ClosedCandleFeed` reported only
   loading/error; the panel header could not show the real feed state or age, and nothing
   prevented "actionable" display of cached/stale data.
7. **Storage churn.** The archive was loaded/parsed and written back on each analysis run,
   even when unchanged; negative research findings were not persisted.

## 2. Files modified / added

Modified (main):
- `domain/usecase/deepnumerology/DeepNumerologyEngine.kt`
- `domain/usecase/deepnumerology/DeepNumerologyCalibration.kt`
- `domain/usecase/deepnumerology/DeepNumerologyModels.kt`
- `domain/usecase/deepnumerology/DeepNumerologySettings.kt`
- `domain/usecase/deepnumerology/DeepNumerologyCodec.kt`
- `domain/usecase/deepnumerology/DeepNumerologyValidation.kt`
- `domain/usecase/deepnumerology/NumerologyCore.kt` (Primes.sieve)
- `domain/usecase/deepnumerology/CycleAnalysis.kt` (box-counting key mixing)
- `data/deepnumerology/DeepNumerologyStorage.kt` (negative knowledge load/save)
- `feature/deepnumerology/presentation/DeepNumerologyViewModel.kt`
- `feature/highwin/presentation/ClosedCandleFeed.kt`
- `feature/highwin/presentation/HighWinViewModel.kt`
- `feature/chart/presentation/components/layers/DeepNumerologyLayer.kt`
- `feature/chart/presentation/components/DeepNumerologyChartPanel.kt`
- `feature/chart/presentation/components/CandleChart.kt`
- `feature/chart/presentation/ChartScreen.kt`
- `docs/DEEP_NUMEROLOGY_OMEGA.md` (updated for V3)
- tests: `DeepNumerologyEngineTest.kt`, `DeepNumerologyStatsAndResearchTest.kt` (fixtures adapted to V3 rules)

Added:
- `domain/model/MarketDataState.kt` (`MarketDataState` enum, `MarketDataStateClassifier`)
- `domain/usecase/deepnumerology/NumerologyIntelligence.kt`
- `domain/usecase/deepnumerology/NumerologyResearchLoop.kt`
- `test/.../deepnumerology/DeepNumerologyV3Test.kt` (14 tests)
- `MASTER_UPGRADE_REPORT_V3.md` (this file)

Existing `domain/model/MarketDataFreshness.kt` (LIVE/DELAYED/CACHED/SIMULATED) was left
unchanged; the new classifier was renamed to `MarketDataStateClassifier` after the full
Android compile found the name clash.

## 3. Architecture improvements

- **Eight layers inside the domain** (`NumerologyIntelligence.kt` + engine):
  discovery (projection engines) → significance (independent `EvidenceFamily` counting) →
  zone clustering (persistent `ZoneSession`: stable id, ATR/tick tolerance, freshness,
  touches, rejections, invalidation, expiry, max age) → market context (causal EMA20/50,
  prior 20-bar highs/lows, ATR regime, session tag, trend/volatility regime; no invented
  order flow) → price reaction (`ConfirmationRule`: TOUCH_CLOSE, REJECTION default,
  SWEEP_RECLAIM, DISPLACEMENT; evaluated on the closed bar) → statistical validation
  (`evaluateGate`) → `SignalGovernor` (one open per zone, max open, opposing conflict,
  separation in bars and ATR, reset re-entry, win/loss cooldown, stale and spread
  rejection, refresh duplicate prevention) → immutable record/archive.
- **Formula version** `DN-OMEGA-3.0.0`; new settings are appended to the codec, and old
  stored signal/settings lines still decode with defaults.
- **Statistics**: payoff-based break-even win rate on net R, Wilson lower bound with the
  serial-dependence-adjusted effective sample, moving-block bootstrap CI of mean net R
  (deterministic seeds), costs must be recorded (`requireCosts` default true), slippage
  included in `costPerUnit`, extra `PerformanceStats` fields (gross, net, break-even,
  n_eff, costsCovered, net CI).
- **Archive bounds**: one forecast per zone session before confirmation, ≤2 new forecasts
  per bar, forecasts compacted to 4,000 (all unresolved kept, signals never dropped).
- **Research loop** (`NumerologyResearchLoop.kt`, pure, deterministic): purged/embargoed
  walk-forward, Monte Carlo trade-order bootstrap, price-action baseline comparison,
  promotion rule (champion/challenger), `NegativeKnowledgeRegistry` (persisted to
  `negative_<symbol>_<timeframe>_<provider>.txt`), representation sensitivity, and
  family-level ablation in `DeepNumerologyValidation.ablate`.
- **Presentation**: SMART (default), PRO (enum name `GEOMETRY`, label PRO) and RESEARCH
  (enum name `DEEP_X_RAY`, label RESEARCH) modes, viewport culling by binary search plus spacing, record caps 12/40/60, labels skipped on collision, zone boxes only
  for open trades in SMART, paginated signal list, compact header that shows gross, net,
  break-even, n_eff, data state and age, "Live signals paused" warning, new settings rows.
- **Data state**: `ClosedCandleFeed` classifies the feed into `MarketDataState`
  (LIVE/CONNECTING/RECONNECTING/DELAYED/STALE/CACHED/OFFLINE/ERROR), exposes
  `state/lastUpdateMs/ageMs/actionable`; only LIVE is actionable. `HighWinSource` carries
  these fields; Deep Numerology passes `deepNumerologyActionable` into the chart layer and
  hides open signals / draws a pause tag when false.

## 4. Crashes fixed

No app crash or ANR was reproduced in this environment (no device/emulator). What was done:
numeric-safety checks in the V3 paths (invalid/zero tick, zero ATR, zero risk → VOID, empty
input, insufficient arrays, NaN/Infinity guards in projections, stats and classifier, null
timestamp handling, `coerceIn` clamps, legacy-codec tolerance for damaged lines). Crash
elimination on real devices is **not verified**.

## 5. Lag and memory improvements

- 6,000-bar scan: 122,010 ms → 2,588 ms for the first run (**~47×**), other runs
  2.4–4.6 s depending on VM load (see section 8).
- Signals 7,171 → 551 (−92.3 %); retained forecasts 40,829 → 2,090 (−94.9 %); archive
  27,535 KB → 1,738 KB (−93.7 %).
- JFR profile-driven fixes: `Primes.sieve` binary-search slicing instead of filtering the
  whole cache; `Long` projection keys instead of `String`; probabilities computed at most
  once per bar and only when needed; box-counting hash key mixed (no more treeified
  `HashSet`).
- Chart: only records inside the visible viewport are drawn (binary search over
  confirmation time), plus minimum pixel spacing and collision-skipped labels; at most
  12/40/60 records per mode. Panel list is paginated ("Show more").
- ViewModel: archive loaded once per run; saved only when the archive content key changes;
  research archive saved only when it changes.
- Not done: incremental per-bar engine updates (each closed candle still triggers a full
  scan on the IO dispatcher), 50k/100k scans, resource governor.

## 6. Live data reliability improvements

- Added `MarketDataState` and `MarketDataStateClassifier`: LIVE only when the newest closed
  bar is fresh (`barMs + 5 s` grace), DELAYED up to 3 bars, STALE after that; CACHED when
  served from cache or when a failed fetch left old cache; CONNECTING when no data yet;
  ERROR when the fetch failed with no data. Only LIVE is actionable.
- `ClosedCandleFeed` now records the actual source and state before/after fetch and errors;
  `HighWinViewModel` propagates `state`, `lastUpdateMs`, `ageMs`, `actionable`.
- Panel header shows the real state and data age (e.g. "LIVE · 12s", "CACHED · not live",
  "STALE · paused"); a paused warning is shown and the open-signal row is hidden when the
  source is not actionable; the chart layer receives `deepNumerologyActionable` and draws a
  paused tag instead of actionable overlays.
- Not changed: provider adapters (Dukascopy/JForex), tick normalization, reconnect/backoff
  with jitter, heartbeat, gap recovery, subscription lifecycle, market sessions. The feed
  cannot yet report CONNECTING/RECONNECTING/OFFLINE from the provider layer.

## 7. Numerology signal-quality improvements

- A level never becomes a signal by itself: discovery → persistent zone session → touch on
  a later closed bar → confirmation rule on the closed bar → governor decision.
- Independent evidence: engines grouped into 6 families (geometry, sequence, number, symmetry-time, cycle, research); zones need ≥2 engines and ≥2
  families; convergence uses families; ablation removes families.
- Realistic costs: spread + commission + slippage; `costPerUnit` and R use net costs; the
  gate refuses to validate when costs are not recorded; the panel shows gross and net
  separately and warns when all costs are zero.
- Evidence gate: 30 resolved/30 binary, Wilson lower bound against
  `max(payoff break-even, floor)`, net expectancy > 0 with block-bootstrap CI low > 0,
  effective sample size reported, no fixed 50 % requirement, validation state separated
  from confirmation/experimental.
- Governor counters are exposed in the analysis (`candidates`, `emitted`, `blocked` map).
  On the 620-bar fixture with default settings: candidates 104, emitted 53, blocked
  `{separation_bars=14, open_in_zone=11, opposing_open=20, max_open=6}`.
- On the random-walk benchmark period the win rate stayed ~36.5 % and R stayed negative:
  V3 **does not claim an edge**; no engine or signal was validated and the system remains
  in research/experimental mode.

## 8. Before-and-after benchmark results

Workload: same deterministic synthetic 6,000-bar M15 series, default settings, single JVM
(JDK 17, `-Xmx2g`), same `Bench.kt` compiled against baseline and V3 classes. Single-run
wall times on a shared cloud VM; indicative only.

| Metric | V1 baseline | V3 |
| --- | --- | --- |
| First full scan | 122,010 ms | 2,588 ms |
| Other runs (with costs / previous archive / 100k input capped to 6,000) | > 240 s timeout in re-run | 2,408–2,940 ms (early runs); 2,874–4,650 ms in final run under VM load |
| Signals | 7,171 | 551 |
| Forecasts retained | 40,829 | 2,090 |
| Archive size | 27,535 KB | 1,738 KB |
| Max signals per bar | 2 | 1 |

## 9. Before-and-after backtest results (same synthetic data)

| Metric (6,000 bars) | V1 baseline | V3 |
| --- | --- | --- |
| Wins / losses | 2,510 / 4,307 | 185 / 322 |
| Win rate (wins/(wins+losses)) | 36.82 % | 36.49 % |
| Expired profit / loss | 235 / 108 | 34 / 9 |
| Gross R | −458.5 R | −31.4 R |
| Net R (configured costs 0) | −458.5 R | −31.4 R |
| Net R with costs (spread 0.2 + commission 0.1) | not measured (timeout) | −46.1 R |
| Profit factor | 0.894 | 0.903 |
| Max drawdown | 472.97 R | 53.72 R |
| Validated engines/signals | 0 | 0 |

The reported user observation (4,695 resolved signals, 1,877 wins, 2,818 losses, ~40 % win
rate, +27.27 R gross, zero costs) matches the failure mode reproduced here (thousands of
signals, ~37 % win rate, zero costs); exact numbers depend on the real symbol/series, which
was not available in this environment. No real-market backtest was run.

## 10. Tests executed and actual outcomes

| Check | Result |
| --- | --- |
| Standalone Kotlin domain compile + JUnit (5 classes) | **69 tests, 0 failures** (NumerologyMathTest 18, EngineTest 17, StatsAndResearchTest 14, CodecAndResearchTest 6, V3Test 14) |
| `./gradlew :app:compileDebugKotlin -x lint` (JDK 17, Android SDK 36, Gradle 8.9) | **BUILD SUCCESSFUL** after renaming the freshness helper (first run failed with a redeclaration against the existing `MarketDataFreshness`) |
| `./gradlew :app:testDebugUnitTest` (filters: deepnumerology.*, DeepNumerologyWiringTest, MarketDataFreshnessResolverTest, feature.highwin.*) | **84 tests, 0 failures, 0 errors** |
| Same test task with default JaCoCo coverage verification | Build fails only on project-wide coverage thresholds (domain 0.16 < 0.25, chart 0.00 < 0.25) because a subset of tests ran; tests themselves passed |
| Same filters with `-x jacocoDomainCoverageVerification -x jacocoChartCoverageVerification` | **BUILD SUCCESSFUL** |
| Related chart tests (`IndicatorReadinessTest` 6, `IndicatorTogglesSuiteTest` 7, `ChartUiStateTest` 7) | **20 tests, 0 failures** |
| Final combined re-run after the last edit (display-mode labels PRO / RESEARCH; enum names `GEOMETRY` / `DEEP_X_RAY` unchanged) | `:app:compileDebugKotlin :app:testDebugUnitTest` with all filters, JaCoCo verification excluded: **BUILD SUCCESSFUL in 2m 58s, 104 tests, 0 failures, 0 errors** |

Not executed: instrumentation/UI tests on a device or emulator, visual review of chart
modes and panel, real-provider live sessions, 50k/100k-bar scans, full `assembleDebug`,
lint. Two existing domain test fixtures were adapted on purpose (spread recorded for the
gate; explicit open record for the archive-merge test).

## 11. Remaining limitations

- All test and benchmark evidence is synthetic; no real-market data was available. Real
  edge, calibration and gate outcomes on FX/market symbols are unknown.
- Full-history scan still runs per closed bar (~2.4–4.6 s for 6,000 bars on JVM in this
  VM); no incremental engine updates.
- Engine caps input at `MAX_BARS = 6000`; 50k/100k performance targets were not measured.
- Provider layer (Dukascopy/JForex/Myfxbook) was not rebuilt or tested: no reconnect/backoff,
  tick normalization, heartbeat, gap recovery, session calendar or subscription ownership
  changes. `MarketDataState` values CONNECTING/RECONNECTING/OFFLINE are not yet produced
  from real provider events.
- Resource governor not implemented.
- Research loop functions exist and are tested but are not yet invoked by the background
  research runner or used to block rejected families automatically at signal time
  (negative knowledge is persisted, not yet consulted by the engine).
- UI modes, pagination, pause tag and header have not been viewed on a device.
- Ambiguous intrabar SL/TP uses stop-first; no tick-level resolution.

## 12. Unresolved issues and severity

| Severity | Issue |
| --- | --- |
| High | No validation on real market data; strategy edge unknown; all engines experimental |
| High | Live provider pipeline not upgraded (state reporting only from closed-bar feed) |
| Medium | Full 6,000-bar scan per closed candle on IO thread; CPU/battery cost on device unmeasured |
| Medium | Research loop not wired to background runner; negative knowledge not yet used to filter candidates |
| Medium | No 50k/100k or incremental scan support; 6,000-bar cap |
| Medium | Default costs are 0; validation is blocked until the user enters spread/commission/slippage (UI warns) |
| Low | Chart/panel changes unverified visually on device |
| Low | 4,000-forecast archive compaction drops oldest resolved forecasts (signals are never dropped) |

## 13. Final build status

- Android debug Kotlin compilation: **BUILD SUCCESSFUL** (`:app:compileDebugKotlin -x lint`,
  Gradle 8.9, AGP 8.5.2, Kotlin 2.0.20, compileSdk 36).
- Unit tests (selected suites, final run): **BUILD SUCCESSFUL**, 104 tests, 0 failures,
  0 errors, with the two JaCoCo verification tasks excluded (partial-suite coverage thresholds).
- Standalone domain tests: **69 tests, 0 failures**.
- APK assembly, lint, full test suite, instrumentation tests: not run.
- Working tree is uncommitted; no commit or push was made.

## 14. Recommended next steps

1. Run V3 against real provider history for the traded symbols; accumulate real resolved
   records and check whether any engine passes the cost-aware gate. Keep research mode
   until then.
2. Wire the research-loop functions and negative knowledge into a bounded background job
   with the resource governor (WorkManager/coroutine, thermal/battery/queue-aware).
3. Make the engine incremental (cache projections/context per anchor, recompute only the
   new bar) and consider a larger bar cap once per-bar cost is low.
4. Upgrade the provider lifecycle: real CONNECTING/RECONNECTING/OFFLINE states, backoff
   with jitter, heartbeat, gap recovery, subscription generations, session calendar.
5. Enter per-instrument costs by default (or fetch spread) so the gate can validate without
   manual setup; add a "costs not set" prompt in SMART mode.
6. Device test: SMART/PRO/RESEARCH overlays, panel pagination, paused tag, long sessions,
   low-memory and offline startup; measure frame time and memory on target devices.
