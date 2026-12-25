# SNR OMEGA: validation

## Result

**No edge was found.** On the final holdout (XAUUSD M5, 2024-07-01 to 2025-12-31, opened once after code and settings were frozen):

- 70 trades, 37.1% winners, average **−0.039 R** after costs, 95% interval **−0.355 to +0.291 R**, profit factor 0.94.
- The predictions were no better than plain random-walk odds.

The code does what it should: it is causal, repeatable and does not repaint. That is a different question from whether it makes money, and on this evidence it does not. The app shows "No edge found" for this exact setup and "Not validated here" for every other one, and gives SNR OMEGA no vote in any decision.

## 1. Data

| | |
|---|---|
| Source | HistData.com, XAUUSD M1 bid, resampled to M5, UTC |
| Period | 2018-01-01 to 2025-12-31, 557,918 bars |
| Known holes | About 9,000 bars missing between March and July 2023 |
| Execution / context | M5 / H4 and D1 (default). M15, H1 and H4 tested as the secondary ladder |
| In the repository | No. The licence does not allow redistribution |

**Costs per round trip.** Base 0.26 $/oz: 0.10 spread, 0.06 commission, 0.10 slippage. Stress: 0.52. The spread was checked against Tickmill tick data: median about 0.07, mean about 0.09, 95th percentile about 0.23.

**Fills.** Next bar's open. If one bar reaches both stop and target, the stop counts. A gap through the stop fills at the worse price.

**Tick volume** is a tick count. It is not used in the score.

## 2. Protocol

Written down before the engine first ran on market data:

| Split | Period | Use |
|---|---|---|
| DEV | 2018-01 to 2022-12 | Study features and settings |
| VALIDATION | 2023-01 to 2024-06 | Choose between candidates listed in advance |
| HOLDOUT | 2024-07 to 2025-12 | One run, after the freeze |

- Trades and forecasts belong to the split in which they start. The prediction models learned only from cases at least one day before the split, which covers the 4-hour outcome horizon.
- An "edge" needs a 95% interval above zero at base cost **and** a mean above zero at double cost.
- Intervals resample whole days (trades) or whole weeks (forecasts).
- 70 runs are on record, failed ones included: 22 on DEV, 7 candidates on VALIDATION, 3 prediction models, 36 sensitivity runs, 2 on the holdout (primary and secondary).
- No run before the freeze contains a decision later than 2024-06-28.

**Deviations.** No rolling walk-forward was run. The shipped rules have no fitted parameters, so results by year (below) take its place; the two rejected models were tested on a single DEV → VALIDATION split. Sensitivity runs were made after the freeze and changed nothing. The primary setup was chosen from 7 candidates on VALIDATION, so its result there is too good by construction. No separate correction for multiple testing was applied; the untouched holdout does that job.

## 3. Trading comparison

A: buy or sell the first visit to every zone, no gates. B: the same, flipped zones only. **B stands in for the SNRZ pattern baseline, which cannot be built without the PDF.** C: SNR OMEGA. D: C, only when LiTX, LiT and SMS together agree and do not conflict.

| Split | Arm | Trades | Per day | Win | Net R | 95% interval | Double cost | PF | Max DD (R) | Losing streak |
|---|---|---|---|---|---|---|---|---|---|---|
| DEV | A | 2,169 | 1.67 | 36.7% | −0.067 | −0.124 to −0.012 | −0.160 | 0.90 | 175.0 | 15 |
| | B | 1,188 | 0.92 | 37.2% | −0.044 | −0.125 to 0.031 | −0.141 | 0.93 | 63.8 | 14 |
| | **C** | 240 | 0.19 | 36.7% | **−0.096** | −0.281 to 0.088 | −0.162 | 0.86 | 48.5 | 10 |
| | D | 55 | 0.04 | 41.8% | 0.054 | −0.307 to 0.408 | −0.007 | 1.09 | 14.9 | 8 |
| VALIDATION | A | 621 | 1.61 | 37.4% | −0.030 | −0.131 to 0.073 | −0.104 | 0.96 | 31.5 | 9 |
| | B | 340 | 0.88 | 37.9% | −0.007 | −0.155 to 0.145 | −0.087 | 0.99 | 32.8 | 11 |
| | **C** | 60 | 0.16 | 60.0% | **0.547** | 0.157 to 0.918 | 0.500 | 2.33 | 5.8 | 5 |
| | D | 11 | 0.03 | 54.5% | 0.522 | −0.284 to 1.339 | 0.473 | 2.09 | 2.1 | 2 |
| **HOLDOUT** | A | 622 | 1.59 | 36.0% | −0.027 | −0.135 to 0.083 | −0.067 | 0.96 | 47.4 | 12 |
| | B | 343 | 0.88 | 36.4% | −0.005 | −0.157 to 0.151 | −0.047 | 0.99 | 33.7 | 11 |
| | **C** | 70 | 0.18 | 37.1% | **−0.039** | −0.355 to 0.291 | −0.065 | 0.94 | 12.8 | 9 |
| | D | 23 | 0.06 | 56.5% | 0.593 | −0.015 to 1.154 | 0.566 | 2.39 | 2.6 | 3 |

