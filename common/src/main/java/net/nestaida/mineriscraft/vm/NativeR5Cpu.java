package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.serial.UART16550A;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.riscv.R5CPUWithNativeExecution;
import net.nestaida.mineriscraft.MineRISCraft;

import java.util.Objects;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Sedna CPU adapter that accelerates the supported physical-RAM subset with MineRISCraft's
 * native RV64 DBT when a bundled runtime is available, and falls back to Sedna at precise boundaries.
 *
 * <p>Native execution supports RV64 M-mode with MPRV clear and S-mode with SATP.MODE=Bare.
 * U-mode, translated S-mode (including Sv39), firmware/MMIO fetches, unsupported instructions
 * and memory accesses outside contiguous guest RAM remain on Sedna's interpreter.</p>
 */
public final class NativeR5Cpu extends R5CPUWithNativeExecution implements AutoCloseable {
    static final long RAM_BASE = 0x80000000L;
    // Amortize JNI/state handoff overhead while remaining inside Sedna's scheduler window.
    // Generated code still checks both the instruction budget and stop request at every
    // guest-instruction boundary, so a larger batch does not defer interrupt observation.
    // Cold regions are interpreted until hot; this limit bounds native execution, not JIT builds.
    private static final long MAX_NATIVE_BATCH = nativeBatchLimit();

    private static long nativeBatchLimit() {
        final long configured = Long.getLong("mineriscraft.nativeBatch", 65_536L);
        if (configured <= 0 || configured > 1_048_576L) {
            throw new IllegalArgumentException("mineriscraft.nativeBatch must be in 1..1048576");
        }
        return configured;
    }

    private final MemoryMap physicalMemory;
    // Optional live UART reference used by the JNI LSR fast path.
    private volatile UART16550A nativeUart;
    private final long[] nativeRegisters = new long[32];

    private volatile NativeRv64Dbt dbt;
    private boolean nativeUnavailable;
    private boolean invalidateBeforeNextRun;
    private boolean nativeFallbackNeedsSingleStep;
    private volatile boolean nativeExecutionActive;
    private long lastCycleLimit = Long.MIN_VALUE;
    private boolean externalWritesCoherent;
    private long nativeHookCount;
    private long nativeRunCount;
    private long nativeInstructionsRetired;
    private long interpreterFallbackCount;
    private long externalRamWriteCount;
    private long externalRamWriteBytes;
    private long peakCachedBlockCount;
    private NativeRv64Dbt.ExitReason lastNativeExitReason = NativeRv64Dbt.ExitReason.NONE;
    private NativeRv64Dbt.GuestException lastNativeGuestException;
    private NativeRv64Dbt.InterpreterRequired lastInterpreterRequired;
    private long interpreterRequiredCount;
    private volatile String lastFallbackReason = "NONE";
    private final Map<String, Long> fallbackReasonCounts = new TreeMap<>();
    private final Map<String, Long> fallbackInterpreterNanosByReason = new TreeMap<>();
    private final Map<String, Long> fallbackInterpreterSamplesByReason = new TreeMap<>();

    public NativeR5Cpu(final MemoryMap physicalMemory) {
        super(Objects.requireNonNull(physicalMemory, "physicalMemory"), null);
        this.physicalMemory = physicalMemory;
    }

    @Override
    protected synchronized boolean tryStepNative() {
        final long startedAtNanos = NativeDbtLockDiagnostics.startTimer();
        try {
            return tryStepNativeInternal();
        } finally {
            if (startedAtNanos != 0L) {
                NativeDbtLockDiagnostics.recordNativeHook(
                        Math.max(0L, System.nanoTime() - startedAtNanos));
            }
        }
    }

