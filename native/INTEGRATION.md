# Minecraft / Sedna integration plan

## Current boundary

The existing Sedna interpreter remains the correctness fallback.
An experimental NativeR5Cpu adapter is installed through R5Board's CPU
factory when a supported Native DBT runtime is embedded in the release JAR.
On unsupported platforms or builds without the runtime, Sedna's default CPU
is selected. Set -Dmineriscraft.nativeDbt=false to force the interpreter, or
-Dmineriscraft.nativeDbt=true to explicitly request a Native DBT attempt for
development/testing. The MineRISCraft Gradle settings use the sibling ../sedna
checkout (the feature/mineriscraft-cpu-factory-2.1.0 branch) as a composite
build. Override the location with -PsednaDir=/path/to/sedna when needed.

This adapter is deliberately restricted to RV64 M-mode with MPRV clear and a
single contiguous PhysicalMemory region beginning at 0x80000000. S/U mode,
including Sv39, remains entirely on Sedna. M-mode with MPRV set also remains
on Sedna because data accesses then use MPP's effective privilege and may
require page translation and permission checks. Native selection does not
change this boundary; a normal Linux boot workload still executes privileged
and supervisor work through Sedna.

SYSTEM instructions are not partially emulated by the DBT. CSR accesses,
ECALL/EBREAK, WFI, MRET/SRET, SFENCE.VMA, and other privileged encodings are
handed back to Sedna at the faulting instruction boundary; Sedna alone decides
whether each encoding is legal in the current privilege mode, performs CSR
side effects, changes privilege, updates trap state, and flushes its translation
caches. The adapter re-executes the instruction through Sedna after the native
prefix has been synchronized. The native decoder stops before SYSTEM opcodes
other than EBREAK, retains the exact PC, and returns this dedicated exit to
both C ABI and JNI callers. This conservative boundary prevents a legal CSR
instruction from being mistaken for a completed Native operation and prevents
the DBT from inventing an architectural trap based only on its incomplete CSR
model.

A C ABI shared library is now built as mineriscraft_rv64_dbt. The exported
header is native/include/mineriscraft/rv64_dbt_c.h. It deliberately avoids
exposing C++ classes, LLVM types, STL containers, or exceptions across the ABI.
The C ABI reports host/API errors through a return code and caller-owned error buffer. Guest exceptions are successful precise exits, identified by exit_reason and the fault metadata fields.

## JNI adapter status

The Java-facing NativeRv64Dbt owner and JNI adapter now exist. The owner
exposes create / close, bounded run, stop / clear-stop, code invalidation and
cached-block diagnostics. The JNI implementation calls the C ABI only; Java 21
does not depend on LLVM headers or C++ object layout.

CPU state currently crosses JNI as a fixed 46-element long array and is copied
field-by-field into the C ABI POD. Guest RAM can be supplied either as a
caller-owned writable direct ByteBuffer or as Sedna PhysicalMemory with a
non-zero getHostAddress(). The latter path passes Sedna's existing native
allocation directly to the DBT without copying; the Java owner retains the
PhysicalMemory object so its allocation remains reachable. The DBT must be
closed before that PhysicalMemory is closed. Both paths require stable RAM that
is not modified concurrently with native execution. The native pointer is
borrowed only for the duration of each run call.

A manual Java-to-JNI smoke test is available through
`./gradlew :common:testNativeDbtJni`. It checks bounded execution, register /
PC state transfer, external code write invalidation, translated-block caching,
and direct execution over Sedna PhysicalMemory. It also exercises a sliced
direct ByteBuffer and rejects heap, read-only, empty, and guest-address-overflow
buffers before native execution. This verifies the RAM pointer bridge only; it
does not establish R5Board CPU integration or architectural trap delivery.

