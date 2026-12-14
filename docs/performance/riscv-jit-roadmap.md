# RV64 JIT execution-engine roadmap

## Goal

Raise MineRISCraft's measured guest throughput from the current approximately
9.56 MIPS baseline toward 1,000-2,000 MIPS without weakening RV64GC, privileged
architecture, memory, interrupt, or MMIO correctness.

## Findings from the current Sedna integration

MineRISCraft currently delegates each execution batch to `R5Board.step()`.
Sedna's CPU is not a simple one-instruction-at-a-time switch interpreter:

- `R5CPUBase.step()` enters a hot interpreter loop.
- `R5CPUBase.interpret()` fetches and executes traces within a page.
- `R5CPUImpl` is generated source and contains the RV32/RV64 decode/execute
  paths, including the trace loop.
- The CPU's architectural state, TLBs, fetch path, and interpreter entry points
  are mostly private or package-private.

Consequently, an independent JIT in MineRISCraft cannot safely reuse Sedna's
instruction semantics through the public `R5CPU` API. Reimplementing the full
ISA outside Sedna would duplicate delicate behavior for traps, CSRs, privilege
transitions, Sv39, atomics, floating point, interrupts, and MMIO.

The appropriate integration point is inside the `li.cil.sedna.riscv` package,
either as a maintained Sedna fork or as an upstreamable Sedna extension. The
existing interpreter must remain available as the correctness fallback.

## Phase 0: reproducible baseline

Run the manual deterministic benchmark:

```bash
./gradlew :common:benchmarkVm
```

Optional arguments are warm-up instructions, measured instructions, and batch
size, all as multiples of four:

```bash
./gradlew :common:benchmarkVm --args="40000000 100000000 100000"
```

The benchmark is a tight RV64I integer loop. It is useful for measuring JVM
warm-up and Sedna's best-case dispatch/ALU throughput, but it is not a proxy for
Linux, UEFI, memory-heavy workloads, or Minecraft tick performance. Compare
results on the same host, JVM, power profile, and build.

## Phase 1: Sedna integration prototype

Implement the first JIT prototype inside the CPU implementation boundary:

1. Preserve Sedna's current trace interpreter as the baseline and fallback.
2. Add hotness counters keyed by guest code page/basic-block entry.
3. Decode only through Sedna's existing instruction definitions and semantics.
4. Compile a restricted, well-tested RV64I integer subset to JVM bytecode first.
5. Route unsupported instructions, MMIO, traps, privilege changes, and complex
   memory operations to the interpreter until their compiled semantics exist.
6. Keep guest architectural state authoritative and synchronize it at every
   block exit, exception, interrupt, and debugger boundary.
7. Add explicit invalidation for writes to executable pages, device-map changes,
   translation changes, and instruction-cache synchronization.

A compiled block must never run across an architectural boundary that requires
Sedna to process an interrupt, exception, timer event, debug breakpoint, or
scheduler instruction budget.

## Phase 2: correctness gates

Before enabling JIT by default, compare interpreter and JIT state after identical
instruction sequences:

- PC and all integer registers
- floating-point registers and flags when supported
- CSR and privilege state
- retired instruction and cycle counters
- memory contents and MMIO side effects
- trap cause, trap value, and exception PC
- interrupt delivery and return behavior
- self-modifying code and instruction-cache synchronization

Run the existing Sedna ISA tests and MineRISCraft boot tests against both
backends. The current integration selects the bundled Windows x64 Native
backend automatically for its supported M-mode RAM subset; unsupported
privilege, MMU, interrupt, device, and instruction paths remain on Sedna.
Any expansion beyond that subset remains gated on differential coverage.

## Phase 3: performance gates

Measure separately:

- synthetic integer loop
- load/store and branch-heavy microbenchmarks
- firmware boot throughput
- Linux boot throughput
- steady-state guest workload while Minecraft is active

Report warm-up time, compilation time, code-cache size, MIPS, and fallback
frequency. Do not use synthetic-loop MIPS as the sole acceptance criterion.

## Non-goals for the first prototype

- Replacing the whole Sedna CPU implementation at once.
- Reimplementing the full RV64GC ISA in a second independent emulator.
- Replacing Sedna's complete architectural CPU with a platform-specific Native/JNI backend.
- Sacrificing architectural correctness to increase the MIPS counter.
