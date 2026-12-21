# Phase 1 scheduled diagnostic snapshot — 2026-12-21

## Provenance

- Repository: `nestaida4096/MineRISCraft`
- Workflow: [Cross-platform Native DBT](https://github.com/nestaida4096/MineRISCraft/actions/workflows/native-dbt-cross-platform.yml)
- Workflow run inspected: [#213 / 50763871849](https://github.com/nestaida4096/MineRISCraft/actions/runs/50763871849)
- Trigger: `push` (not `schedule`)
- Head branch: `perf/native-register-sync-batching`
- Head commit: `b8530615a18841c90c25514c8e3cf39b62f51ae9` — Enable verbose metrics for Windows Phase 1 baseline
- Both platform jobs, firmware bundle job, multi-platform packaging job, and both final packaged-JAR smoke jobs completed successfully.
- Diagnostics artifacts inspected: Windows `native-dbt-diagnostics-windows-x86_64` (artifact 17423889401), Linux `native-dbt-diagnostics-linux-x86_64` (artifact 17423253237).

The run list (90 runs returned) contained no run for this workflow whose head commit message included the literal `[Schedule]`. This snapshot therefore records the newest successful run with the newly enabled verbose diagnostics; it is not represented as a scheduled-trigger run.

## Actual firmware rolling samples

The first two progress samples (startup/zero sample) were excluded. Values below are medians of the remaining seven 5-second rolling samples from one process per mode. These are not independent repeated benchmark runs and must not be treated as final Phase 1 completion evidence.

| Platform | Mode | mips median | execMips median |
|---|---|---:|---:|
| Windows x86-64 | Interpreter | 148.439 | 150.165 |
| Windows x86-64 | Native DBT | 140.700 | 140.409 |
| Linux x86-64 | Interpreter | 111.425 | 117.244 |
| Linux x86-64 | Native DBT | 128.090 | 135.832 |

Interpretation:
- Windows Native DBT is 5.2% below Interpreter by rolling `mips` median in this run.
- Linux Native DBT is 15.0% above Interpreter by rolling `mips` median in this run, but Linux Interpreter samples have a wide range (59.753–163.993 MIPS), so this single-run result needs repeat measurements.
- The platform results differ. Keep Native DBT opt-in; do not change the default engine.

## Existing verbose timing counters

Medians of the same seven post-startup verbose samples:

| Platform | Mode | boardStepAvgUs | managerTickAvgUs | guestIoAvgUs | schedulerAvgUs | sliceGapAvgUs | frameSnapshotAvgUs | frameEncodeAvgUs |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Windows | Interpreter | 1496 | 6684 | 3817 | 1 | 3 | 321 | 7514 |
| Windows | Native DBT | 1775 | 7121 | 3628 | 1 | 4 | 311 | 7530 |
| Linux | Interpreter | 1917 | 8550 | 4232 | 1 | 4 | 449 | 5449 |
| Linux | Native DBT | 1837 | 7392 | 3113 | 2 | 5 | 455 | 5558 |

Additional observations:
- `batchOverheadAvgUs` and `budgetWaitAvgUs` were 0 in the reported medians; slice gap remained only 3–5 us.
- Scheduler aggregate overhead medians were approximately 0.843 ms/window (Windows Interpreter), 1.157 ms/window (Windows Native), 1.170 ms/window (Linux Interpreter), and 1.581 ms/window (Linux Native). This is small relative to the approximately 5-second sample windows.
- These counters are different aggregates and may overlap in scope. Do not sum them or convert them into CPU/external percentages without validating their accounting definitions.
- `managerTickAvgUs`, `guestIoAvgUs`, frame snapshot/encode timings, and board-step timings now appear in the artifacts. This resolves the prior missing-output problem, but does not alone establish causality or a dominant bottleneck.

## Native execution interval

Using paired `nativeRetiredDelta / nativeRunDelta` values from the same seven post-startup windows:
- Windows median: approximately 62,495 retired instructions/run.
- Linux median: approximately 62,496 retired instructions/run.
- This indicates the observed Native runs are close to the configured region/batch limit; short Native intervals are not established as the dominant issue by these samples.
- Fallback deltas vary between windows. The median is low, but the initial startup sample had 47 (Windows) / 48 (Linux) fallbacks and later samples occasionally increased. Do not infer a stable per-run fallback rate from a single process.

## Phase 1 status and next work

Phase 1 remains **in progress**:
1. The opt-in verbose diagnostics are now present in both platform artifacts.
2. The run provides one process per mode/platform, not multiple independent repetitions on the same host. Repeat runs and median/range across runs are still required.
3. Linux rolling interpreter MIPS are especially variable and need investigation before drawing a cross-engine conclusion.
4. The timing counters are available, but their accounting scopes must be checked before deriving CPU-versus-external time shares.
5. Record the final benchmark summary fields (including native run count, retired count, fallback count/reason) from the exact same measurement window where available; do not combine rolling deltas with unrelated final summaries.

Next: repeat the exact firmware workload several times per mode/platform with unchanged firmware, JVM, VM memory, and measurement duration; report medians and ranges across runs. Keep Interpreter as default and Native DBT opt-in. Do not start Phase 2 until Phase 1's repeatability and CPU/external attribution criteria are met.