The JNI boundary validates both address spaces independently. Guest
`ram_base + ram_size` is checked as an unsigned 64-bit range; the borrowed
host pointer plus capacity is checked against `uintptr_t` and `size_t`
before it is dereferenced. Direct-buffer capacity must be positive, and
`GetDirectBufferAddress` must return a usable pointer. The PhysicalMemory
constructor retains the backing object and validates the guest range before
creating the native handle. A sliced ByteBuffer intentionally exposes only its
remaining region because the Java owner stores a slice and uses that slice's
capacity.

The JNI adapter currently transfers the architectural state through a fixed
46-element Java long array, converting it field-by-field to the C ABI POD.
The C API copies architectural registers into an internal native CpuState for
each call and copies them back at return. The guest RAM pointer is borrowed
only for the duration of execution and is not owned by the DBT.

The C ABI state structure is copied field-by-field; it is not reinterpreted as
the C++ CpuState type. Its stop_requested byte is output-only. Requests must
use mcrv64_dbt_request_stop / mcrv64_dbt_clear_stop so the active native run
uses atomic safe-point polling. An active-run stop request is consumed by that
run and must not remain latched into the next run. exit_reason values and
supported synchronous exception causes are documented in rv64_dbt_c.h.

## Sedna integration sequence

1. Add a Java NativeRv64Dbt owner and JNI adapter without changing SednaVm.
   This now includes a zero-copy path over Sedna PhysicalMemory when its native
   address is available. The Sedna fork
   `nestaida4096/sedna`, branch
   `feature/mineriscraft-cpu-factory-2.1.0`, also exposes an R5CPUFactory
   constructor on R5Board while retaining the default Sedna CPU.
2. Add a runtime capability probe. If the native library, CPU architecture,
   direct memory, or required ISA subset is unavailable, select Sedna.
3. Introduce an execution-engine interface implemented by the current Sedna
   runner and a native runner. Keep Sedna as the default until acceptance.
4. Complete the memory-coherency bridge. Translated CPU stores now trigger
   automatic overlap checks and invalidation at a precise instruction boundary.
   External writes still require notifications: firmware writes, DMA, VirtIO
   devices, debugger writes and host memory loads.
   Page aliases must invalidate by physical backing range, not only virtual PC.
5. Add an interrupt handoff. The scheduler requests a native stop, receives the
   exact retired count and PC/register state, then performs architectural
   interrupt/trap delivery in the platform CPU layer. A host stop request is
   only a precise exit; it does not implement RISC-V trap delegation.
6. Complete exception handoff. The native engine returns precise exits for
   illegal instructions, instruction access faults and instruction-address
   misalignment, including fault PC, instruction/value and RISC-V cause code.
   Direct C ABI consumers must deliver these as architectural traps. The
   NativeR5Cpu adapter instead synchronizes completed work and re-runs the
   faulting instruction through Sedna so Sedna retains trap/MMIO/page-fault
   ownership.
7. The first R5CPU adapter now exists. It resolves the mapped PhysicalMemory
   lazily, executes only in RV64 M-mode with MPRV clear, and falls back to
   Sedna for S/U mode, untranslated fetches, unsupported instructions and
   native guest exceptions. It is opt-in and is not a complete memory-region
   bridge: the DBT still sees only the contiguous RAM at 0x80000000.
8. External code invalidation is conservative. The adapter invalidates code
   translations at each new CPU scheduler cycle window and after a Sedna
   fallback. MineRISCraft's CoherentPhysicalMemory wrapper also intercepts
   scalar and bulk Java-side RAM stores (including MemoryMaps/DescriptorChain
   DMA), serializes them against CPU execution, and invalidates code plus
   LR/SC reservations immediately. Raw-pointer writers must still use
   NativeR5Cpu.withExternalRamWrite; bypassing both paths is prohibited.
