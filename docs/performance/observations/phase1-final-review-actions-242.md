# Phase 1 final measurement and execution-mode review — Actions #242

Date: 2026-12-22  
Branch: `perf/native-register-sync-batching`  
HEAD: `6fdd84b4d80f919f15986d9cc4e294c6f713ba27`  
Previous baseline run: [Cross-platform Native DBT #241](https://github.com/nestaida4096/MineRISCraft/actions/runs/51008305633)  
Validation run: [Cross-platform Native DBT #242](https://github.com/nestaida4096/MineRISCraft/actions/runs/51022175351)  
Manual build: [Manual Build #58](https://github.com/nestaida4096/MineRISCraft/actions/runs/51022175185)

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

This demonstrates a Native speedup in both platform jobs for this firmware workload. It does not meet the release requirement: every Native run is below 5,000 MIPS/vCPU. The minimum Native run is 303.237 MIPS on Windows and 319.999 MIPS on Linux, only about 6.1–6.4% of the stated 5,000 MIPS minimum.

### Rolling `execMips` diagnostic

The benchmark's final result does not emit a single 30-second `execMips` summary. The values below are instead the median of each process's valid five-second verbose progress windows, followed by the median across the three process medians. Do not merge these with the final 30-second `mips` result above.

| Platform | Mode | `execMips` median |
|---|---|---:|
| Windows | Interpreter | 226.037 |
| Windows | Native DBT | 308.785 |
| Linux | Interpreter | 149.896 |
| Linux | Native DBT | 316.615 |

The rolling-window `execMips` median indicates Native gains of approximately 36.6% on Windows and 111.2% on Linux. A future benchmark should add an explicitly aligned final `execMips` aggregate, rather than depending only on rolling samples.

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

All six Phase 1 measurement items are now satisfied:

1. Fixed and ran the same firmware/VM/Java benchmark conditions per platform.
2. Collected final `mips` and rolling `execMips` for Interpreter and Native.
3. Collected Native run count, retired instructions, fallback counts, and fallback reason.
4. Calculated average instructions per Native run.
5. Compared board-step, manager, guest-I/O, scheduler/batch, and GC diagnostics.
6. Classified the dominant cost: Native computation and region dispatch inside the DBT are the principal execution-time consumers; JNI wrapper overhead, fallback work, scheduler overhead, and GC do not explain the majority of the measured cost.

**Phase 1 is complete as a measurement/classification milestone.** This does not mean the release performance requirement is met. Phase 2 implementation and later phases are not included in this completion.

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
