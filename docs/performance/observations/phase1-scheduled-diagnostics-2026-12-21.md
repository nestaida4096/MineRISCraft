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


---

## Follow-up scheduled review — Workflow #214 (2026-12-21)

- Workflow run: [#214 / 50778073154](https://github.com/nestaida4096/MineRISCraft/actions/runs/50778073154)
- Head commit: `38956c1f2ca1b5b272c263f4e28b1382a8a9ea9c` — `[Schedule] Record Phase 1 verbose firmware diagnostics`
- Trigger: `push` (the commit message contains `[Schedule]`; this was not a GitHub `schedule` event).
- All six jobs succeeded: firmware bundle, Windows build/test/benchmark, Linux build/test/benchmark, combined JAR packaging, Linux packaged-JAR smoke, and Windows packaged-JAR smoke.
- Both diagnostic artifacts were downloaded and inspected: Windows artifact 17429750496; Linux artifact 17429071746.

### Actual firmware rolling samples

As before, exclude the first two startup samples. The following are medians and ranges from the remaining rolling samples in one process per mode/platform (not independent repetitions):

| Platform | Mode | mips median (range) | execMips median (range) |
|---|---|---:|---:|
| Windows x86-64 | Interpreter | 115.959 (97.984–120.423) | 116.747 (103.249–117.319) |
| Windows x86-64 | Native DBT | 104.397 (102.425–117.989) | 110.680 (101.889–113.732) |
| Linux x86-64 | Interpreter | 237.353 (134.348–366.502) | 234.345 (232.170–236.267) |
| Linux x86-64 | Native DBT | 203.713 (172.911–252.736) | 200.383 (194.208–210.072) |

Important correction to the prior run's interpretation:
- On this run, Native DBT is below Interpreter on both platforms when compared by `execMips`: approximately -5.2% on Windows and -14.5% on Linux.
- Linux Interpreter's worker `mips` varies dramatically, while `execMips` is comparatively stable. Therefore, worker `mips` alone is not a reliable basis for the engine comparison in this sample; retain both metrics and investigate the accounting difference.
- This run does not support enabling Native DBT by default. Keep it opt-in.

### Verbose timing medians

| Platform | Mode | boardStepAvgUs | managerTickAvgUs | guestIoAvgUs | schedulerAvgUs | sliceGapAvgUs | frameSnapshotAvgUs | frameEncodeAvgUs |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Windows | Interpreter | 1927 | 8595 | 5403 | 2 | 5 | 370 | 9266 |
| Windows | Native DBT | 2254 | 9025 | 5284 | 2 | 6 | 387 | 9438 |
| Linux | Interpreter | 950 | 4283 | 3285 | 0 | 1 | 287 | 3178 |
| Linux | Native DBT | 1238 | 4967 | 3045 | 0 | 1 | 290 | 3337 |

These remain separate rolling averages with potentially overlapping accounting scopes. Do not add them or derive percentages until their definitions and time windows are validated. Scheduler overhead and budget wait remain small in the observed windows; the large manager/frame encode values warrant code-path attribution, not immediate asynchronous refactoring.

### Native execution counters

Final benchmark summaries from the actual-firmware Native runs:
- Windows: `nativeRunsMeasured=52123`, `nativeInstructionsRetiredMeasured=3256503222`, approximately 62,500 retired instructions/run.
- Linux: `nativeRunsMeasured=99408`, `nativeInstructionsRetiredMeasured=6213000000`, approximately 62,500 retired instructions/run.

The final Native benchmark summary does not by itself provide a matching Interpreter fallback count. Rolling deltas are not substituted for a final counter from a different measurement window. Last reported fallback reason remains `NATIVE_COLD_REGION`; observed fallback deltas are low but nonzero.

### Phase 1 decision

Phase 1 remains **in progress**. Run #214 confirms the new verbose diagnostics are present and the full cross-platform packaging/smoke pipeline passes. It does not complete the performance investigation:
1. There is still only one process per mode/platform in this workflow run; repeat independent runs are required.
2. Linux Interpreter `mips` and `execMips` diverge substantially; inspect how worker elapsed time and board execution time are accounted.
3. Native `execMips` is lower than Interpreter on both platforms in this run; investigate JNI/DBT cost and benchmark variance before any tuning.
4. Validate whether manager tick, guest I/O, frame snapshot/encode and board-step counters overlap and how each is accumulated.
5. Collect final fallback/run/retired counters over explicitly aligned measurement windows.

No Phase 2 work is started. Interpreter remains the default; Native DBT remains opt-in.


---

## Phase 1 follow-up — Workflow #215 (2026-12-21)

- Workflow: [#215 / 50783607213](https://github.com/nestaida4096/MineRISCraft/actions/runs/50783607213)
- Trigger: `push`; head commit `0301e7691025dbc7afdeae7f18a36fadf269d9c0`.
- All six jobs succeeded. Windows/Linux build-test-benchmark, firmware bundle, multi-platform JAR packaging, and both packaged-JAR smoke checks passed.
- Windows diagnostics artifact: `17430782613`; Linux diagnostics artifact: `17431940688`.
- Each mode/platform still has one process in this run. First two startup progress samples excluded; medians/ranges below use the remaining seven 5-second rolling samples. These are not independent repeats.

### Actual firmware rolling medians

| Platform | Mode | mips median (range) | execMips median (range) |
|---|---|---:|---:|
| Windows x86-64 | Interpreter | 162.046 (149.198–178.242) | 155.992 (155.025–173.490) |
| Windows x86-64 | Native DBT | 130.650 (127.828–145.757) | 135.771 (127.046–136.191) |
| Linux x86-64 | Interpreter | 149.599 (132.343–179.083) | 151.533 (148.465–152.193) |
| Linux x86-64 | Native DBT | 182.679 (95.960–422.172) | 156.978 (154.390–158.916) |

- By rolling `execMips`, Native is approximately 13.0% below Interpreter on Windows and 3.6% above Interpreter on Linux.
- Worker `mips` is substantially more volatile on Linux Native than `execMips`; do not treat the 182.679 MIPS median as a stable Native speedup.
- The final benchmark summaries report Windows Interpreter 162.586517 MIPS / Native 133.710712 MIPS, and Linux Interpreter 151.000346 MIPS / Native 164.091097 MIPS. These are separate aggregate fields and should not be conflated with rolling medians.

### Verbose timing medians

| Platform | Mode | boardStepAvgUs | managerTickAvgUs | guestIoAvgUs | schedulerAvgUs | sliceGapAvgUs | frameSnapshotAvgUs | frameEncodeAvgUs |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Windows | Interpreter | 1436 | 6459 | 4583 | 1 | 4 | 576 | 6531 |
| Windows | Native DBT | 1841 | 7414 | 5943 | 2 | 5 | 592 | 6696 |
| Linux | Interpreter | 1471 | 6608 | 5218 | 0 | 2 | 545 | 4228 |
| Linux | Native DBT | 1591 | 6385 | 4222 | 0 | 2 | 520 | 4503 |

These are separately accumulated counters. Their accounting scopes may overlap; do not sum them or convert them to CPU/external percentages until the source definitions and windows are validated. In this run, scheduler and slice-gap medians remain small compared with the manager/guest-I/O counters. This is a prioritization signal, not proof that manager or I/O work is blocking the CPU thread.

### Native counters

| Platform | nativeRunsMeasured | nativeInstructionsRetiredMeasured | Retired/run | interpreterFallbacksMeasured |
|---|---:|---:|---:|---:|
| Windows | 64,017 | 4,000,003,130 | 62,483.5 | 16 |
| Linux | 80,144 | 5,009,000,000 | 62,500.0 | 0 |

Last fallback reason is `NATIVE_COLD_REGION` on both platforms. Run-length values remain close to the 62,500 instruction ceiling; this does not establish short Native regions as the dominant bottleneck.

### Comparison with #214 and decision

The #215 rolling medians differ materially from #214, particularly Linux Interpreter/Native worker `mips`. This confirms that one process per mode/platform is insufficient for a stable conclusion. Native `execMips` is still below Interpreter on Windows and only slightly above it on Linux. Keep Interpreter as default and Native DBT opt-in.

Phase 1 remains **in progress**. Next action is to run several independent process launches per platform and mode on the same runner with fixed firmware, Java, VM settings, and duration; keep separate logs and aggregate across runs. Then inspect source-level counter definitions and the worker/board elapsed-time accounting before assigning CPU-versus-external percentages. Do not start Phase 2 yet.

## Repeat-run workflow support

Commit `35856c10cbfc4e6d731bde845788c587855fae7b` adds `firmware_repeats` (1–5, default 3) to manual dispatch and uses three repeats by default on push. Windows/Linux now emit separate `firmware-interpreter-run-N.log` and `firmware-native-run-N.log` files plus a repeat manifest. The commit triggered Workflow #216; its validation is pending.


## Source-level validation of timing counter scope

Inspected `common/src/main/java/net/nestaida/mineriscraft/vm/VmExecutionWorker.java` and `VmRuntimeManager.java` on the measured branch.

- `managerTickAvgUs` is measured around the full `manager.tick(interval, maximumInstructionsPerSlice)` call on the VM worker thread, divided by the number of worker slices. `VmRuntimeManager.tick` enters `scheduler.tick` under `schedulerLock`. This is the broad worker-side manager/scheduler call duration.
- `boardStepAvgUs` is derived from the delta of `info.executionMetrics().boardStepNanos()` divided by the delta in execution batch count. It is an inner execution metric, not an independent external cost to add to `managerTickAvgUs`.
- `batchOverheadAvgUs` is the per-batch difference between `executionMetrics().totalNanos()` and `boardStepNanos()`. It is also within the execution accounting, not an additional worker-level time bucket.
- `schedulerAvgUs` is calculated from scheduler total tick time minus scheduler executor time, divided by scheduler tick count. It is scheduler overhead; the scheduler total/executor metrics are nested within the manager tick path.
- `guestIoAvgUs` measures the duration of `sampleGuestIo` executed on `ioExecutor`. It is asynchronous relative to the VM worker's `manager.tick` call. It can still contend for CPU or shared resources, but its duration is not direct worker-thread blocking time.
- `sliceGapAvgUs` measures the gap between consecutive worker slices. `budgetWaitAvgUs` measures explicit interval waiting after a slice.
- Frame snapshot/encode metrics are collected from the I/O mailbox/framebuffer path and must be treated as their own asynchronous work, not summed with manager tick or board-step durations.

Therefore, the current diagnostics support a hierarchy, not a flat additive breakdown: worker slice -> manager.tick/scheduler -> guest execution/board-step, with asynchronous guest-I/O and frame work measured separately. The counters cannot be summed into a CPU/external percentage. The next analysis should compare manager tick, board step, and their residual on aligned windows, while separately checking I/O/frame executor queue delay and contention.


---

## Phase 1 repeated-process results — Workflow #218 (2026-12-22)

- Workflow: [#218 / 50958705694](https://github.com/nestaida4096/MineRISCraft/actions/runs/50958705694)
- Head commit: `18d4f955975269cc658cc0a666a0993423915d3d`
- Conclusion: success. All six workflow jobs completed successfully. Windows and Linux build/test/benchmark jobs passed, the two-platform JAR packaging job passed, and both final packaged-JAR smoke jobs passed.
- Both platform diagnostics artifacts were downloaded and inspected: Windows `17507869723`, Linux `17508058931`.
- Each artifact confirms `firmwareRepeats=3`, with three separate Interpreter and three separate Native process logs.
- For each process, the first active progress interval was excluded; the following seven 5-second rolling samples were summarized per process. Cross-process values below are the median of the three per-process medians. Ranges show the minimum and maximum of those three process medians, not the within-process sample range.

### Actual firmware throughput

| Platform | Mode | mips: across-run median (range) | execMips: across-run median (range) |
|---|---|---:|---:|
| Windows | Interpreter | 159.038 (151.725–163.136) | 161.128 (155.420–162.220) |
| Windows | Native DBT | 124.822 (121.898–131.004) | 127.409 (125.913–127.603) |
| Linux | Interpreter | 118.751 (117.956–119.322) | 119.360 (118.092–119.575) |
| Linux | Native DBT | 143.664 (128.255–144.413) | 140.001 (137.003–140.306) |

- Native versus Interpreter by `execMips`: Windows -20.9%; Linux +17.3%.
- The direction is now consistent across the three process medians on each platform: Windows Native is below Interpreter in all three runs; Linux Native is above Interpreter in all three runs.
- Linux Native has a wider process-to-process spread (137.003–140.306 execMips) than Windows Native (125.913–127.603), while Linux Interpreter is comparatively stable.
- Keep the OS distinction explicit. These results do not support a single cross-platform claim that Native DBT is faster or slower. Keep Interpreter as the default and Native DBT opt-in.

### Per-process Native counters

| Platform | Run | nativeRunsMeasured | nativeInstructionsRetiredMeasured | interpreterFallbacksMeasured |
|---|---:|---:|---:|---:|
| Windows | 1 | 60,485 | 3,779,002,183 | 19 |
| Windows | 2 | 59,403 | 3,711,503,335 | 18 |
| Windows | 3 | 59,946 | 3,745,253,331 | 20 |
| Linux | 1 | 66,454 | 4,152,253,228 | 17 |
| Linux | 2 | 67,645 | 4,227,750,034 | 1 |
| Linux | 3 | 56,477 | 3,529,750,034 | 1 |

Native retired instructions/run remains close to 62,500 in each process. Fallback counts differ across processes, particularly Linux run 1 versus runs 2–3. This requires checking the fallback reason and exact counter reset/measurement scope before attributing the performance spread to fallback overhead.

### Timing medians across independent processes

Each cell is the median of the three per-process rolling medians; ranges are across the three processes. Units are microseconds.

| Platform | Mode | boardStepAvgUs | managerTickAvgUs | guestIoAvgUs | schedulerAvgUs | sliceGapAvgUs | frameSnapshotAvgUs | frameEncodeAvgUs |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Windows | Interpreter | 1391 (1379–1442) | 6240 (6198–6479) | 4277 (4004–4302) | 1 (1–1) | 3 (3–3) | 520 (517–523) | 6417 (6297–6594) |
| Windows | Native DBT | 1959 (1950–1985) | 7870 (7823–7983) | 4764 (4708–4797) | 2 (1–2) | 4 (4–4) | 528 (510–549) | 6727 (6230–13765) |
| Linux | Interpreter | 1873 (1872–1886) | 8406 (8390–8493) | 5333 (4971–6007) | 1 (1–2) | 3 (3–4) | 474 (462–491) | 5382 (5256–5398) |
| Linux | Native DBT | 1773 (1769–1804) | 7113 (7082–7237) | 4791 (4331–4835) | 2 (1–2) | 4 (4–5) | 479 (470–490) | 5528 (5448–5567) |

- Windows Native shows higher board-step and manager-tick time than Interpreter, consistent with its lower `execMips`; Linux Native shows lower board-step and manager-tick time than Interpreter, consistent with its higher `execMips`.
- Windows Native frame encode has a notable run-to-run spread (6.230–13.765 ms); this is asynchronous and not direct worker-thread time, but warrants checking encode queueing and outlier samples.
- Scheduler and slice-gap metrics remain small in these runs. Do not sum nested or asynchronous counters into CPU/external percentages.

### Phase 1 decision

The repeat-run mechanism is validated and provides a clear platform-specific result. However, Phase 1 is not complete: the cause of the platform split is not established, fallback counts vary, and Windows frame-encode timing has an outlier. Keep Interpreter as default and Native DBT opt-in. Do not start Phase 2.

### Next investigation

1. Compare the Native and Interpreter execution paths at the board-step / manager-tick boundary for both platforms, especially the Windows Native overhead.
2. Inspect per-run fallback reasons and align fallback, native run, retired-instruction, and progress counters to exactly the same active measurement window.
3. Trace frame encode queue wait and execution duration separately; do not treat asynchronous encode time as VM worker blocking time.
4. Run one additional controlled repeat set (five process launches per mode/platform) only after these checks or with a targeted instrumentation change, so the next run tests a stated hypothesis rather than simply increasing sample count.


---

## Source-level accounting correction and execution-path findings — Workflow #218 (2026-12-22)

The #218 timing table must be interpreted with the following source-level qualifications. These are corrections to the initial reading of the table, not new benchmark results.

### Counter denominator and window scope

- `managerTickAvgUs` is accumulated around `manager.tick(...)` and divided by worker-slice count.
- `boardStepAvgUs` is derived from cumulative `boardStepNanos` divided by execution-batch count. It is a per-batch average, not a per-worker-slice average.
- Therefore, directly comparing or subtracting the two averages is invalid. Normalize board-step to the worker-slice scale using the same window's `batchDelta / slices`, or preferably report the raw deltas and counts together.
- The #218 process logs show approximately 3.86–4.51 execution batches per worker slice on Windows and 3.63–4.50 on Linux. Multiplying the reported per-batch board-step average by this ratio gives a rough per-slice board-step estimate. It is close to, but not guaranteed to equal, manager-tick time because the worker-window counters and cumulative VM execution counters are sampled/reset on different boundaries. Do not use the difference as an exact scheduler/manager residual.
- `frameSnapshotAvgUs` and `frameEncodeAvgUs` are lifetime averages since each mailbox was created: their numerator and sample count are cumulative atomics and are not reset at each diagnostic log. The #218 values are not seven-sample rolling frame timings. The Windows Native run 2 lifetime encode average was 13.765 ms and its maximum encode duration was 1,789 ms; this establishes an encode outlier but not queue wait or worker-thread blocking.
- `guestIoAvgUs` is cumulative I/O task duration divided by worker-slice count for the current diagnostic window. The task runs on the separate single-thread `ioExecutor`; it is not direct time spent inside `manager.tick`.
- `schedulerAvgUs` is scheduler overhead per scheduler tick, while scheduler executor time is separately accumulated. It is not a per-slice residual.
- `batchOverheadAvgUs` is the difference between cumulative execution total time and board-step time divided by batch count. Its rounded value of zero does not mean the entire manager/scheduler path has zero overhead.

### Native path inspected

The measured Native path in `NativeR5Cpu.tryStepNative()` is synchronized and performs, for each Native run:
1. Copy 31 integer registers from Sedna into a Java array.
2. Call synchronized `NativeRv64Dbt.setCpuState()`, which copies the registers and PC into the native state array.
3. Enter synchronized `NativeRv64Dbt.run()`, which calls JNI `nativeRunAddress()` over the PhysicalMemory host address.
4. Read exit reason and exception/interpreter-required state through synchronized Java methods.
5. Query cached-block count through JNI.
6. Copy CPU state back through `copyCpuStateTo()`, then copy it into Sedna.

This creates several Java synchronization boundaries and JNI crossings per Native run. The Native run count and retired/run values show that runs are substantial (roughly 62.5k retired instructions/run), so the evidence does not point to excessively short Native batches as the primary issue. However, the handoff and synchronization costs remain a plausible contributor and should be measured directly before changing the interface.

### Fallback counters

- `nativeFallbackDelta` is the interval delta; `nativeFallbacks` is cumulative since VM creation.
- In the seven post-startup windows, Windows Native logs show a median fallback delta of 1 per window and Linux Native shows 0. The cumulative log values are 67, 67, and 82 on Windows, and 66 on all three Linux processes.
- `nativeLastFallbackReason` is only the most recent reason, not a histogram. Its value being `NATIVE_COLD_REGION` does not prove that every cumulative fallback had that reason.
- Much of the cumulative count predates the retained post-startup windows. The present telemetry cannot reconstruct a complete reason distribution. Add per-reason counters (at least cold-region, interpreter-required, guest exception, stop-requested, physical-execution gate, and no-progress) if fallback attribution is needed.

### Updated next diagnostic

1. Add a controlled diagnostic run with `mineriscraft.nativeDbt.lockDiagnostics=true`. The existing `NativeDbtLockDiagnostics` already records Sedna VM monitor-hold duration, JNI Native run duration, raw-address JNI duration, and stop-request-to-JNI-return latency. Ensure the workflow passes this property to the actual firmware JVM and preserves the shutdown summary in each process log.
2. Add per-reason fallback counters and emit per-window deltas plus cumulative totals; do not infer distributions from `lastFallbackReason`.
3. Change frame telemetry to expose per-window encode count, total encode duration, maximum encode duration, coalesced-frame count, and queue-wait duration separately. The current single-worker framebuffer executor has a pending-pixel coalescing mechanism; queue wait is not currently timed.
4. Emit raw `managerTickNanos`, `sliceCount`, `boardStepDeltaNanos`, and `batchDelta` in one aligned snapshot, and derive board-step time per slice only from those aligned values.
5. Keep Interpreter default and Native DBT opt-in. Do not begin Phase 2 until the Windows/Linux split has a source-supported explanation and repeatable validation.


---

## Phase 1 instrumentation changes — 2026-12-22

The following diagnostic-only changes were committed to `perf/native-register-sync-batching` after the #218 review:

1. **Native JNI/monitor diagnostics:** the production firmware benchmark Gradle task now accepts `-PworkerBenchmarkNativeLockDiagnostics=true` and forwards it to the forked JVM as `-Dmineriscraft.nativeDbt.lockDiagnostics=true`. The repeated Windows/Linux actual-firmware runs enable it. The existing shutdown hook emits monitor-hold, JNI run, raw-address JNI run, and stop-return summaries into each process log. The separate 5-second Native timing profile is retained.
2. **Fallback reason accounting:** `NativeR5Cpu` now counts each fallback reason in a sorted cumulative map and includes the map in verbose VM progress output. This is a per-process cumulative histogram, not yet a per-window delta. It resolves the prior inability to infer a distribution from only `nativeLastFallbackReason`.
3. **Framebuffer queue wait:** each framebuffer encoding submission records its enqueue timestamp. The framebuffer worker records queue-wait average, maximum, and sample count separately from actual PNG encode duration. These are cumulative mailbox metrics, explicitly labeled as such by the existing lifetime counter design.
4. **Aligned board-step scale:** verbose progress now emits `boardStepPerSliceAvgUs`, `batchesPerSlice`, and `sliceCountWindow` alongside the raw board-step delta, batch delta, and window slice count. This avoids treating per-batch and per-slice averages as directly comparable. The derived per-slice number is still an aggregate approximation because Sedna execution counters and worker slice counters are sampled through separate snapshots; it must be interpreted with the raw counts.

### Validation status

The changes are committed but have not yet been confirmed by completed CI at the time of this report update. The cross-platform workflow and the repository Manual Build workflow have started for commit `7f04f572b6c724dfd840d590490476f1d3420721`. Do not treat compilation or runtime validation as passed until those runs complete successfully and the resulting logs are inspected.

Interpreter remains the default; Native DBT remains opt-in. No execution algorithm or native batch-size change was made.


---

## Scheduled review — fallback timing instrumentation validation (2026-12-22)

### Latest matching scheduled commit

The latest Cross-platform Native DBT run whose head commit message contains the literal `[Schedule]` remains [Workflow #214](https://github.com/nestaida4096/MineRISCraft/actions/runs/50778073154), commit `38956c1f2ca1b5b272c263f4e28b1382a8a9ea9c` (`[Schedule] Record Phase 1 verbose firmware diagnostics`). It completed successfully on 2026-12-21. Later runs #215–#241 are newer workflow executions but their commit messages do not contain `[Schedule]`; they must not be misidentified as scheduled-tagged runs. The latest run #241 is reviewed separately below.

### Corrected fallback smoke validation — Workflow #241

[Cross-platform Native DBT #241](https://github.com/nestaida4096/MineRISCraft/actions/runs/51008305633), commit `ad13e9fcdf260c83d37c68728bdc793db56a8ebd` (`docs: correct fallback smoke fixture after CI evidence`), completed successfully on 2026-12-22. All six jobs passed:

- pinned OpenSBI/EDK2 firmware bundle
- Linux x86-64 build, CTest, differential/JNI tests and benchmarks
- Windows x86-64 build, CTest, differential/JNI tests and benchmarks
- combined JAR packaging
- Windows packaged-JAR smoke
- Linux packaged-JAR smoke

Manual Build #57 also completed successfully: https://github.com/nestaida4096/MineRISCraft/actions/runs/51008305592.

The corrected below-RAM fixture now exercises the intended `unsupported-fetch` fallback path. Both platform job logs contain the expected fallback validation result (`interpreterFallbacksMeasured` positive and `validation=PASS`). The production firmware Native logs also show per-window fallback timing fields and JNI/monitor timing deltas, including `nativeFallbackInterpreterMsDelta`, `nativeFallbackInterpreterSamplesDelta`, `nativeDbtTimingMsDelta`, and `nativeDbtTimingSamplesDelta`. This validates that the new instrumentation compiles and emits data on both OSes; the below-RAM smoke fixture is instrumentation validation only and is not a performance workload.

Artifacts inspected:
- Linux diagnostics: `17528176047`
- Windows diagnostics: `17526034282`
- Linux native runtime: `17525969953`
- Windows native runtime: `17527286707`
- combined multi-platform JARs: `17526583702`

### Phase 1 decision and next action

The fallback timing instrumentation is now CI-validated on Windows and Linux. This closes the specific validation gap noted after #239/#241, but it does not complete Phase 1. The actual firmware measurements still need a focused interpretation of the Windows/Linux performance split using the newly available aligned JNI/monitor and fallback-time data. Existing results do not justify enabling Native by default. Keep Interpreter as default and Native DBT opt-in; do not start Phase 2.

Next: extract the aligned Native JNI run, Sedna monitor-hold, hook non-run, fallback Interpreter-time and sample-count deltas from the #241 production firmware logs for each platform/process; compare them with board-step/slice timing without summing nested counters. Then decide whether a further controlled repeat set is needed to test a specific platform-specific overhead hypothesis.


---

## Scheduled review — Native CPU profile workflow #7 (2026-12-27)

The latest Cross-platform Native DBT workflow, filtered by workflow ID 453690482 across the repository's latest 100 Actions runs, remains [#335](https://github.com/nestaida4096/MineRISCraft/actions/runs/51758306348): SUCCESS, 6/6 jobs, started 2026-12-25 08:51:36 UTC. Its commit `9bf3d04ffcb1fcf5c6febf3984c6618d15572fa4` has no `[Schedule]` marker. The newer profile workflow is a separate workflow.

### Dedicated profile run #7

[Profile run #7](https://github.com/nestaida4096/MineRISCraft/actions/runs/52017821865) ran on commit `5ab9448c8f386d7f065bb76e8e1d3d7276888d69` (`[Schedule] fix(ci): keep unavailable CPU profilers non-fatal after Native validation`). The overall run is FAILURE; platform outcomes are distinct:

| Platform | Native validation | Profile result | Single-run benchmark |
|---|---|---|---|
| Windows | 84,820 runs; 5,299,787,321 Native retired; PASS | ETW_CAPTURED; ETL 368,050,176 bytes; DLL/PDB symbols uploaded | 176.749006 MIPS / 177.743815 execMIPS |
| Linux | 165,241 runs; 10,326,275,160 Native retired; PASS | perf unavailable: kernel 6.8.0-1077-azure, perf_event_paranoid=4, CapEff=0, perf record exit 255, perf.data 0 bytes | 315.377454 MIPS / 316.156196 execMIPS |

Windows artifact `17939536755` contains the ETL and corresponding PDB files. The ETW trace is a valid capture during a validated Native workload, but function-level symbolized sample percentages/stacks have not yet been extracted. Do not select a hot path until that analysis is complete.

Linux artifact `17939342244` confirms that the unprofiled Native benchmark completed with `validation=PASS`; however, the Linux profile job still exited 1. The log emits `PROFILE_STATUS=BENCHMARK_VALIDATED_PROFILE_UNAVAILABLE` after the successful benchmark, yet GitHub records the capture step as failed despite the checked-in script ending in `exit 0`. This exit-code discrepancy remains unresolved and must be diagnosed separately from the hosted-runner perf permission restriction. Do not attempt privilege escalation.

These are single-run profile-workflow observations on different OS runners, not a paired performance comparison or repeated A/B. They do not satisfy the Phase 1 completion criteria.

### Decision

1. Analyze Windows ETL with the exact uploaded PDBs and produce function-level sample percentages/stacks.
2. Diagnose Linux capture-step exit 1 independently; preserve explicit profile-unavailable status when perf is denied.
3. Do not implement structural Native execution changes until usable Native samples/stacks identify a dominant path.
4. Do not repeat region lookup, successor-hint or region-block-size tuning.

Issue #26 remains OPEN; Phase 1 remains OPEN. Keep Interpreter default, Native DBT opt-in, Tier-2 disabled and region-blocks=16. Any later commit must include `[Schedule]` in its message.


## Scheduled review — Cross-platform latest verified run and CPU profile #10 (2026-12-30)

### Cross-platform Native DBT workflow

The latest Cross-platform Native DBT run currently recorded in Issue #23 remains [run #335](https://github.com/nestaida4096/MineRISCraft/actions/runs/51758306348), completed 2026-12-25 with SUCCESS. The six jobs were individually checked: OpenSBI/EDK2 firmware build, Linux build/CTest/benchmark, Windows build/CTest/benchmark, combined JAR packaging, and Linux/Windows packaged-JAR smoke tests all succeeded. Commit: `9bf3d04ffcb1fcf5c6febf3984c6618d15572fa4`; its message does not contain `[Schedule]`.

The connected GitHub interface did not expose a repository-wide workflow-run listing endpoint in this check, so #335 is the latest run that could be verified from the current repository records, not an independently proven absolute latest run. The workflow definition itself is active. Do not claim a new Cross-platform run was launched by this review.

### Dedicated Native CPU profile run #10

[Run #10](https://github.com/nestaida4096/MineRISCraft/actions/runs/52499605954), commit `9ea7124c7e9bd5f521c625822ab741698b89d049`, completed with both Windows and Linux matrix jobs SUCCESS. The job lists and full job logs were inspected.

**Linux x86-64**
- Native firmware benchmark completed; `validation=PASS`.
- `nativeRunsMeasured=172341`; `nativeInstructionsRetiredMeasured=10770026433`; `interpreterFallbacksMeasured=20`.
- The profile step ended with `PROFILE_STATUS=BENCHMARK_VALIDATED_PROFILE_UNAVAILABLE` and `PROFILE_STEP_EXIT_STATUS=0`.
- perf sampling remains unavailable: `perf_event_paranoid=4`, `perf record exit=255`, `perf.data=0 bytes`.
- Artifact `18135591853`, `native-dbt-cpu-profile-linux-x86_64`, is retained until 2027-01-12.

**Windows x86-64**
- Native firmware benchmark completed; `validation=PASS`.
- `nativeRunsMeasured=138364`; `nativeInstructionsRetiredMeasured=8646336538`; `interpreterFallbacksMeasured=23`.
- The job log records `PROFILE_STATUS=UNAVAILABLE_WPR_NOT_FOUND`; no ETW capture occurred in this run.
- Artifact `18135134468`, `native-dbt-cpu-profile-windows-x86_64`, is retained until 2027-01-12.

The previous Linux login-shell logout failure is resolved: final step status is zero. Both platforms validated Native execution, but neither produced usable CPU samples/stacks in run #10. The profile workflow's SUCCESS status must not be described as successful CPU sampling.

### Decision and next work

1. Do not make a structural Native DBT optimization from single-run counters without function/stack samples.
2. Investigate a permitted sampling environment or a sampler that works within hosted-runner permissions; do not attempt privilege escalation.
3. Preserve the exact distinction between Native benchmark validation and profile capture.
4. Keep Interpreter default, Native DBT opt-in, Tier-2 disabled, and region-blocks=16.
5. Phase 1 remains OPEN. No source change is justified by this run; continue with measurement-environment work and existing lock/wait accounting rather than repeating region lookup tuning.
