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

## Workstreams

### 1. Single-vCPU Native DBT throughput

- Profile instruction mixes and generated host code on the actual firmware and representative desktop workloads.
- Prioritize branch-heavy execution, loads/stores, address translation, and device-boundary costs.
- Preserve precise traps, interrupt observation, MMIO side effects, code-write invalidation, and interpreter fallback semantics.
- Benchmark each optimization on Linux and Windows with identical guest workloads. Adopt an optimization only when correctness tests pass and throughput improves consistently.

### 2. Configurable vCPU allocation and SMP correctness

The current MineRISCraft/Sedna platform is single-hart:
- Sedna's R5Board currently owns one CPU and publishes one CPU node in its device tree.
- CLINT already has per-hart state, but the PLIC currently exposes only one hart's M/S interrupt contexts.
- MineRISCraft's guest resource limits and reservation accounting currently reserve one CPU per guest.
- Shared-memory LR/SC/AMO behavior and cross-hart reservation invalidation are not yet proven for multiple CPUs. Sedna also documents limitations around memory fences.

Implement SMP in dependency order:
1. Add multi-hart CPU ownership, scheduling, reset, and device-tree topology in Sedna.
2. Add per-hart PLIC contexts and verify CLINT timer/software interrupt routing.
3. Make reservation accounting and VM creation APIs accept configurable vCPU counts with per-guest and host-wide ceilings.
4. Establish shared-RAM atomicity and ordering, including cross-hart LR/SC invalidation and Native DBT code/memory coherence.
5. Add 1/2/4-vCPU guest tests and per-vCPU/aggregate throughput benchmarks on Linux and Windows.
6. Enable multi-vCPU configurations only after those tests pass. Until then, keep the production default at one vCPU and reject unsupported counts rather than presenting a single-hart guest as SMP.

## Current status

- [x] UART MMIO handoff correctness improved and covered by differential tests.
- [x] Native DBT batch increased to 65,536 instructions; stop requests remain checked at guest instruction boundaries.
- [x] Linux and Windows packaged-runtime smoke tests passed in Run #150.
- [x] O1/O2 firmware comparison completed in Run #151; O1 retained.
- [ ] Reach 5,000 MIPS per vCPU on representative sustained workloads.
- [ ] Implement and validate configurable multi-hart guests, including shared-memory atomicity and interrupt routing.
- [ ] Validate 1/2/4-vCPU scaling and per-vCPU fairness on Linux and Windows.
- [ ] Boot and validate a responsive desktop guest under load.
