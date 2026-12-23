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


## Phase 1 scope clarification and final regression additions (2026-12-23)

### ISO execution boundary

GitHub Actions is intentionally **not** an ISO/guest-OS boot environment. The Actions workflow remains headless and validates the pinned OpenSBI/EDK2 firmware, production VM worker, CPU engines, device paths, native runtimes, and packaged JARs. Do not add an ISO download, ISO launch, interactive UEFI/OS boot, or guest-login wait to Actions.

ISO/guest-OS boot is a separate manual integration check on a real MineRISCraft client/server instance with a user-supplied ISO. It is not a blocker for the Phase 1 CPU profiling contract, and no boot-completion time is inferred from headless firmware measurements. The manual check should record the host, Java, mod/loader versions, ISO SHA-256, VM RAM/vCPU configuration, VM start time, first guest output, guest OS readiness evidence, and shutdown result. Keep this evidence separate from Actions MIPS results.

### Additional concurrent-device and lifecycle regression coverage

The following test-only commits extend the regression suite on `perf/native-register-sync-batching`:

- `0f9914b5dfdf31314336edf75a1dec18dfeaecc7`: pause/resume gating, reset boot-state/device-map preservation, idempotent close.
- `ce5fad4e1065a08cfeb0e9ff6c75cd9f65905018`: concurrent PCM producer/host-drain stress test.
- `3adfb5d9f4e98281052b623d017decbefb1e8a2f`: concurrent framebuffer writer/coherent-snapshot stress test.
- `2a270edc5cfed3498fd6830ad071de9ffd41fc4a`: concurrent audio/framebuffer polling across repeated reset and close.
- `e87bd75e186c47a96eb38dc711cbf8f48506d84e`: framebuffer test assertion import correction.

These tests are committed but must not be described as CI-passing until a workflow run for the final HEAD executes `:common:test` on Windows and Linux. They validate bounded device behavior and lifecycle interleavings in headless tests; they do not replace real Minecraft ISO boot testing.

### Current boundary

- Headless CI: firmware benchmark, Interpreter/Native parity and throughput, Native runtime/JNI/CTest, device/lifecycle tests, packaging.
- Local integration: actual ISO/guest OS boot and interactive audio/display behavior.
- Phase 1 profiling does not require the ISO to run in Actions. ISO boot evidence remains a separate product integration/release validation item.


### One-command headless CI validation

The final regression tests are on the branch but need a workflow run against the exact remote HEAD. From a local checkout with GitHub CLI authenticated, run:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File tools/run-phase1-validation.ps1
```

The script prints start/completion timestamps, local and remote HEADs, dispatches the existing Windows/Linux workflow with three firmware repeats, waits for completion, and downloads workflow logs and artifacts. It does not launch Minecraft or an ISO. A successful exit means the dispatched workflow concluded successfully; inspect the downloaded logs to confirm both platform `:common:test` tasks completed.


## Scheduled review — Cross-platform Native DBT #292 (2026-12-23)

### Latest workflow result

- [Cross-platform Native DBT #292](https://github.com/nestaida4096/MineRISCraft/actions/runs/51251050472) completed successfully on commit `c5bc31ddcae90d969bf15cc7deac86a005448e81`.
- All six jobs passed: pinned firmware validation; Windows build/CTest/firmware benchmark; Linux build/CTest/firmware benchmark; combined Fabric/NeoForge JAR packaging and native payload/hash verification; Windows packaged-JAR smoke; Linux packaged-JAR smoke.
- The Windows and Linux `:common:test` paths completed successfully, including the added concurrent PCM and framebuffer tests. Both CTest jobs also passed.
- Manual Build #107 ([run](https://github.com/nestaida4096/MineRISCraft/actions/runs/51251050490)) also succeeded.
- The latest workflow run is a push-triggered validation run, not a scheduled cron event.

### Latest workflow whose commit message contains [Schedule]

- [Cross-platform Native DBT #288](https://github.com/nestaida4096/MineRISCraft/actions/runs/51244879054) is the newest workflow run whose head commit message contains `[Schedule]`.
- Commit: `f7066c4558608422e960b8eebb434b4612aa03ae` — `[Schedule] docs(perf): document one-command headless validation`.
- Result: **failure** on both platform jobs at `:common:compileTestJava`.
- Linux reported an unhandled `MemoryAccessException` in `GuestPcmAudioDeviceTest.java:34`; Windows reported the same checked-exception issue in `GuestFramebufferDeviceTest.java:29`.
- Follow-up runs #289 and #290 exposed the corresponding compile errors in the PCM and framebuffer concurrency tests. The checked-exception propagation was corrected in commits `44d2408`, `810b920`, and finally `c5bc31d`. The exact final commit is validated by #292.

### Phase 1 decision

The new concurrency regression tests now pass on both operating systems in #292. This closes the specific compile/CI validation gap for the PCM and framebuffer stress tests on commit `c5bc31d`. It does not prove all lifecycle interleavings or establish a new MIPS improvement: #292 is a validation run for the test-only correction, and its cached native builds were reused.

Remaining work:
1. Run the full one-command validation script against the current branch HEAD when a local authenticated checkout is available, preserving its three independent firmware repeats and downloaded artifacts.
2. Review exact-commit diagnostic logs and verify no test was skipped; separate correctness-test success from performance evidence.
3. Continue bounded reset/close/pause versus device-poll stress coverage if any untested interleaving remains.
4. Keep Phase 1 open until the agreed measurement contract and CPU/I/O wait attribution are satisfied.

Interpreter remains the default and Native DBT remains opt-in. The 5,000 MIPS minimum target remains unmet; no Phase 2 transition is declared.

## Throughput measurement must be uninstrumented

The primary Interpreter/Native/Tier-2 throughput runs must leave
`MINE_RV64_DBT_TIMING` unset (or set to `0`). Detailed C++ timing belongs in
separate profile-only runs and must not be used as the throughput baseline.

`MINE_RV64_DBT_TIMING_INTERVAL` controls how often the aggregate timing line
is emitted; it is **not** a sampling rate. When timing is enabled, region lookup
and generated-region execution timing are collected on each relevant region
operation. On firmware workloads with millions of region operations, that
instrumentation can materially reduce measured throughput. A timing-enabled
profile is diagnostic evidence only, not a performance-comparison result.

Tier-2 A/B measurements must use the same uninstrumented configuration as the
default Native DBT baseline, verify that a current Tier-2 compilation completed
and was published, and report the median of repeated `mips` and `execMips`
measurements. Keep Tier-2 opt-in unless an uninstrumented comparison shows a
repeatable benefit without correctness regressions.