9. A differential harness now runs deterministic RV64I workloads through
   default Sedna and NativeR5Cpu, comparing integer registers, PC, retired
   count and RAM. It covers host code rewrites through the serialized
   `withExternalRamWrite` API, debugger `storeDebug` writes, and DMA writes
   through the same `MemoryMaps.store` path used by VirtIO DescriptorChain.
   The coherent-RAM regression verifies that DMA invalidates an outstanding
   LR/SC reservation for both Interpreter and Native CPUs. It also verifies
   `invalidateCaches()` clears Native translations and maps a separate MMIO
   device outside the contiguous RAM window to prove Native store/load exits
   are handled by Sedna. Native C++ tests cover FENCE.I retranslation, precise
   out-of-range accesses, misaligned load/store exits, and cross-end memory
   accesses. Run the differential harness with
   `./gradlew :common:testNativeSednaCpu`.
10. Sv39 is not implemented in the native engine. The adapter explicitly
    leaves S/U mode and MPRV data accesses to Sedna; page-table translation,
    access permissions, A/D-bit updates, page faults and SFENCE.VMA semantics
    remain owned by Sedna. The Phase 4 integration regression now constructs
    three-level Sv39 page tables, maps distinct S-mode and U-mode executable
    pages, performs an MPRV S-mode load, executes MRET and SRET, delivers a
    U-mode ECALL to an M-mode trap handler, and compares the full integer
    register state, PC, retired count, mcycle, cycle debt, SATP and mcause
    between the default interpreter and NativeR5Cpu. It also requires Native
    to execute a safe M-mode prefix and then report interpreter handoffs for
    the privileged/MMU-sensitive path. This validates the integration boundary;
    it does not claim Native Sv39 translation.

The VM exposes Native diagnostics through
`SednaVm.nativeExecutionMetrics()` and `VmRuntimeManager.GuestInfo`: engine
availability, Native hook/run counts, Native retired instructions, interpreter
fallback count and rate, current translated-block count, and peak translated
block count. These are cumulative/snapshot counters and do not alter guest
architectural state. A bundled supported Windows x64 or Linux x86-64 runtime selects Native
automatically; `-Dmineriscraft.nativeDbt=false` explicitly forces the Sedna
Interpreter. Setting the property to `true` explicitly requests a Native
attempt for development/testing. A missing or unloadable runtime falls back
to Sedna.

For a repeatable same-workload comparison, run
`./gradlew :common:benchmarkVmParity` for the interpreter and
`./gradlew :common:benchmarkVmParityNative` for Native. Both accept the same
`-PbenchmarkPath=--mod-runtime`, `-PbenchmarkWorkload=--mixed`,
`-PbenchmarkWarmup`, `-PbenchmarkInstructions`, `-PbenchmarkBatch`, and
`-PbenchmarkSamples` properties. The Native task builds the JNI library and launches the benchmark with the
development runtime directory configured; this path is for developer tests,
not required by packaged mod JARs. Its per-call instruction cap is controlled independently with
`-PnativeBatch` (default 16,384, valid range 1..1,048,576). The cap never
exceeds Sedna's remaining scheduler cycle window; the DBT still polls
asynchronous stop requests at every guest instruction boundary. Use the same
sample count, warmup, measured instruction count, scheduler batch and workload
for Interpreter and Native comparisons. This exercises
MineRISCraft's runtime-manager scheduler path; it is a deterministic guest CPU
workload, not a claim of full Minecraft gameplay coverage.


## Phase 4 — privileged architecture and MMU boundary

The current implementation decision is to keep privileged execution in Sedna
rather than introduce an incomplete CSR/MMU model into the DBT. The Native
engine's architectural state does not yet include the complete CSR file,
privilege stack, interrupt delegation state, SATP/TLB state, or page-walk
permission/A-D update machinery. Translating a CSR or return instruction
without all of those side effects would be unsafe.

The adapter's eligibility check is therefore a hard architectural gate:
- RV64 M-mode, MPRV=0: Native physical-RAM subset may run.
- M-mode with MPRV=1: interpreter only; effective MPP privilege can require
  virtual translation and access checks.
