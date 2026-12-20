# MineRISCraft Roadmap

## Performance and usability goals

The VM performance target is **at least 5,000 MIPS per vCPU**, with an ideal target of approximately **10,000 MIPS per vCPU**. These are per-vCPU targets, not aggregate VM throughput targets.

The number of vCPUs assigned to a guest must be configurable. The implementation must account for the host's available CPU resources and must not assume that every guest should use the same vCPU count.

A VM is only considered practically usable when a desktop environment can boot and remain responsive. Firmware boot and headless benchmarks are diagnostic milestones, not final acceptance tests.

### Acceptance criteria

1. **Single-vCPU throughput**
   - Measure per-vCPU retired guest instructions divided by elapsed wall-clock time.
   - Reach at least 5,000 MIPS on sustained, representative guest workloads; approximately 10,000 MIPS is the stretch target.
   - Report interpreter and Native DBT results separately, including cold-start cost, steady-state throughput, fallback count, and correctness validation.
   - Keep Native DBT opt-in until cross-platform parity and runtime stability are established.

2. **Configurable multi-vCPU guests**
   - Allow a guest's vCPU count to be selected within configured per-guest and host-wide limits.
   - Validate 1, 2, and 4-vCPU configurations, reporting both each vCPU's throughput and aggregate throughput.
   - Preserve fairness and bounded scheduling; report scheduling delay, per-vCPU progress, and host CPU utilization.
   - Verify shared-RAM visibility, LR/SC and AMO behavior, memory ordering, CLINT timer/software interrupts, PLIC routing and claim/complete behavior, reset behavior, and guest-visible device-tree topology.
   - Do not advertise or enable SMP until those correctness tests pass on both Linux and Windows native builds.

3. **Desktop usability**
   - Boot a desktop guest and verify display updates, keyboard and pointer input, window interaction, and multiple applications.
   - Keep the desktop responsive under sustained CPU and I/O load.
   - Measure desktop workloads separately from firmware-only and synthetic instruction benchmarks.

## Current baseline and evidence

### Native DBT / firmware baseline

The headless firmware benchmark exercises the production VmExecutionWorker and VmRuntimeManager.createPrepared() path. It does not start Minecraft and does not validate a desktop guest.

