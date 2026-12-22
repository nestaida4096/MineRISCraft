# Phase 1 completion measurement contract

## Purpose

This measurement set is intended to satisfy MineRISCraft Issue #23's Phase 1 completion condition: identify the major time-consuming execution paths and explain the dominant Native-to-Interpreter fallback reasons using repeated, same-workload measurements.

The cross-platform firmware workflow pins Sedna to `perf/phase1-fallback-timing` so both operating systems use the same interpreter-fallback timing hook. The Java lock-diagnostics smoke deliberately starts at PC=0 below mapped guest RAM, forcing the observed unsupported-fetch Interpreter fallback and making the cumulative timing assertion deterministic.

## One-window measurements

The verbose `MineRISCraft VM progress` line reports deltas over its `sampleMs` interval (nominally five seconds):

- VM/worker: `windowSliceTotalMs`, `windowManagerTickTotalMs`, `windowGuestIoTotalMs`, `windowSliceGapTotalMs`, `windowBudgetWaitTotalMs`.
- Scheduler and guest execution: `schedulerTotalMs`, `schedulerExecutorMs`, `schedulerOverheadMs`, `boardStepDeltaMs`, `executionDeltaMs`, `batchOverheadTotalMs`, batch and slice counts.
- Native/Fallback: `nativeFallbackReasonDelta` is the reason histogram delta for that interval; `nativeFallbackInterpreterMsDelta` and `nativeFallbackInterpreterSamplesDelta` measure actual time and samples spent in Sedna's interpreter after the Native hook returns false. `nativeFallbackInterpreterMsTotal` and `nativeFallbackInterpreterSamplesTotal` are per-VM lifetime totals by reason, including startup fallbacks that occurred before the first progress sample.
- Native handoff: `nativeDbtTimingMsDelta` and `nativeDbtTimingSamplesDelta` include Native hook duration, JNI run duration, Sedna VM monitor hold, and stop-to-return timing. `nativeHookNonRunMsDelta` is the Native hook time minus JNI run time, an approximate measure of register/state handoff and auxiliary Java/JNI work.
- Framebuffer external work: `frameSnapshotWindowMs`, `frameEncodeWindowMs`, and `frameQueueWaitWindowMs`, each with window sample counts and averages.

The first progress interval is a warmup/baseline interval for delta calculations; subsequent positive-`sampleMs` windows are used for window analysis. The cumulative `...Total` fields are not baselined or reset by the worker, so they retain fallback timing from VM startup onward. Read the total fields once per guest/process (for example, from the final sample); do not sum repeated cumulative snapshots across progress lines.

## Accounting cautions

These are nested or concurrent counters, not mutually exclusive time buckets:

- Sedna VM monitor hold encloses board stepping; board-step time encloses Native hook and Interpreter fallback time.
- Native hook duration includes JNI run duration. Do not add them.
- `native-rv64-dbt.nativeRunAddress-jni-duration` is a subset of `native-rv64-dbt.run-jni-duration`.
- Guest I/O and framebuffer encoding execute on other worker threads and can overlap CPU execution.
- Scheduler, manager-tick, and worker-slice values have different accounting boundaries.

Therefore, report raw wall and task durations with their scopes. Do not sum them into a fabricated 100% CPU/external pie chart.

## CI acceptance

Each Windows and Linux Native firmware repeat must emit both:
- `[mineriscraft-dbt-lock] summary enabled=true`
- `metric=native-rv64-dbt.run-jni-duration`

The workflow fails the Native firmware benchmark step if either is missing. Repeated Interpreter/Native runs use the same firmware, duration, worker, diagnostic interval, and host runner image. The final analysis should use per-process medians and report dispersion across repeats.

## Interpretation criteria

A fallback reason is dominant by count only if its window deltas account for the largest share of fallback attempts. A reason is time-dominant within a measured interval only if its associated `nativeFallbackInterpreterMsDelta` accounts for the largest measured Interpreter fallback time. For startup-inclusive per-process attribution, use `nativeFallbackInterpreterMsTotal` with `nativeFallbackInterpreterSamplesTotal`. Those are separate conclusions.

Native DBT remains opt-in unless the repeated per-platform results show a consistent benefit without correctness or stability regressions.

## CI follow-up (2026-12-22, Cross-platform Native DBT #234)

Workflow #234 passed firmware validation, Windows/Linux CTest, JNI smoke, and Interpreter fallback smoke. Both platform jobs then failed in `:common:testNativeDbtLockDiagnostics` because the new timing smoke used only Native-supported integer instructions; no Interpreter fallback occurred, so the test's positive-fallback assertion was invalid. This was a test-fixture defect, not a compile or JNI initialization failure.

The first correction attempted a legal F/D instruction sequence, but CI showed the SednaVm debugger setup began fetching at PC=0 and never reached that sequence. The fixture now deliberately sets the PC to 0 (below mapped guest RAM), exercising the observed `unsupported-fetch` Interpreter handoff directly. It asserts zero retired guest instructions plus positive cumulative fallback nanoseconds and sample counts. The CI preflight checks for this explicit below-RAM setup.

Manual Build #50 passed on the same implementation commit, including Fabric and NeoForge JAR construction. Cross-platform verification of the corrected fixture remains pending; do not mark the cumulative fallback timing change validated until Windows and Linux lock-diagnostics smoke tasks pass.