- S-mode and U-mode: interpreter only, whether SATP is Bare or Sv39.
- CSR instructions, ECALL, WFI, MRET, SRET, SFENCE.VMA, and other SYSTEM
  instructions: yield to Sedna, which validates privilege and encoding and
  performs the complete architectural operation.
- Interrupts, synchronous traps, page faults, MMIO, and unsupported memory
  regions remain platform/interpreter responsibilities.

The Phase 4 differential scenario uses a real three-level Sv39 page table in
guest RAM. It verifies an S-mode executable mapping, a U-mode executable
mapping, an MPRV load using MPP=S, MRET into S-mode, SRET into U-mode, a U-mode
ECALL, M-mode trap handling, and MRET back to U-mode. It compares all integer
registers and scheduler-visible architectural counters/state against the
default Sedna interpreter. Run it as part of:

```sh
./gradlew :common:testNativeSednaCpu
```

Native Sv39, native CSR execution, supervisor/user interrupt delivery inside a
Native region, and translated virtual-address loads/stores are intentionally
not enabled by this phase's conservative policy. C++ and C ABI regression
tests distinguish the new interpreter-required exit from EBREAK and from
architectural guest exceptions. They require a larger native
CPU-state ABI and differential coverage of page walks, permissions, A/D bits,
SFENCE.VMA, ASIDs, traps, and interrupt boundaries before enabling them.

## Memory ownership and cache coherency

The C ABI does not own guest RAM. Calls sharing the same RAM pointer are serialized by a per-RAM execution lock, giving the current atomic-instruction implementation a single total order. This is not parallel multi-hart execution. LR/SC reservation state is carried in CpuState across calls, and ordinary CPU stores plus explicit range or full invalidations invalidate reservations for that RAM backing. The caller guarantees that the RAM pointer is
valid and stable during run. The DBT caches decoded instruction bytes and native code. Translated CPU stores
are checked automatically after the JIT region returns; overlapping blocks are
invalidated before execution resumes. FENCE.I clears instruction translations
without clearing LR/SC reservations. Misaligned ordinary loads/stores leave the
native path with precise load/store-misaligned metadata so Sedna can apply the
platform's execution-environment policy; the DBT does not force byte-wise
unaligned behavior. Out-of-range and cross-end accesses similarly return to
Sedna rather than touching memory beyond the borrowed RAM span. Direct C ABI
users must call invalidate_range(address, size) or invalidate_all() after
external writes. MineRISCraft maps `CoherentPhysicalMemory` rather than the raw allocation.
Its scalar and bulk `store` methods wrap Java-side external writes in the owning
CPU's external-write contract. In Native mode,
`NativeR5Cpu.withExternalRamWrite(Runnable)` shares the same Java monitor as
`tryStepNative()`, waits for an in-flight Native block, performs the write,
flushes Sedna's memory caches, and invalidates code plus LR/SC reservations
before execution resumes. In Interpreter mode, the wrapper takes the CPU
monitor (also used by synchronized `R5CPUBase.step()`), then invalidates the
interpreter LR/SC reservation. This covers debugger stores, host writes, and
VirtIO descriptor DMA through `MemoryMaps.store()`.

Guest stores executed by Sedna's interpreter use a direct TLB host pointer and
therefore do not necessarily call `PhysicalMemory.store()`. Sedna now invokes
`onInterpreterMemoryWrite()` after successful interpreter store and page-table
writes. NativeR5Cpu overrides that hook to invalidate Native code and LR/SC
state, covering breakpoint, unsupported-instruction and privilege fallbacks
that temporarily execute through the interpreter. Native guest stores remain
on the DBT path, which exits at each store and invalidates the exact written
physical range. The wrapper preserves the underlying PhysicalMemory host
address and lifetime for zero-copy Native execution.