    private boolean tryStepNativeInternal() {
        nativeFallbackNeedsSingleStep = false;
        nativeHookCount++;
        if (hasNativeExecutionBreakpoints()) {
            lastFallbackReason = "BREAKPOINT_PRESENT";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            invalidateBeforeNextRun = true;
            return false;
        }
        final String physicalGateReason = nativePhysicalExecutionGateReason();
        if (physicalGateReason != null) {
            // Keep translated S/U accesses and MPRV semantics in Sedna until the
            // native engine implements matching address translation and permissions.
            lastFallbackReason = "PHYSICAL_EXECUTION_GATE_" + physicalGateReason;
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            invalidateBeforeNextRun = true;
            return false;
        }

        if (!ensureNativeEngine()) {
            lastFallbackReason = "NATIVE_ENGINE_UNAVAILABLE";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            invalidateBeforeNextRun = true;
            return false;
        }

        // MineRISCraft maps RAM through CoherentPhysicalMemory. Its Java/DMA writes
        // synchronously invalidate Native translations, and interpreter stores notify the
        // CPU through onInterpreterMemoryWrite(). Clearing the whole DBT cache at every
        // scheduler window would therefore discard valid JIT code for no coherence benefit.
        //
        // Keep the conservative scheduler-boundary flush for raw PhysicalMemory mappings:
        // callers that do not provide the write-notification contract may modify RAM through
        // a device phase that Native cannot observe until the next CPU window.
        if (!externalWritesCoherent && lastCycleLimit != cycleLimit) {
            dbt.invalidateCodeTranslations();
            lastCycleLimit = cycleLimit;
        }
        if (invalidateBeforeNextRun) {
            dbt.invalidateCodeTranslations();
            invalidateBeforeNextRun = false;
        }

        final long remaining = cycleLimit - mcycle;
        if (remaining <= 0) {
            lastFallbackReason = "CYCLE_BUDGET_EXHAUSTED";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            return false;
        }

        copyIntegerRegistersTo(nativeRegisters);
        dbt.setCpuState(nativeRegisters, pc);

        // The native engine consumes stop requests atomically at each run
        // boundary; do not clear the flag here, as that could erase a concurrent request.
        // Keep multi-block execution inside Sedna's current scheduler window. This preserves
        // interrupt arbitration and cycleDebt semantics while still avoiding a JNI re-entry
        // at every guest branch/jump.
        final long nativeBudget = Math.min(MAX_NATIVE_BATCH, remaining);
        final long executed;
        nativeExecutionActive = true;
        try {
            // Use the bounded multi-block runner rather than runSchedulerBlock().
            // The latter deliberately yields at every guest branch/jump, so a tight loop
            // re-enters JNI once per iteration. run() still checks the atomic stop request
            // at every guest instruction, and exits on budget exhaustion, guest exceptions,
            // code writes, FENCE.I, atomics, or other precise DBT boundaries.
            executed = dbt.run(nativeBudget);
            // Preserve the exact native exit before Sedna re-executes a faulting instruction
            // and potentially resumes Native execution in the same scheduler window.
            lastNativeExitReason = dbt.exitReason();
            // Preserve the most recent precise fault across later successful runs.
            // Otherwise the fallback reason can still report GUEST_EXCEPTION while
            // the corresponding PC/value/cause have already been erased by a null exit.
            final NativeRv64Dbt.GuestException observedGuestException = dbt.guestException();
            if (observedGuestException != null) {
                lastNativeGuestException = observedGuestException;
            }
            final NativeRv64Dbt.InterpreterRequired observedInterpreterRequired =
                    dbt.interpreterRequired();
            if (observedInterpreterRequired != null) {
                lastInterpreterRequired = observedInterpreterRequired;
                interpreterRequiredCount++;
            }
        } finally {
            nativeExecutionActive = false;
        }
        nativeRunCount++;
        nativeInstructionsRetired += executed;
        peakCachedBlockCount = Math.max(peakCachedBlockCount, dbt.cachedBlockCount());
        pc = dbt.copyCpuStateTo(nativeRegisters);
        copyIntegerRegistersFrom(nativeRegisters);
        mcycle += executed;
        minstret += executed;

        if (dbt.exitReason() == NativeRv64Dbt.ExitReason.COLD_REGION) {
            lastFallbackReason = "NATIVE_COLD_REGION";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            // This is a deliberate temporary interpreter path, not stale code.
            // Keep the decoded entry counter so repeated execution can promote it.
            return false;
        }

        if (dbt.exitReason() == NativeRv64Dbt.ExitReason.GUEST_EXCEPTION) {
            nativeFallbackNeedsSingleStep = true;
            lastFallbackReason = "NATIVE_GUEST_EXCEPTION";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            // Do not synthesize traps here. Re-execute the faulting instruction through Sedna,
            // which owns architectural trap delivery. A precise guest exception does not mutate
            // guest code, so retain unrelated compiled translations; interpreter-side code writes
            // already invalidate only their physical overlap through onInterpreterMemoryWrite().
            return false;
        }

        if (dbt.exitReason() == NativeRv64Dbt.ExitReason.INTERPRETER_REQUIRED) {
            nativeFallbackNeedsSingleStep = true;
            lastFallbackReason = "NATIVE_INTERPRETER_REQUIRED";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            // A translated region may retire earlier instructions before reaching
            // a host-owned MMIO operation. Retire that prefix, then let Sedna execute
            // exactly the still-pending access before Native resumes.
            return false;
        }

        if (executed != 0) {
            return true;
        }

        if (dbt.exitReason() == NativeRv64Dbt.ExitReason.STOP_REQUESTED) {
            lastFallbackReason = "NATIVE_STOP_REQUESTED";
            fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
            interpreterFallbackCount++;
            // The Sedna hook contract permits true only after architectural progress. Let
            // Sedna handle the current boundary (including pending-interrupt arbitration)
            // rather than reporting a zero-instruction native step as progress.
            invalidateBeforeNextRun = true;
            return false;
        }

        // An untranslated instruction/target must be handled by Sedna at the current PC.
        lastFallbackReason = "NATIVE_NO_PROGRESS_" + dbt.exitReason().name();
        fallbackReasonCounts.merge(lastFallbackReason, 1L, Long::sum);
        interpreterFallbackCount++;
        invalidateBeforeNextRun = true;
        return false;
    
    }