**How to read it**
- C looked excellent on VALIDATION and was worthless on the HOLDOUT. This is what choosing the best of several candidates does, and why the holdout exists.
- The gates of C did not beat the ungated A or B.
- D is positive in all three splits, but with 23 holdout trades its interval still includes zero. It fails the criterion set in advance. It is an idea for a new test on new data, not a finding.
- Monte Carlo (trade order shuffled): 95% of orders for C on the holdout stay within 18.0 R of drawdown.

Secondary ladder (M15, H1, H4) on the holdout, net R: A −0.184 (6,346 trades), B −0.168 (3,378), C −0.070 (358, interval −0.216 to 0.082), D +0.033 (116, interval −0.244 to 0.316). Closer zones mean tighter stops, so costs weigh more.

### Holdout, C by group

| Group | Trades | Net R | Group | Trades | Net R |
|---|---|---|---|---|---|
| Support reversal | 30 | 0.056 | Asia | 12 | 0.046 |
| Resistance reversal | 20 | −0.353 | London | 13 | 0.213 |
| Resistance breakout | 11 | 0.332 | Overlap | 24 | −0.089 |
| Support breakout | 9 | −0.112 | New York | 19 | −0.258 |
| Low volatility | 24 | −0.015 | Rollover | 2 | too few |
| Middle volatility | 23 | −0.229 | 2024 (half year) | 32 | −0.156 |
| High volatility | 23 | 0.126 | 2025 | 38 | 0.059 |

The groups are far too small to pick from. By year on DEV: 2018 −0.495, 2019 −0.468, 2020 0.000, 2021 +0.341, 2022 +0.161. The result depends on the year, which is another reason not to trust a good stretch.

## 4. Predictions

Holdout, 6,047 forecasts for encounters that were reached. Three-class Brier score, lower is better.

| | Brier |
|---|---|
| SNR OMEGA | 0.3989 |
| Random-walk odds | 0.3990 |
| Always quote the average rate | 0.4376 |

- Gain over random-walk odds: 0.00005, 95% interval −0.0008 to +0.0008. That is nothing.
- Calibration error 1.5%: when the app says 70%, it happens about 70% of the time. The numbers are honest, but they contain no more than the distance to each barrier.
- Reversal precision 0.736, recall 0.978. Breakout precision 0.588, recall 0.134. Before arrival the model never calls a breakout more likely than a reversal.
- Abstention was 0% on the holdout, because the warm book had enough cases at every stage. On a phone with 8 weeks of M5 the app often shows only the score.

**Rejected challengers.** Logistic regression and a depth-3 gradient boosting model on all features (DEV → VALIDATION) did not beat the same random-walk odds. They are not shipped.

**What this says about the score.** Approach speed, decay, wicks and trend describe the visit. There is no evidence that they predict it. The panel says a score is not a probability.

## 5. Sensitivity and ablation

One setting changed at a time, net R per trade. None was adopted.