`invalidateCaches()` is deliberately code/TLB maintenance only; it does not
clear an LR/SC reservation. External writes must use the separate reservation
invalidation path. Scheduler-boundary code-translation invalidation remains a
conservative backstop for sequential device writes, not a substitute for the
write observer. Direct raw-pointer or backing-allocation writes bypass the
wrapper and remain prohibited unless they are enclosed by
`NativeR5Cpu.withExternalRamWrite(Runnable)`. The callback must write only
this CPU's mapped guest RAM.

Guest RAM must not be mutated concurrently with `mcrv64_dbt_run`. The Java
external-write API excludes Native execution before invoking the callback and
invalidates translations/reservations before releasing the CPU monitor. Direct
C ABI users must provide equivalent exclusion themselves: the C ABI serializes
run and invalidation calls, but cannot serialize a raw-pointer write that
bypasses the adapter.

## Scheduler and state contract

- A call executes no more than the requested instruction budget. The scheduler-block
  entry additionally yields after one guest basic block, even when budget remains.
- The returned retired count is exact; partial execution is valid on stop.
- Registers, PC and retired count are committed at every native exit.
- x0 is always zero.
- A stop request is checked with an acquire load before every guest instruction.
  The run loop also consumes a request at each region-entry boundary with an
  atomic exchange. A request racing with that exchange is either consumed there
  or remains visible to the generated instruction-boundary check / next region.
- Illegal instruction, instruction access fault and instruction-address
  misalignment return a precise guest exception exit without retiring the
  faulting instruction.
- The scheduler owns interrupt arbitration and trap entry. A zero-progress
  Native yield returns control to Sedna; Sedna rechecks deliverable pending
  interrupts before allowing the interpreter to execute the current PC.
- NativeR5Cpu holds the CPU monitor across tryStepNative() so CPU state,
  interpreter fallback stores, debugger stepping and external RAM writes are
  serialized. R5CPUBase.step() and debugger single-step use the same monitor.
  Asynchronous interrupt/stop requests do not acquire this monitor: they use
  the NativeRv64Dbt stop/lifecycle path and can still request an instruction-
  boundary exit while Native execution is in progress. The NativeRv64Dbt owner
  uses its separate lifecycle synchronization so requestStop can race run
  safely and close cannot race an active native call.
- Native handles are closed before their RAM owner or classloader is released.

## Sedna adapter progress and scheduler accounting

The Sedna `R5CPUWithNativeExecution` hook is called at an architectural
instruction boundary after the normal pending-interrupt arbitration. Its return
value is a progress contract, not merely an indication that the native library
was called:

- Return `true` only when at least one guest instruction retired and the
  architectural integer registers, PC, `mcycle`, and `minstret` have been
  committed back to Sedna. `NativeR5Cpu` adds the exact native retired count to
  both counters and copies the committed register file and PC before returning.
- Return `false` when no instruction retired, a stop was requested, the
  current instruction/target is not translated, or native execution reported
  a guest exception. The instruction at the current PC is then left for
  Sedna's interpreter; a zero-progress native call must never be reported as
  successful progress.
- Native guest exceptions are not delivered by synthesizing trap CSRs in the
  adapter. The adapter preserves completed work, then re-executes the faulting
  instruction through Sedna. Sedna remains authoritative for `mepc`,
  `mcause`, `mtval`, privilege transitions, delegation, MMIO and page faults.
- `R5CPUBase.step(cycles)` first pays prior `cycleDebt`. If debt consumes
  the whole requested slice, no guest execution is needed for that slice.
  Otherwise Sedna establishes `cycleLimit = mcycle + remainingCycles`.
  After execution it records any `mcycle - cycleLimit` overshoot as new
  debt. Thus, across scheduler slices, `mcycle - cycleDebt` tracks the
  accumulated requested cycle budget. Debt is scheduler bookkeeping, not an
  architectural CPU register; two engines need not have equal debt at an
  arbitrary instruction boundary.
- The Native adapter computes the remaining scheduler window as
  `cycleLimit - mcycle` and passes `min(MAX_NATIVE_BATCH, remaining)` to
  the ordinary multi-block `run()` API. A Native call therefore cannot retire
  more instructions than the remaining Sedna scheduler budget, so this path
  does not create new positive `cycleDebt` through batch overshoot.