Run [#150](https://github.com/nestaida4096/MineRISCraft/actions/runs/50599430841) reported approximately:

| Platform | Interpreter | Native DBT |
| --- | ---: | ---: |
| Linux x86-64 | 204.73 MIPS | 198.87 MIPS |
| Windows x86-64 | 134.73 MIPS | 104.33 MIPS |

The native run count and instruction accounting showed roughly 62,500 guest instructions per native invocation, with only a few dozen interpreter fallbacks and no InterpreterRequired events. Raising the native batch size further is therefore not the primary optimization path.

Run [#151](https://github.com/nestaida4096/MineRISCraft/actions/runs/50602238721) compared O1 and O2 code generation on the production firmware workload. The results were:

| Platform | O1, region 16 | O2, region 16 | O2, region 64 |
| --- | ---: | ---: | ---: |
| Linux x86-64 | 125.57 MIPS | 123.93 MIPS | 120.07 MIPS |
| Windows x86-64 | 161.38 MIPS | 153.96 MIPS | 157.39 MIPS |

O2 did not improve this workload. Keep O1 as the default until a repeatable, workload-representative comparison demonstrates a benefit. The Native DBT remains opt-in.

Synthetic worker benchmarks have reached higher throughput than the firmware workload, but they are not interchangeable with firmware or desktop measurements. Do not use synthetic results as proof that the per-vCPU target has been met.

### Next single-vCPU optimization comparison

The O2 full-codegen comparison did not improve the firmware workload. The diagnostic workflow now separately compares O3 machine-code generation with O1 IR optimization, and O2 IR optimization with O1 machine-code generation, keeping region size at 16. O1 remains the default until both platforms show a repeatable improvement.

## Workstreams

### 1. Single-vCPU Native DBT throughput

- Profile instruction mixes and generated host code on the actual firmware and representative desktop workloads.
- Prioritize branch-heavy execution, loads/stores, address translation, and device-boundary costs.
- Preserve precise traps, interrupt observation, MMIO side effects, code-write invalidation, and interpreter fallback semantics.
- Benchmark each optimization on Linux and Windows with identical guest workloads. Adopt an optimization only when correctness tests pass and throughput improves consistently.

### 2. Configurable vCPU allocation and SMP correctness

The initial guest-visible multi-hart implementation is now present on the diagnostic branches:
- Sedna's `R5Board` can construct 1..64 interpreter harts over one shared physical memory map, assigns architectural `mhartid` values, resets all harts, and publishes all CPU nodes and the CPU map in the device tree.
- CLINT is connected to every hart. PLIC now has an M/S context pair per hart and publishes `interrupts-extended` routes.
- Interpreter stores invalidate another hart's LR/SC reservation only when the physical write range overlaps the reserved address. Shared RAM host/DMA writes use the same range check and, together with VM reset/DTB reinitialization, are serialized against guest execution batches.
- MineRISCraft exposes a 1..4 vCPU selection in the VM manager, transports it to the server, and reserves per-VM plus server-wide vCPU capacity.
- The scheduler distributes one aggregate instruction/cycle budget across harts with rotating remainders. Reset restores all harts and resets scheduler rotation. This is a time-sliced interpreter implementation, not parallel host-thread execution.
- Native DBT remains available for one vCPU. When Native DBT is opted in but a guest requests multiple vCPUs, MineRISCraft explicitly selects the interpreter and logs the reason; Native multi-hart execution is not enabled.

The following gaps remain before SMP can be considered production-ready:
1. Confirm the Sedna multi-hart regression suite on Windows and Linux, including PLIC M/S routing, CLINT MSIP/MTIP, shared RAM, AMO, overlapping and non-overlapping LR/SC invalidation, reset, DTB topology, and cycle-budget fairness.
2. Confirm MineRISCraft reservation, UI/network, aggregate instruction-budget and per-hart benchmark tests on both platforms.
3. Implement true parallel host-thread execution only after shared-memory, atomic, interrupt and device synchronization can be proven under concurrent harts.
4. Add Native DBT multi-hart code/memory-coherence support before allowing Native execution with more than one vCPU.
5. Boot real multi-hart firmware and guest operating systems, then validate the 1/2/4-vCPU configurations and desktop responsiveness.

Until those checks pass, multi-vCPU interpreter guests are an experimental diagnostic feature. Do not claim parallel scaling or the per-vCPU MIPS target from the time-sliced benchmark alone.

## Current status

- [x] UART MMIO handoff correctness improved and covered by differential tests.
- [x] Native DBT batch increased to 65,536 instructions; stop requests remain checked at guest instruction boundaries.
- [x] Linux and Windows packaged-runtime smoke tests passed in Run #150.
- [x] O1/O2 firmware comparison completed in Run #151; O1 retained.
- [ ] Reach 5,000 MIPS per vCPU on representative sustained workloads (10,000 MIPS ideal); current firmware Native DBT is far below target.
- [x] Add guest-visible 1..4 vCPU selection, vCPU reservation ceilings, and a time-sliced interpreter multi-hart foundation on diagnostic branches (CI validation pending).
- [x] Add per-hart PLIC/CLINT routing, CPU topology, address-aware LR/SC invalidation, and a per-hart 1/2/4-vCPU interpreter benchmark (CI validation pending).
- [ ] Validate the new multi-hart regression suite and benchmark on Linux and Windows.
- [ ] Implement parallel host-thread execution with proven shared-memory and device synchronization.
- [ ] Add Native DBT multi-hart code/memory coherence before enabling Native DBT on multi-vCPU guests.
- [ ] Boot and validate a responsive desktop guest under load.

### Cross-platform validation update (2026-12-20)

- Run [#151](https://github.com/nestaida4096/MineRISCraft/actions/runs/50602238721) completed successfully on Linux and Windows. Its O2 machine-code generation variants did not beat the O1 baseline on either platform; O1 remains the production default.
- Run [#183](https://github.com/nestaida4096/MineRISCraft/actions/runs/50607009090) passed the Linux Native DBT CTest suite, but the Sedna multi-hart composite test task failed on both platforms before MineRISCraft integration tests and the 1/2/4-vCPU benchmark could execute. The four reported cases were shared-RAM/AMO visibility, DTB PLIC interrupt routes, rotating small-budget fairness, and cross-hart LR/SC invalidation.
- The matching Sedna branch subsequently received test setup/measurement corrections and a physical-address-based LR/SC reservation-tracking fix (latest inspected Sedna commit: `e099e8c196e964f740dd0002a71c620b7cf53cb1`). These changes must be revalidated by a new MineRISCraft cross-platform workflow; Run #183 must not be treated as a successful SMP validation.
- MineRISCraft currently exposes a 1..4 vCPU creation setting, validates per-guest and host-wide reservations, schedules harts time-sliced under one aggregate instruction budget, and explicitly falls back to the interpreter for multi-vCPU guests when Native DBT is opted in. This is not parallel host-thread execution. Native DBT remains single-vCPU and opt-in.
- Single-vCPU work continues with O1 retained while separately measuring O3 machine-code generation and O2 IR optimization with O1 codegen. No optimization is promoted without correctness and repeatable Linux/Windows throughput evidence.
- The 5,000 MIPS/vCPU target (10,000 ideal), real desktop boot/responsiveness, true parallel host execution, and Native DBT multi-vCPU code/memory coherence remain unachieved acceptance items.
- Run [#184](https://github.com/nestaida4096/MineRISCraft/actions/runs/50607764717) used the Sedna LR/SC fix and passed 15 of 16 multi-hart tests on Linux; the remaining failure confirmed that the R5Board-owned PLIC Device Tree provider was not registered, so the DTB omitted `interrupts-extended`. The same root cause is expected on Windows pending that job's result.
- Sedna commit [`900722a`](https://github.com/nestaida4096/sedna/commit/900722a1a47ed7ac2d9dd244892ab9bf99523959) now registers the board's built-in CLINT and PLIC Device Tree providers from `R5Board`. Run #184 cannot include this later dependency change; the next cross-platform workflow must verify it before the SMP correctness item is checked off.


### 2026-12-20 — Cross-platform MIPS and configurable-vCPU validation (Run #189)

Run [#189](https://github.com/nestaida4096/MineRISCraft/actions/runs/50610360155) completed successfully on Linux and Windows. Native CTest, Sedna's 16 multi-hart tests, runtime fallback, MineRISCraft Java/JNI differential tests, the two-vCPU VM-manager integration test, 1/2/4-vCPU benchmarks, firmware benchmarks, Native DBT timing profile, optimization comparisons, multi-platform JAR packaging, payload SHA-256 validation, and final Linux/Windows packaged-JAR smoke tests all passed.

#### vCPU scaling (3-second headless interpreter worker benchmark)

| vCPUs | Linux MIPS per hart | Linux aggregate MIPS | Windows MIPS per hart | Windows aggregate MIPS |
|---:|---:|---:|---:|---:|
| 1 | 233.46 | 233.46 | 197.65 | 197.65 |
| 2 | 118.45 | 236.89 | 99.54 | 199.08 |
| 4 | 59.87 | 239.47 | 49.60 | 198.39 |

All cases reported validation=PASS. Aggregate throughput remains nearly constant as vCPU count rises, while per-hart throughput falls approximately as 1 / vCPU_count. This is expected for the current single-host-thread, time-sliced R5Board.stepHarts implementation. Configurable 1..4 vCPU allocation, reservation accounting, shared-RAM execution, per-hart progress, fair scheduling and functional correctness are validated; host-parallel SMP is not implemented. Multi-vCPU guests continue to use the interpreter even when Native DBT is requested, because Native DBT cross-hart code/data coherence is not complete.

#### Actual firmware and synthetic worker throughput

| Platform | Firmware Interpreter | Firmware Native O1 | Synthetic worker Interpreter | Synthetic worker Native O1 |
|---|---:|---:|---:|---:|
| Linux x86-64 | 144.61 MIPS | 170.03 MIPS | 225.77 MIPS | 3,026.04 MIPS |
| Windows x86-64 | 118.55 MIPS | 91.74 MIPS | 186.97 MIPS | 1,538.59 MIPS |

These firmware measurements execute OpenSBI/EDK2 through the production VmExecutionWorker in a headless process; they do not start Minecraft or a desktop GUI. Compare Interpreter/Native ratios within the same OS run only: host-runner performance varies. Native DBT retired almost all measured firmware instructions (Linux: about 5.095B of 5.101B, 27 fallbacks; Windows: about 2.747B of 2.753B, 24 fallbacks; interpreterRequiredCount=0). Frequent interpreter fallback is therefore not the primary explanation for the low firmware MIPS.

The 5,000 MIPS/vCPU target and 10,000 ideal remain unmet by a large margin. Even the synthetic worker Native DBT results are below 5,000 MIPS on both platforms. Interpreter remains the default; Native DBT remains opt-in.

#### Native DBT optimization comparison

O1 remains the default. Relative to each platform's O1 firmware baseline:
- Linux: O2 codegen/region16 +1.49%, O2 codegen/region64 -8.7%, O3 codegen +1.35%, IR O2 with O1 codegen -2.22%.
- Windows: O2 codegen/region16 +5.7%, O2 codegen/region64 +2.0%, O3 codegen +6.36%, IR O2 with O1 codegen +4.24%; all variants still remained below the Windows Interpreter firmware result.

The small, platform-dependent gains do not justify promoting O2/O3 or changing the production optimization default.

#### Profile findings and next performance work

The detailed profile found low lock wait time, but long coarse-grained RAM execution-lock hold time (about 2.9–3.0 seconds per Linux profiling window and 4.4–4.8 seconds per Windows window). Region lookup consumed about 0.44–0.45 seconds per Linux window and 0.60–0.62 seconds per Windows window, with roughly 33–34 million candidate checks per window. The initial JIT region-build/optimization/codegen cost was also substantial. Timing-profile MIPS is instrumented and must not be compared directly with production benchmark MIPS.

The next optimization addresses region lookup first: cache the first regular/scheduler candidate for each guest block PC while preserving insertion-order selection and recalculating the cache only when a region is invalidated or evicted. This is being validated separately in Run #195: https://github.com/nestaida4096/MineRISCraft/actions/runs/50613657866. Only after that regression and performance comparison should further optimization be selected.

True host-parallel SMP remains a separate architectural requirement. It needs safe shared-RAM and AMO/LR-SC synchronization, thread-safe CLINT/PLIC interrupt state, lock-order/deadlock analysis, and a Native DBT memory-coherence design that removes long global RAM serialization without weakening correctness. Do not enable multi-vCPU Native DBT or parallel hart execution before those checks pass.

The practical desktop acceptance criterion remains unverified: boot a desktop-capable guest, render the GUI, accept keyboard/mouse input, and keep interaction responsive under sustained load. Headless firmware and worker benchmarks are necessary intermediate measurements, not desktop validation.