        @Override
    protected boolean shouldMeasureInterpreterFallback() {
        return NativeDbtLockDiagnostics.enabled();
    }

    @Override
    protected synchronized void onInterpreterFallbackCompleted(long elapsedNanos) {
        if (!NativeDbtLockDiagnostics.enabled() || elapsedNanos < 0L) {
            return;
        }
        final String reason = lastFallbackReason;
        fallbackInterpreterNanosByReason.merge(reason, elapsedNanos, Long::sum);
        fallbackInterpreterSamplesByReason.merge(reason, 1L, Long::sum);
    }

@Override
    protected synchronized boolean shouldInterpretSingleStepAfterNativeFallback() {
        final boolean singleStep = nativeFallbackNeedsSingleStep;
        nativeFallbackNeedsSingleStep = false;
        return singleStep;
    }

    private boolean ensureNativeEngine() {
        if (dbt != null) {
            return true;
        }
        if (nativeUnavailable) {
            return false;
        }

        final MappedMemoryRange range = physicalMemory.getMemoryRange(RAM_BASE);
        if (range == null || range.start != RAM_BASE || !(range.device instanceof PhysicalMemory ram)) {
            MineRISCraft.LOGGER.warn("Native DBT unavailable: guest RAM mapping at 0x{} is not a contiguous PhysicalMemory range.", Long.toUnsignedString(RAM_BASE, 16));
            nativeUnavailable = true;
            return false;
        }
        externalWritesCoherent = range.device instanceof CoherentPhysicalMemory;

        // Resolve lazily because R5Board callers may map devices after CPU construction.
        final MappedMemoryRange uartRange = physicalMemory.getMemoryRange(0x10000000L);
        if (uartRange != null && uartRange.start == 0x10000000L
                && uartRange.device instanceof UART16550A uart && uart.getLength() > 5) {
            nativeUart = uart;
        }
        if (ram.getHostAddress() == 0 || ram.getLength() <= 0 || range.size() < ram.getLength()) {
            MineRISCraft.LOGGER.warn("Native DBT unavailable: guest RAM cannot be exposed as a valid contiguous host buffer (hostAddress=0x{}, length={}, mappedSize={}).", Long.toUnsignedString(ram.getHostAddress(), 16), ram.getLength(), range.size());
            nativeUnavailable = true;
            return false;
        }

        try {
            dbt = new NativeRv64Dbt(ram, RAM_BASE, this);
            return true;
        } catch (final LinkageError | IllegalArgumentException | IllegalStateException
                       | SecurityException error) {
            // Missing library/ABI or an unusable native allocation is a supported configuration:
            // retain Sedna as fallback instead of failing guest VM construction/execution.
            nativeUnavailable = true;
            MineRISCraft.LOGGER.error("Native DBT JNI initialization failed; this VM will continue with Sedna Interpreter.", error);
            return false;
        }
    }

