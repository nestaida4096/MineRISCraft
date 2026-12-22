# Phase 1 final measurement and execution-mode review — Actions #242

Date: 2026-12-22  
Branch: `perf/native-register-sync-batching`  
HEAD: `6fdd84b4d80f919f15986d9cc4e294c6f713ba27`  
Previous baseline run: [Cross-platform Native DBT #241](https://github.com/nestaida4096/MineRISCraft/actions/runs/51008305633)  
Initial validation run: [Cross-platform Native DBT #242](https://github.com/nestaida4096/MineRISCraft/actions/runs/51022175351)  
Initial manual build: [Manual Build #58](https://github.com/nestaida4096/MineRISCraft/actions/runs/51022175185)  
Counter-accounting and final `execMips` validation: [Cross-platform Native DBT #251](https://github.com/nestaida4096/MineRISCraft/actions/runs/51038264800) (pending at the time of this revision)

## 1. Validation status

Actions #242 completed successfully. All six jobs passed:

- pinned OpenSBI and EDK2 firmware build
- Windows x86-64 Native DBT build, CTest, JNI/Sedna tests and benchmarks
- Linux x86-64 Native DBT build, CTest, JNI/Sedna tests and benchmarks
- combined multi-platform JAR packaging
- Linux final packaged-JAR smoke
- Windows final packaged-JAR smoke

Manual Build #58 also passed. The firmware and both platform native runtime artifacts, per-platform diagnostic artifacts, and combined JAR artifact were uploaded successfully.

The only source change in this run's HEAD compared with the preceding measured HEAD is commit `6fdd84b4` in `native/src/rv64_dbt.cpp`: skip the completed-tier-2 queue drain when tiered JIT is disabled. With tiered JIT disabled, no compile worker exists and no completed queue can be populated. When tiered JIT is enabled, both queue-drain paths remain active. This change does not alter guest instruction semantics, memory ordering, interrupt handling, or native batch size. It passed the cross-platform build and test workflow. The measured speed difference from #241 must not be attributed to this change: host CPU identity and runner equivalence were not captured, and the code change was not isolated in an A/B test.

## 2. Actual firmware benchmark

Conditions:

- production `VmRuntimeManager.createPrepared` and production `VmExecutionWorker`
- OpenSBI `fw_jump` plus EDK2 `RISCV_VIRT`; 512 MiB guest RAM
- Minecraft not started; headless guest execution
- Java 21.0.13.1; Windows Server 2022 and Linux x86-64 runners
- three independent process runs per mode and OS
- 10 seconds warm-up, then 30 seconds measured per process
- Interpreter and Native measured separately on the same platform job/runner; Native explicitly opt-in

The Actions environment logged four available processors on both platforms. It did not capture the physical CPU model, so cross-OS absolute performance comparisons are not treated as a same-CPU comparison.

### Final 30-second benchmark MIPS

| Platform | Mode | Run 1 | Run 2 | Run 3 | Median | Min–max |
|---|---|---:|---:|---:|---:|---:|
| Windows | Interpreter | 209.139 | 231.965 | 225.494 | 225.494 | 209.139–231.965 |
| Windows | Native DBT | 310.205 | 303.237 | 312.964 | 310.205 | 303.237–312.964 |
| Linux | Interpreter | 155.200 | 148.167 | 149.600 | 149.600 | 148.167–155.200 |
| Linux | Native DBT | 328.732 | 325.599 | 319.999 | 325.599 | 319.999–328.732 |

Native/Interpreter by final MIPS median:

- Windows: +37.6%
- Linux: +117.6%

These are the raw benchmark values emitted by #242, but they are **provisional and not accepted as a valid final performance comparison**. On Linux Native, the Native retired-instruction counter exceeded the VM-wide retired-instruction delta in two of three process runs. The VM-wide value was based on per-hart architectural `minstret`, which resets to zero on a guest-initiated hard reset, while the Native host counter remains cumulative. The discrepancy invalidates the Native `mips` numerator until reset-aware lifetime accounting is used and the measurement is repeated. Do not use the apparent speedup percentages as Phase 1 acceptance evidence.

Even if the provisional values are taken at face value, the release minimum remains unmet: the lowest Native result is 303.237 MIPS on Windows and 319.999 MIPS on Linux, only about 6.1–6.4% of the stated 5,000 MIPS minimum.

### Rolling `execMips` diagnostic

The benchmark's final result does not emit a single 30-second `execMips` summary. The values below are instead the median of each process's valid five-second verbose progress windows, followed by the median across the three process medians. Do not merge these with the final 30-second `mips` result above.

| Platform | Mode | `execMips` median |
|---|---|---:|
| Windows | Interpreter | 226.037 |
| Windows | Native DBT | 308.785 |
| Linux | Interpreter | 149.896 |
| Linux | Native DBT | 316.615 |

The rolling-window `execMips` values indicate apparent Native gains, but these are not the final 30-second aggregate and inherit the same retired-instruction accounting caveat. The benchmark was subsequently changed to emit a final-window `execMips` using the exact same VM-lifetime instruction delta and the matching `boardStepNanos` delta. That corrected field is awaiting cross-platform validation in Actions #251.

## 3. Native runs and fallback

Final benchmark counters, measured after the 10-second warm-up:

| Platform | Run | Native runs | Native retired instructions | Interpreter fallbacks | Retired/run |
|---|---:|---:|---:|---:|---:|
| Windows | 1 | 148,891 | 9,304,503,320 | 18 | 62,492 |
| Windows | 2 | 145,535 | 9,094,753,240 | 17 | 62,492 |
| Windows | 3 | 150,196 | 9,386,253,088 | 15 | 62,493 |
| Linux | 1 | 164,432 | 10,277,000,000 | 0 | 62,500 |
| Linux | 2 | 172,144 | 10,759,000,000 | 0 | 62,500 |
| Linux | 3 | 153,648 | 9,603,000,000 | 0 | 62,500 |

The average Native run retires approximately 62,500 instructions on both platforms. This is near the current per-run execution budget; short Native batches are not the dominant measured fallback problem.

The measured 30-second windows recorded 15–18 fallbacks on Windows and zero on Linux. The observed fallback reason is `NATIVE_COLD_REGION`. Fallback work is therefore rare compared with roughly 145,000–172,000 Native runs per process; fallback frequency does not explain the low absolute MIPS.

## 4. CPU-internal and CPU-external timing

The following are medians of per-process five-second verbose diagnostic windows, then medians across the three processes. `boardStepPerSliceAvgUs` is the normalized approximate board-step cost per worker slice. It is not directly interchangeable with `boardStepAvgUs`, which is per execution batch.

| Platform | Mode | Board step / slice (us) | Manager tick (us) | Guest I/O (us) | GC collection (ms / window) |
|---|---|---:|---:|---:|---:|
| Windows | Interpreter | 4,569 | 4,474 | 2,935 | 5 |
| Windows | Native DBT | 3,316 | 3,261 | 1,909 | 5 |
| Linux | Interpreter | 6,823 | 6,699 | 4,277 | 6 |
| Linux | Native DBT | 3,398 | 3,139 | 1,974 | 4 |

`batchOverheadAvgUs` and `schedulerAvgUs` were approximately zero in these windows. GC time was a few milliseconds per five-second window, not a dominant cost. Manager/slice, board-step/batch, and guest-I/O counters have distinct or overlapping scopes; they must not be summed into invented CPU/external percentages.

### JNI and monitor timing

Shutdown summaries include process warm-up and measurement, so they are not a 30-second-only metric. `nativeRunAddress-jni-duration` is the same run scope as `run-jni-duration` in this direct-RAM benchmark and must not be added to it.

| Platform | Run | JNI run (ms) | Native hook (ms) | Hook minus JNI (ms) | Sedna VM monitor hold (ms) |
|---|---:|---:|---:|---:|---:|
| Windows | 1 | 39,305.887 | 39,430.238 | 124.351 | 39,932.101 |
| Windows | 2 | 39,364.402 | 39,487.148 | 122.746 | 39,921.039 |
| Windows | 3 | 39,300.521 | 39,420.525 | 120.004 | 39,946.495 |
| Linux | 1 | 42,687.077 | 43,005.876 | 318.799 | 43,423.485 |
| Linux | 2 | 44,860.440 | 45,184.661 | 324.221 | 45,673.702 |
| Linux | 3 | 39,391.897 | 39,703.099 | 311.202 | 40,150.970 |

The Java hook work outside the JNI run is approximately 0.3% of total hook time on Windows and 0.7–0.8% on Linux. JNI boundary/wrapper work is not the main bottleneck. The Native computation performed inside the JNI call consumes almost all of the measured hook interval.

### Native DBT steady-state profile

The opt-in C++ profile reports after 4,096 DBT run calls. In the steady-state profile after region compilation, representative intervals show:

| Platform | Region lookup (ms) | Generated native execution (ms) | Native region calls | Region builds | LRU evictions |
|---|---:|---:|---:|---:|---:|
| Windows | 410.147 | 856.611 | 17,070,576 | 0 | 0 |
| Linux | 419.222 | 937.812 | 17,070,628 | 0 | 0 |

These are sampled internal totals, not whole-process wall time. Region lookup is substantial relative to generated function execution and is a concrete optimization candidate. The profile also reports no steady-state region evictions. Initial profile intervals include JIT build/optimization/code-generation costs and must be kept separate from warmed execution.

## 5. Multi-vCPU scaling and parallelism status

The 1/2/4-vCPU test is a synthetic integer loop with one-second warm-up and three-second measurement. It tests the current scheduler, not true parallel execution.

| Platform | 1 vCPU aggregate MIPS | 2 vCPU aggregate MIPS | 4 vCPU aggregate MIPS |
|---|---:|---:|---:|
| Windows | 354.467 | 357.667 | 359.553 |
| Linux | 236.223 | 238.060 | 239.908 |

Aggregate throughput is nearly flat as vCPU count increases. Each hart's individual throughput falls roughly in inverse proportion to Hart count. Source inspection confirms why: `R5Board.stepHarts()` calls each Hart's `step()` sequentially; `VmExecutionWorker` uses a single-thread scheduled executor; `SednaVm.executeInstructions()` is synchronized and holds `sharedRamExecutionLock` around the board step. Native DBT is explicitly single-hart only.

Therefore the current multi-vCPU implementation is time-sliced, not parallel. The release requirement for parallel execution remains unimplemented.

## 6. Phase 1 conclusion

The benchmark and diagnostics have been collected, but the counter-accounting discrepancy described above means that Phase 1 is **not yet complete**. The six measurement items cannot be accepted until the following correction is validated:

1. Preserve a VM-lifetime retired-instruction total across guest-issued system resets while leaving each hart's architectural `minstret` CSR reset semantics unchanged.
2. Emit guest SYSCON reset/poweroff deltas and capture total retired instructions, Native retired instructions, and Native metrics in one VM execution-monitor snapshot.
3. Emit both final-window `mips` (wall-clock denominator) and `execMips` (board-step CPU-time denominator) over the same 30-second measurement interval.
4. Fail the benchmark if Native retired instructions exceed VM-lifetime retired instructions or if the execution-time window is invalid.
5. Pass the Sedna reset regression test and MineRISCraft integration test on Windows and Linux, then repeat the actual-firmware Interpreter/Native measurements three times per platform.

The above correction is implemented in the current working branches and is awaiting validation in [Cross-platform Native DBT #251](https://github.com/nestaida4096/MineRISCraft/actions/runs/51038264800) and the corresponding manual build. Until those results pass and artifacts confirm aligned counters, **Phase 1 remains in progress**. Phase 2 must not start.

## 7. Execution-mode review

Current recommendation:

- Keep Sedna Interpreter as the default, reference implementation, and correctness fallback.
- Keep LLVM ORC Native DBT opt-in. It is faster in this #242 workload on both runners, but remains far below 5,000 MIPS/vCPU and remains single-hart.
- Do not replace JNI solely to reduce boundary overhead: measured hook-minus-JNI time is below 1% of the hook total.
- Prioritize experiments that target Native region dispatch and JIT code quality. The #242 single-run tuning sweeps suggest Linux may benefit from IR O2/codegen O1 (425.832 MIPS in one run) and O3 codegen (386.199 MIPS), while Windows did not show the same improvement. These are single runs and are not approved as defaults; each candidate requires three-to-five repeats on both platforms.
- A JVM-bytecode/MethodHandle DBT is a worthwhile isolated proof-of-concept candidate. It could use HotSpot compilation and avoid native runtime packaging, but JNI avoidance alone is not expected to provide a material gain; generated code and dispatch efficiency must be measured.
- True parallel Hart execution is a separate scheduler and memory-model project. It requires concurrent guest RAM semantics, LR/SC/AMO correctness, device/MMIO synchronization, interrupt arbitration, and safe reset/stop barriers. Replacing the executor without addressing those invariants is not safe.
- Do not switch to an external QEMU process for production without a separate IPC/device/memory integration study.

No execution mode default was changed by this review. The next useful experiment is a repeated cross-platform comparison of the best JIT configurations, followed by a narrowly scoped JVM-bytecode DBT prototype and a separate parallel-Hart scheduler design.

## 8. Counter-accounting correction (in progress)

The #242 Linux Native counter discrepancy is consistent with guest-issued SYSCON hard resets: Sedna resets each hart's architectural `minstret` to zero, while a host-side Native execution counter is cumulative. MineRISCraft previously derived the VM total directly from the current per-hart `minstret`, so a reset during the measurement window could make the total move backwards.

The current implementation addresses this without changing guest-visible CSR behavior:

- Sedna `R5Board` accumulates each hart's `minstret` immediately before a board reset, then reports VM-lifetime totals. The per-hart architectural CSR still resets to zero.
- Sedna counts guest-issued SYSCON reset and poweroff operations separately.
- MineRISCraft `SednaVm` uses the board's lifetime totals and exposes an execution-accounting snapshot that captures total retired instructions, guest reset/poweroff counts, Native metrics, and board-step time while holding the VM execution monitor.
- The actual-firmware benchmark compares Native retired instructions to the VM-lifetime total, prints reset/poweroff deltas, and fails on counter mismatch.
- The benchmark now reports a final-window `execMips` based on the same retired-instruction delta and the matching `boardStepNanos` delta.

Relevant commits:
- Sedna counter accumulation: `c96f96b`
- Sedna reset regression test (final corrected assertion): `e15847d`
- MineRISCraft VM lifetime accounting: `6629943`, `ad39f56`
- MineRISCraft reset integration test (final corrected assertion): `dd819a4`
- Benchmark counter validation: `174baff`
- Final-window `execMips`: `0e0e712`
- Execution-time-window validation: `c460469`

The final cross-platform run has not completed yet. Replace this in-progress status and the provisional #242 performance table with the corrected #251 results once both OS jobs and all packaging smoke tests pass.
