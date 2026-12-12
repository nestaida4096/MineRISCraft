# Minecraft / Sedna integration plan

## Current boundary

The native engine is still a standalone prototype. The existing Sedna path in
common/src/main/java/net/nestaida/mineriscraft/vm/SednaVm.java remains unchanged
and is the correctness fallback. Do not switch the VM scheduler to native
execution until the native backend has passed the region, interruption,
self-modifying-code, FENCE.I and memory-coherency tests described below.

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
and direct execution over Sedna PhysicalMemory. This verifies the RAM pointer
bridge only; it does not establish R5Board CPU integration or architectural
trap delivery.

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
6. Complete exception handoff. The native engine now returns precise exits
   for illegal instructions, instruction access faults and instruction-address
   misalignment, including fault PC, instruction/value and RISC-V cause code.
   The Java platform layer must convert these exits into architectural trap
   state. Privilege, page-table and data-access faults remain future work.
7. Implement an R5CPU adapter and a memory-region bridge before attempting
   to install the native engine into R5Board. The current DBT accepts one
   contiguous RAM region only, while R5Board also uses firmware flash at
   0x1000 and memory-mapped devices. A single PhysicalMemory pointer therefore
   cannot currently represent the complete board address space.
8. Enable native execution only for instruction subsets whose semantics,
   memory ordering, MMU mode and device behavior are implemented and tested.
   Unsupported instructions must fall back or exit to Sedna without state loss.
9. Compare native and Sedna architectural state on deterministic instruction
   traces before enabling native execution for firmware or Linux boot.

## Memory ownership and cache coherency

The C ABI does not own guest RAM. Calls sharing the same RAM pointer are serialized by a per-RAM execution lock, giving the current atomic-instruction implementation a single total order. This is not parallel multi-hart execution. LR/SC reservation state is carried in CpuState across calls, and ordinary CPU stores plus explicit range or full invalidations invalidate reservations for that RAM backing. The caller guarantees that the RAM pointer is
valid and stable during run. The DBT caches decoded instruction bytes and native code. Translated CPU stores
are checked automatically after the JIT region returns; overlapping blocks are
invalidated before execution resumes. External code writes must still call
invalidate_range(address, size) or invalidate_all().

A future adapter must centralize write notification rather than adding ad-hoc
invalidations to selected Java call sites. The ideal boundary is the guest
physical-memory write path, with device DMA routed through the same observer.
If the Sedna memory abstraction cannot expose all writes, the native engine
must not execute code from memory regions with unobservable writers.

Guest RAM must not be mutated concurrently with mcrv64_dbt_run. An asynchronous
writer must request a stop, wait until the native run has returned, perform the
write, invalidate the affected physical range, and only then resume execution.
The C ABI serializes run and invalidation calls, but it cannot serialize an
external raw-pointer write that bypasses the adapter.

## Scheduler and state contract

- A call executes at most the requested instruction budget.
- The returned retired count is exact; partial execution is valid on stop.
- Registers, PC and retired count are committed at every native exit.
- x0 is always zero.
- A stop request is polled atomically at each guest instruction boundary.\n- Illegal instruction, instruction access fault and instruction-address\n  misalignment return a precise guest exception exit without retiring the faulting instruction.
- The scheduler owns interrupt arbitration and trap entry.
- The DBT must not hold Java locks while executing guest code. The current
  wrapper serializes run/state mutation and uses a separate lifecycle lock so
  requestStop can run concurrently with execution and close cannot race it.
- Native handles are closed before their RAM owner or classloader is released.

## Native packaging

The CMake target emits libmineriscraft_rv64_dbt.so on Linux and the matching
DLL on Windows. The final mod packaging step must select artifacts by OS and
architecture, include or otherwise guarantee the LLVM runtime dependencies,
and extract/load the native library from a location permitted by the launcher.
Do not assume that the user's system has LLVM development packages installed.
A release packaging test must run on a clean machine without a compiler.

Gradle should invoke CMake only for explicitly selected native build tasks.
Normal Java development and the Sedna fallback must not require a native toolchain.
GitHub Actions remain opt-in; no automatic CI workflow is introduced by this plan.

## Acceptance gates before changing SednaVm

- CTest passes from a clean Release build.
- Multi-block region tests prove direct control-flow edges and PHI-based register
  merges, including loops and both sides of conditional branches.
- Arbitrary instruction budgets stop exactly at the requested guest instruction.
- Stop requests from another host thread produce a precise PC and retired count.\n- Illegal instruction, instruction access fault and instruction-address\n  misalignment produce precise fault metadata and do not retire the faulting instruction.
- Code range invalidation covers partial overlap, multiple blocks and a block
  whose bytes are changed while another block remains cached.
- Differential tests match Sedna on every supported instruction and control-flow
  path.
- Native execution is benchmarked on several non-collapsible workloads and
  achieves the agreed throughput target without weakening correctness.
- The native backend can be disabled at runtime and Sedna continues to boot
  existing guest images unchanged.

Only after these gates should NativeRv64Dbt be selected by the Minecraft VM.