    // Called synchronously by JNI-generated MMIO bridges on the current CPU thread.
    // Use the same physical MemoryMap path as Sedna so UART register side effects remain exact.
    private long nativeMmioLoad(final long address, final int sizeLog2)
            throws MemoryAccessException {
        return physicalMemory.load(address, sizeLog2);
    }

    private void nativeMmioStore(final long address, final long value, final int sizeLog2)
            throws MemoryAccessException {
        physicalMemory.store(address, value, sizeLog2);
        // Match Sedna's post-store hook: device writes also conservatively discard
        // the architectural LR/SC reservation, even though they do not touch RAM code.
        super.invalidateReservation();
    }

    @Override
    public synchronized void reset(final boolean hard, final long resetPc) {
        super.reset(hard, resetPc);
        if (dbt != null) {
            dbt.invalidateAllCode();
        }
        lastCycleLimit = Long.MIN_VALUE;
        invalidateBeforeNextRun = true;
        lastNativeExitReason = NativeRv64Dbt.ExitReason.NONE;
        lastNativeGuestException = null;
    }

    @Override
    protected synchronized void onInterpreterMemoryWrite(final long physicalAddress, final int size) {
        // Sedna calls this after every successful interpreter store, not only code writes.
        // Keep LR/SC coherent, but invalidate translated code only when the precise physical
        // store range overlaps a translated instruction. MMIO stores have no RAM code range.
        super.invalidateReservation();
        final NativeRv64Dbt engine = dbt;
        if (engine != null) {
            if (physicalAddress == Long.MIN_VALUE || size <= 0) {
                engine.invalidateCodeRange(0, 0);
            } else {
                engine.invalidateCodeRange(physicalAddress, size);
            }
        }
    }

    @Override
    public synchronized void invalidateReservation() {
        super.invalidateReservation();
        if (dbt != null) {
            dbt.invalidateAllCode();
        }
    }

    @Override
    public synchronized void invalidateCaches() {
        super.invalidateCaches();
        if (dbt != null) {
            dbt.invalidateCodeTranslations();
        }
    }

    /**
     * Performs an external write to this CPU's mapped guest RAM without racing Native execution.
     * The callback runs after any in-flight Native scheduler block has returned; Sedna's
     * architectural caches and LR/SC reservation are cleared, while DBT translations are
     * invalidated only when they overlap the supplied guest-physical write range.
     */
    public synchronized void withExternalRamWrite(final long guestAddress, final long size,
                                                  final Runnable writer) {
        Objects.requireNonNull(writer, "writer");
        if (guestAddress < RAM_BASE || size < 0
                || guestAddress > Long.MAX_VALUE - size) {
            throw new IllegalArgumentException("External RAM write range is outside guest RAM.");
        }
        try {
            writer.run();
        } finally {
            // Base calls clear Sedna's TLB/PTE caches and architectural LR/SC state
            // without dispatching through this class's full-DBT invalidation overrides.
            super.invalidateCaches();
            super.invalidateReservation();
            final NativeRv64Dbt engine = dbt;
            if (engine != null && size != 0) {
                engine.invalidateCodeRange(guestAddress, size);
            }
            externalRamWriteCount++;
            externalRamWriteBytes += size;
        }
    }

