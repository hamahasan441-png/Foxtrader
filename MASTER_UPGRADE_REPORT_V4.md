# FOXTRADER — Master Upgrade Report V4 (Verified Android Baseline)

Date: 2026-12-26. Branch: `freebuff/0903fa0061ff04c47bba28b1`.
Scope of this session: build a real toolchain, run the real Android build and unit
suite, and repair the defects that showed up. Nothing is claimed unless it was run.

## 1. Why this session starts differently

Earlier sessions (`ENGINEERING_LOG_V3..V6`, `VALIDATION_RESULTS_PHASE15.txt`) recorded
"no compiler, no Gradle, no device". In this session the Freebuff VM had network
access, so a real toolchain was installed **outside the repository**:

- Temurin JDK 17.0.21
- Android SDK command-line tools, `platforms;android-36`, `build-tools;34.0.0` and `36.0.0`, `platform-tools`
- Gradle 8.9 via the committed wrapper

No repository file was changed to make the build work.

## 2. Verification results (actually executed)

| Check | Result |
| --- | --- |
| `:app:compileDebugUnitTestKotlin` | **BUILD SUCCESSFUL** (main + unit-test sources, Hilt/KSP generated) |
| Full `:app:testDebugUnitTest --continue` | **BUILD SUCCESSFUL in 7m 56s**: 300 test classes, **2,211 tests, 0 failures, 0 errors, 3 skipped**; JaCoCo chart and domain coverage gates passed |
| `SmcDetectorTest` after the FVG change (includes new reference test) | **18 tests, 0 failures** (0.161 s) |
| `deepnumerology.*` after the FVG change | pass |
| `:app:assembleDebug` | **BUILD SUCCESSFUL in 1m 58s**; `app-debug.apk` = 82,649,980 bytes (debug, unminified) |
| `scripts/release_preflight.sh` | PASS |
| `scripts/verify_room_migrations.py` | PASS |

Order note: the full suite ran after the Liquidity Sweep and Tick fixes but before the
SMC change. The SMC change was then verified with the SMC and Deep Numerology suites,
and the APK was built after every edit.

## 3. Defects found and repaired

### 3.1 Liquidity Sweep — quadratic "already consumed shelf" lookup (high, performance)

- **Finding.** While the first full-suite run was in progress the Gradle test worker
  stayed inside `CompassEngineTest` for more than 9 minutes with no test class
  finished. 16 of 20 `jstack` samples landed in
  `LiquiditySweepEngine.analyze$available`, on the `consumed.any { ... }` scan.
- **Root cause.** For every swept bar, each active level was compared against every
  shelf remembered in the 500-bar window (`consumed.any`), and `onePerShelf` compared
  each alive level against every kept level. On long series this is quadratic.
  `LiquiditySweepEngine` is wired to the live chart, so the same cost applies on a
  phone.
- **Fix.**
  - `ConsumedShelves`: deque for expiry plus two `TreeMap<Double, Int>` price indexes
    (one per side). "Was this level already collected?" is a range lookup
    (`ceilingEntry(price - tolerance) <= price + tolerance`).
  - `LiquidityLevelEngine.onePerShelf`: two `TreeSet<Double>` of kept prices; a
    duplicate exists iff the nearest kept price below or above the candidate is within
    tolerance.
  - Both changes keep the same result and ordering.
- **Evidence.** `CompassEngineTest`: 15 tests in **100.68 s** (97.80 s in the final
  full run) versus not finishing within 9 minutes before. All 61 Liquidity Sweep and
  Compass tests pass.
- **Commit:** `19e72f96`

### 3.2 TickAggregator — NaN close leak and corrupt-volume acceptance (high, data integrity)

- **Root cause.** Open and close were read from the raw first/last tick of a bucket;
  finiteness was checked only for open, high and low, so a bad last tick emitted a
  candle with `close = NaN` (and a bad first tick dropped a whole valid bucket).
  Tick volume was summed without validation, so negative or NaN volume corrupted the
  bucket total.
- **Fix.** Open/close/high/low/volume now come only from ticks with a finite price;
  negative or non-finite tick volume is ignored; a non-finite total skips the bucket.
- **Tests added** (`TickAggregatorTest`, 9 tests pass): invalid first/last ticks,
  invalid-only bucket, negative/NaN volume.
- **Commit:** `0da61047`

### 3.3 SmcDetector — O(n²) FVG fill scan (medium, performance)

- **Root cause.** `detectFairValueGaps` called `calculateFvgFill` for every gap, which
  scanned every later candle.
- **Fix.** Suffix `min(low)` and `max(high)` arrays computed once per call; each gap's
  `fillPercent` and `filled` are O(1). The fill formula is monotonic in the extreme,
  so results are identical.
- **Test added** (`SmcDetectorTest.FVG fill matches a naive forward scan on a long
  series`): compares every gap on a deterministic 400-bar walk against the original
  forward scan at 0.0 tolerance.
- **Commit:** `481c588c`

## 4. Audit findings left unchanged (with reasons)

| Severity | Finding | Why not changed |
| --- | --- | --- |
| Medium | `CompassEngineTest` still takes ~98 s; `CrucibleEngineTest` takes ~260 s (of the 7m 56s suite). Both pass. | Correctness-first research engines; an exact single-pass rewrite of Crucible's rule scoring is a larger change that needs its own verification cycle. |
| Low | `scripts/phase13_signal_intelligence_preflight.sh` (16 text checks), `scripts/phase15_deriv_binary3m_preflight.sh` (1 check) fail, e.g. `IndicatorPanel.kt` now uses `StudyItem("Deriv 3m", ChartStudyId.BINARY_3M, ...)` instead of the literal `"Deriv 3m (M1)"`. | These are grep-based assertions that drifted after later refactors. The behaviour they describe is covered by passing JVM tests (Phase 13 signal-intelligence tests, Binary3m tests). Changing the script without that judgement call would only hide drift. |
| Low | `scripts/phase13_package_hygiene.sh` fails while `.gradle/` and `build/` exist in the working tree. | It is a pre-commit packaging hygiene check; those directories are gitignored build output, expected during a build. |
| Low | `domain/usecase/preferences/AppPreferences.kt` imports Android/DataStore, against the documented domain-purity rule. | Pre-existing architecture debt; moving it touches DI and many call sites. |
| Info | detekt/ktlint are configured with `ignoreFailures = true`, so `appWideHygiene` reports style debt without failing. | Pre-existing project decision (burndown mode). |

## 5. Not verified / not done

- No device or emulator run; no UI screenshots; UI changes were not made.
- No real-market data: no claim about strategy edge, win rate or profitability.
- No instrumentation/benchmark macro runs, release AAB/signing, lint, or dependency-check.
- No architecture rewrite, new indicator, new signal, AI/ML change, or visual redesign
  in this session. The prompt's long phase list is far larger than one verified pass;
  this session established the working baseline and repaired the concrete defects it
  exposed.

## 6. Reproduce

```bash
export JAVA_HOME=<jdk17>
export ANDROID_HOME=<android-sdk with platforms;android-36>
./gradlew :app:testDebugUnitTest --continue --no-daemon --no-configuration-cache
./gradlew :app:assembleDebug --no-daemon --no-configuration-cache
```

Expected: 2,211 unit tests pass (0 failures) and `app/build/outputs/apk/debug/app-debug.apk`
is produced.