| Change | DEV trades | DEV net R | VALIDATION trades | VALIDATION net R |
|---|---|---|---|---|
| **Default** | 240 | −0.096 | 60 | 0.547 |
| Minimum score 50 | 641 | −0.142 | 144 | 0.108 |
| Minimum score 60 | 44 | 0.072 | 19 | 0.722 |
| Swing 2 / 4 | 251 / 220 | 0.001 / −0.034 | 57 / 58 | 0.252 / 0.391 |
| Displacement 0.5 / 1.5 | 258 / 220 | −0.097 / 0.007 | 69 / 62 | 0.465 / 0.333 |
| Target 1.5 / 2.5 R | 240 / 240 | −0.121 / −0.066 | 60 / 60 | 0.461 / 0.492 |
| Stop buffer 0.1 / 0.5 | 256 / 230 | −0.091 / −0.078 | 61 / 53 | 0.495 / 0.520 |
| Hold 144 / 576 bars | 240 / 240 | −0.114 / −0.122 | 60 / 60 | 0.427 / 0.653 |
| Confirmation 8 / 18 bars | 213 / 262 | −0.144 / −0.094 | 54 / 64 | 0.558 / 0.491 |
| Breakout entry on acceptance / both | 615 / 675 | 0.022 / 0.025 | 159 / 174 | 0.249 / 0.221 |
| Zones from M5 too | 440 | −0.193 | 123 | 0.122 |
| Closer ladder | 1,173 | −0.159 | 308 | −0.042 |

No variant is clearly positive on DEV, and VALIDATION was a good period for nearly all of them. The problem is therefore not one badly chosen number.

## 6. Non-repaint verification

| Check | Result |
|---|---|
| Prefix invariance, bar by bar, synthetic series | Pass (`SnrOmegaEngineTest`) |
| Prefix invariance on real XAUUSD, 60,000 bars, 6 random cut points | Pass (`SnrResearchHarnessTest`) |
| Continued fold = fold from scratch; front trimming | Pass |
| Higher-timeframe candle used only after its close | Pass (`SnrOmegaSeriesTest`) |
| Chart = replay at the same bar | Pass (`SnrOmegaCoordinatorTest`) |
| Backtest Lab trades = the engine's signals | Pass (`BacktestLabSnrOmegaTest`) |
| Drawn zone bounds never move | Pass (`SnrOmegaZoneTest`) |
| Reconstructed or replayed signals never alert | Pass (`SnrOmegaCoordinatorTest`, `SnrOmegaRepositoryTest`) |

One boundary: the first bar of the history decides which old zones exist. The start is therefore fixed to a Monday. Signals already announced are stored and stay as they were even when that window moves on.

## 7. Performance

Measured on the build machine (desktop JVM), not on a phone.

| | |
|---|---|
| Whole history, 557,918 bars | 4.9 s |
| Per closed bar | About 5–14 µs |
| Tick inside an open bar | No recomputation: the closed bars have not changed |

A phone is slower. Frame rate, memory and battery use on a device were **not measured**.

## 8. Build and tests

Run on this branch with `main` merged in.

| Command | Result |
|---|---|
| `./gradlew :app:assembleDebug` | Pass. APK 82,829,468 bytes (before: 81,443,300) |
| `./gradlew :app:testDebugUnitTest` | 2,181 tests, 0 failures, 0 errors, 3 skipped. Before this work: 2,033 tests, 0 failures, 1 skipped |
| of these, SNR OMEGA | 134 |
| `./gradlew :app:lintDebug` | 0 errors, 158 warnings |
| `python3 scripts/verify_room_migrations.py` | Pass, version 1 to 11 |
| `scripts/release_preflight.sh` | Pass |
| Instrumented tests (`app/src/androidTest`) | **Not run.** The build machine has no emulator |

Skipped: one older test that was already skipped, and the two research harness tests, which need a data file. With the file, both pass.

## 9. Repeat it

```
SNR_RESEARCH_CSV=/path/to/xau_m5.csv ./gradlew :app:testDebugUnitTest \
  --tests "*SnrResearchHarnessTest*" -i \
  -x jacocoDomainCoverageVerification -x jacocoChartCoverageVerification
```

The two `-x` flags are only for this single test: one test cannot reach the coverage floor of the whole suite. The file needs one header line and `timestampMillis,open,high,low,close` per line. The harness prints A, B and C and checks causality on real prices. Run on DEV it gives the trade counts and averages of section 3 exactly; its intervals differ slightly because it resamples trades, not days. It refuses dates from 2024-07-01 unless `SNR_RESEARCH_OPEN_HOLDOUT=yes` is set.

**The holdout is used up for this configuration.** Any new version needs data from 2026 on.

## 10. What would be needed for an edge claim

1. The SNRZ PDF, so that the real pattern rules can be tested at all.
2. D as a pre-registered hypothesis on data from 2026 on. At about 15 trades a year, enough evidence takes several years, or several symbols.
3. Real bid/ask history instead of an assumed cost.