    @Override
    public void raiseInterrupts(final int mask) {
        super.raiseInterrupts(mask);
        final NativeRv64Dbt engine = dbt;
        if (engine != null) {
            engine.requestStop();
        }
    }

    public boolean isNativeEngineAvailable() {
        return dbt != null;
    }

    synchronized boolean hasNativeReservation() {
        return dbt != null && dbt.hasReservation();
    }

    synchronized long nativeReservationAddress() {
        return dbt == null ? -1L : dbt.reservationAddress();
    }

    synchronized NativeRv64Dbt.ExitReason lastNativeExitReason() {
        return lastNativeExitReason;
    }

    synchronized NativeRv64Dbt.GuestException lastNativeGuestException() {
        return lastNativeGuestException;
    }

    synchronized String lastFallbackReason() {
        return lastFallbackReason;
    }

    private static Map<String, Long> immutableCounterSnapshot(Map<String, Long> counters) {
        return Collections.unmodifiableMap(new TreeMap<>(counters));
    }

    /** Snapshot of Native execution and interpreter fallback activity for VM diagnostics. */
    public synchronized NativeExecutionMetrics executionMetrics() {
        final NativeRv64Dbt engine = dbt;
        final NativeRv64Dbt.GuestException fault = lastNativeGuestException;
        final NativeRv64Dbt.InterpreterRequired handoff = lastInterpreterRequired;
        return new NativeExecutionMetrics(true, engine != null, nativeHookCount, nativeRunCount,
                nativeInstructionsRetired, interpreterFallbackCount,
                externalRamWriteCount, externalRamWriteBytes,
                engine == null ? 0 : engine.cachedBlockCount(), peakCachedBlockCount,
                lastNativeExitReason.name(), lastFallbackReason, fault == null ? -1L : fault.pc(),
                fault == null ? -1L : fault.value(), fault == null ? -1L : fault.cause(),
                fault == null ? -1 : fault.instruction(), interpreterRequiredCount,
                handoff == null ? -1L : handoff.pc(), handoff == null ? -1L : handoff.value(),
                handoff == null ? -1 : handoff.instruction(), fallbackReasonCounts.toString(),
                immutableCounterSnapshot(fallbackReasonCounts),
                immutableCounterSnapshot(fallbackInterpreterNanosByReason),
                immutableCounterSnapshot(fallbackInterpreterSamplesByReason));
    }

    public record NativeExecutionMetrics(boolean optInEnabled, boolean engineAvailable,
                                         long nativeHookCount, long nativeRunCount,
                                         long nativeInstructionsRetired, long interpreterFallbackCount,
                                         long externalRamWriteCount, long externalRamWriteBytes,
                                         long cachedBlockCount, long peakCachedBlockCount,
                                         String lastExitReason, String lastFallbackReason, long lastFaultPc,
                                         long lastFaultValue, long lastFaultCause, int lastFaultInstruction,
                                         long interpreterRequiredCount, long lastInterpreterRequiredPc,
                                         long lastInterpreterRequiredValue, int lastInterpreterRequiredInstruction,
                                         String fallbackReasonCounts,
                                         Map<String, Long> fallbackReasonCountsByReason,
                                         Map<String, Long> fallbackInterpreterNanosByReason,
                                         Map<String, Long> fallbackInterpreterSamplesByReason) {
        public double fallbackRate() {
            return nativeHookCount == 0 ? 0.0
                    : (double) interpreterFallbackCount / (double) nativeHookCount;
        }
    }

    /** Visible to the package-local concurrency regression while JNI execution is in flight. */
    boolean isNativeExecutionActive() {
        return nativeExecutionActive;
    }

    @Override
    public synchronized void close() {
        final NativeRv64Dbt engine = dbt;
        dbt = null;
        if (engine != null) {
            engine.close();
        }
    }
}