- The adapter uses multi-block `run()`, not `run_scheduler_block()`, to avoid
  a JNI re-entry at every guest branch. The instruction budget remains bounded
  by the current scheduler window; Sedna regains control when that window is
  exhausted, on a stop request, an exception, an untranslated target, or
  another precise DBT exit boundary. Interrupt requests still request a Native
  stop and Sedna retains architectural interrupt arbitration and trap delivery.

Differential tests should compare architectural state at a common instruction
boundary: PC, all integer registers, `mcycle`, `minstret`, relevant CSRs,
and memory side effects. The generated Sedna differential harness runs four
fixed-seed RV64I/M/A/C streams with varied scheduler budgets. It includes
shift-immediate boundary values (0 and 63), taken and not-taken conditional
branches, division-by-zero and signed-overflow cases, signed/unsigned load
extension, LR/SC success and deterministic reservation-failure paths (the
failed SC uses an address different from the preceding LR; it does not assume
that a same-hart ordinary store must invalidate Sedna's reservation), compressed
arithmetic and compressed memory operations, and repeated scheduler slices.
For Native, each slice checks `mcycle - cycleDebt` against the accumulated
requested cycle budget. The interpreter reference is single-stepped to the
same retired-instruction boundary, because one `board.step(n)` can retire an
entire interpreter trace while Native deliberately yields at each basic block.
Do not compare `cycleDebt` as if it were architectural state; validate its
payment/overshoot accounting instead.

## MineRISCraft runtime integration and lifecycle

MineRISCraft's `VmRuntimeManager` exposes scheduler-boundary lifecycle operations:
`pauseGuest`, `resumeGuest` and `resetGuest`. Pause leaves the guest registered and
returns zero retired instructions for subsequent scheduler slices until resumed.
Reset is serialized against the scheduler, performs Sedna's hard CPU/device reset,
rebuilds the boot trampoline and DTB, and preserves the VM identity, RAM allocation
and attached platform devices. NativeR5Cpu invalidates translated code and
reservation state when Sedna resets the CPU.

`GuestInfo` reports whether a guest is paused, how many runtime resets have
occurred, and the current Native execution snapshot. The snapshot includes opt-in
state, engine availability, hook/run counts, Native retired instructions,
interpreter fallback count/rate, current/peak translated blocks, the last Native
exit reason and precise last guest-fault PC/value/cause (or -1 when there is no
captured fault). These are observational diagnostics and do not change guest
architectural state.

The `testNativeSednaCpu` integration harness now also drives a platform-facing
guest workload through `VmRuntimeManager.tick` in both default Interpreter and
opt-in Native configurations. The workload performs RAM store/load operations,
accesses the 16550A UART MMIO window (requiring Native fallback), and reaches WFI.
It compares all integer registers, PC, retired count and RAM side effects, and
checks Native execution/fallback/cache diagnostics. A separate Native lifecycle
scenario spans 128 scheduler intervals, then verifies pause, resume, hard reset,
and continued execution after Sedna delivers a guest breakpoint exception and
the debugger redirects execution to a known continuation.

This is a MineRISCraft platform/runtime integration workload, not a claim that a
complete Minecraft gameplay session or arbitrary guest OS has been validated.
When a supported Native runtime is bundled, Native is selected automatically;
otherwise, or when `mineriscraft.nativeDbt=false`, Sedna remains the execution
engine. Any Native initialization or execution failure retains the Sedna
fallback.

For a reproducible sibling composite checkout, run from the MineRISCraft root:

```bash
./gradlew --no-daemon clean :common:cleanSednaCompositeBuild \
  :common:verifySednaCompositeBuild :common:compileJava \
  :fabric:compileJava :neoforge:compileJava
```

The explicit composite check verifies that `-PsednaDir` (default `../sedna`)
contains either Groovy or Kotlin Gradle settings, a Git checkout on `feature/mineriscraft-cpu-factory-2.1.0`, and that
`settings.gradle` substitutes `li.cil.sedna:sedna` with the local included build.
The Native integration harness additionally runs through `:common:testNativeSednaCpu`.

## Native store fast path and RV64M benchmark interpretation

Ordinary aligned RAM stores are emitted entirely inside the generated region. The
JIT advances the shared reservation epoch for every store, preserving LR/SC
invalidation semantics without returning to the host for data-only writes. It
uses a conservative address envelope covering all cached translations to detect
potential self-modifying stores. A possible code overlap exits at the store
boundary; the host then performs exact range invalidation before execution
continues. Stores outside that envelope do not cause a JIT exit. The conservative
envelope can produce harmless extra exits when cached code has large address
gaps, but it cannot miss a cached translation overlap.

The native C++ tests include a repeated SD loop that must finish at its exact
instruction budget without a code-write exit, and a sequence in which a
non-overlapping native store invalidates an outstanding LR/SC reservation.
Self-modifying code tests continue to verify that replacement instructions are
executed after exact invalidation.

The RV64M paired and independent-operand benchmarks are diagnostic workloads,
not equivalent instruction streams. Their operand dependencies, register
pressure, and opportunity for constant propagation differ. Compare their
generated LLVM IR and host assembly before attributing a large throughput
difference to a particular MULH/MULHSU/MULHU lowering. The current implementation
uses LLVM i128 multiplication for high-half operations; benchmark differences
alone do not establish that the lowering is incorrect.

## Native packaging

The CMake target emits the platform C ABI and JNI shared libraries: DLLs on
Windows and ELF shared objects on Linux. The shared Java loader selects
`META-INF/native/<platform>/`, verifies the manifest and every SHA-256 hash,
extracts the dependency closure into a platform-specific cache, then loads
dependencies before the JNI bridge. Linux ELF dependencies use an
`$ORIGIN` runpath so the extracted LLVM runtime libraries resolve without
PATH or `java.library.path`. System glibc and distribution libraries remain
host dependencies; the Linux artifacts are built on Ubuntu 22.04 to establish
a documented baseline.

The cross-platform manual workflow builds both runtime closures, packages
both into each Fabric and NeoForge JAR, and launches the final JAR on Windows
and Linux to verify extraction and JNI execution without a compiler on the
smoke-test host. The workflow is manual-only; ordinary commits do not trigger
native toolchain builds.

Gradle should invoke CMake only for explicitly selected native build tasks.
Normal Java development and the Sedna fallback must not require a native toolchain.
GitHub Actions remain opt-in; no automatic CI workflow is introduced by this plan.

## Acceptance gates before changing SednaVm

- CTest passes from a clean Release build.
- Multi-block region tests prove direct control-flow edges and PHI-based register
  merges, including loops and both sides of conditional branches.
- The ordinary multi-block `run()` API stops exactly at arbitrary instruction budgets;
  the Sedna scheduler-block API yields after one guest basic block without exceeding its budget.
- Stop requests from another host thread produce a precise PC and retired count,
  including a request racing the run-return boundary and a request consumed once
  without poisoning the next run.
- Illegal instruction, instruction access fault and instruction-address
  misalignment produce precise fault metadata and do not retire the faulting
  instruction.
- Code range invalidation covers partial overlap, multiple blocks and a block
  whose bytes are changed while another block remains cached.
- Differential tests match Sedna on every supported instruction and control-flow
  path.
- Native execution is benchmarked on several non-collapsible workloads and
  achieves the agreed throughput target without weakening correctness.
- The native backend can be disabled at runtime and Sedna continues to boot
  existing guest images unchanged.

These gates apply before expanding Native ISA, privilege, memory, or platform
coverage. The current adapter is selected only when a supported Windows x64 or
Linux x86-64 runtime is bundled, and unsupported architectural work remains
with Sedna.
