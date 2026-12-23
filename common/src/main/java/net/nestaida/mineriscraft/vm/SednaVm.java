package net.nestaida.mineriscraft.vm;

import li.cil.sedna.Sedna;
import li.cil.sedna.devicetree.DeviceTreeRegistry;
import net.nestaida.mineriscraft.MineRISCraft;
import net.nestaida.mineriscraft.firmware.FirmwareFlashDevice;
import net.nestaida.mineriscraft.firmware.FirmwareFlashDeviceProvider;
import net.nestaida.mineriscraft.firmware.RiscVFirmwareBundle;
import li.cil.sedna.api.debug.CPUDebugInterface;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.api.device.serial.SerialDevice;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.device.serial.UART16550A;
import li.cil.sedna.device.virtio.VirtIOBlockDevice;
import li.cil.sedna.device.virtio.VirtIONetworkDevice;
import li.cil.sedna.device.virtio.VirtIOKeyboardDevice;
import net.nestaida.mineriscraft.iso.Iso9660BlockDevice;
import net.nestaida.mineriscraft.iso.Iso9660Image;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5CPU;
import li.cil.sedna.riscv.R5Board;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Optional;

/**
 * RV64GC Sedna virtual platform with a configurable number of guest harts.
 *
 * <p>Multi-hart guests are time-sliced by Sedna's board scheduler and use
 * interpreter CPUs until Native DBT cross-hart memory coherence is validated.</p>
 */
public final class SednaVm implements VmExecutionScheduler.InstructionExecutor, AutoCloseable {
    public record FirmwareInstallMetrics(long opensbiRamPlacementNanos,
                                         long flashDeviceRegistrationNanos,
                                         long boardInitializationNanos) {
    }

    public record FirmwareFlashTimingSnapshot(long codeTimedReads, long codeReadNanos,
                                              long variablesTimedReads, long variablesReadNanos) {
        public long totalTimedReads() {
            return codeTimedReads + variablesTimedReads;
        }

        public long totalReadNanos() {
            return codeReadNanos + variablesReadNanos;
        }
    }

    public static final long RAM_BASE = 0x80000000L;
    public static final long UART_BASE = 0x10000000L;
    public static final int UART_INTERRUPT = 10;
    public static final long VIRTIO_BLOCK_BASE = 0x10001000L;
    public static final int VIRTIO_BLOCK_INTERRUPT = 1;
    public static final long VIRTIO_NETWORK_BASE = 0x10002000L;
    public static final int VIRTIO_NETWORK_INTERRUPT = 2;
    public static final long VIRTIO_KEYBOARD_BASE = 0x10003000L;
    public static final int VIRTIO_KEYBOARD_INTERRUPT = 3;
    public static final long POINTER_BASE = 0x10004000L;
    public static final long FRAMEBUFFER_BASE = 0x30000000L;
    public static final long AUDIO_BASE = 0x10005000L;
    public static final long FIRMWARE_CODE_BASE = 0x20000000L;
    public static final long FIRMWARE_VARIABLES_BASE = 0x22000000L;

    private final PhysicalMemory ram;
    private final R5Board board;
    private final int vcpuCount;
    private final Object sharedRamExecutionLock = new Object();
    private final Object serialLifecycleLock = new Object();
    private final UART16550A uart;
    private VirtIOBlockDevice virtioBlock;
    private VirtIONetworkDevice virtioNetwork;
    private VirtIOKeyboardDevice virtioKeyboard;
    private GuestPointerDevice pointer;
    private volatile GuestFramebufferDevice framebuffer;
    private volatile GuestPcmAudioDevice audioDevice;
    private FirmwareFlashDevice firmwareCode;
    private volatile FirmwareFlashDevice firmwareVariables;
    private RiscVFirmwareBundle.LoadMetrics firmwareLoadMetrics;
    private FirmwareInstallMetrics firmwareInstallMetrics;
    private boolean firmwareInstalled;
    private boolean bootStarted;
    private volatile boolean executionPaused;
    private long executionResetCount;
    private volatile boolean closed;
    private long executionBatches;
    private long executionNanos;
    private long boardStepNanos;
    private long lastBatchNanos;
    private long maxBatchNanos;
    private long lastBatchRetired;
    private long lastBatchStartPc;
    private long lastBatchEndPc;

    public SednaVm(int ramMiB, VmResourceLimits limits) {
        this(ramMiB, limits, 1);
    }

    public SednaVm(int ramMiB, VmResourceLimits limits, int vcpuCount) {
        Objects.requireNonNull(limits, "limits");
        if (vcpuCount < 1 || vcpuCount > limits.maxGuestVcpus()) {
            throw new IllegalArgumentException("Guest vCPU count exceeds the configured per-VM limit.");
        }
        this.vcpuCount = vcpuCount;
        if (ramMiB < 1 || ramMiB > limits.maxGuestRamMiB()) {
            throw new IllegalArgumentException("Guest RAM exceeds the configured per-VM limit.");
        }
        long bytes = (long) ramMiB * 1024L * 1024L;
        if (bytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Sedna physical memory must fit in a signed Java int.");
        }

        Sedna.initialize();
        DeviceTreeRegistry.putProvider(FirmwareFlashDevice.class, new FirmwareFlashDeviceProvider());
        DeviceTreeRegistry.putProvider(VirtIOBlockDevice.class, new VirtIOBlockDeviceProvider());
        DeviceTreeRegistry.putProvider(VirtIONetworkDevice.class, new VirtIONetworkDeviceProvider());
        DeviceTreeRegistry.putProvider(VirtIOKeyboardDevice.class, new VirtIOKeyboardDeviceProvider());
        DeviceTreeRegistry.putProvider(GuestFramebufferDevice.class, new GuestFramebufferDeviceProvider());
        DeviceTreeRegistry.putProvider(GuestPointerDevice.class, new GuestPointerDeviceProvider());
        DeviceTreeRegistry.putProvider(GuestPcmAudioDevice.class, new GuestPcmAudioDeviceProvider());
        DeviceTreeRegistry.putProvider(UART16550A.class, new RiscVVirtUartProvider());
        // Native DBT remains opt-in until platform validation is complete.
        // Bundling a runtime must not silently change the VM's default execution engine.
        final String nativeDbtOverride = System.getProperty("mineriscraft.nativeDbt");
        final boolean nativeDbtRequested = nativeDbtOverride != null
                && Boolean.parseBoolean(nativeDbtOverride);
        final boolean nativeDbtSelected = nativeDbtRequested && vcpuCount == 1;
        if (nativeDbtRequested && vcpuCount > 1) {
            MineRISCraft.LOGGER.warn(
                    "Native DBT is single-hart only; using the Sedna interpreter for this {}-vCPU guest.",
                    vcpuCount);
        }
        board = nativeDbtSelected
                ? new R5Board(NativeR5Cpu::new)
                : new R5Board(R5CPU::create, vcpuCount);
        MineRISCraft.LOGGER.info(
                "MineRISCraft VM CPU selected: mode={}, vcpus={}, nativeDbtRequested={}, bundledRuntime={}",
                nativeDbtSelected ? "NativeR5Cpu" : "SednaInterpreter",
                vcpuCount,
                nativeDbtRequested,
                NativeRuntimeLoader.isBundledRuntimeAvailable());
        ram = new CoherentPhysicalMemory(Memory.create((int) bytes), board.getCpus(), sharedRamExecutionLock);
        uart = new UART16550A();

        if (!board.addDevice(RAM_BASE, ram)) {
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map guest RAM at 0x80000000.");
        }
        if (!board.addDevice(UART_BASE, uart)) {
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the guest 16550A UART.");
        }

        VirtIOKeyboardDevice keyboard = new VirtIOKeyboardDevice(board.getMemoryMap());
        if (!board.addDevice(VIRTIO_KEYBOARD_BASE, keyboard)) {
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the VirtIO keyboard device.");
        }
        keyboard.getInterrupt().set(VIRTIO_KEYBOARD_INTERRUPT, board.getInterruptController());
        virtioKeyboard = keyboard;

        pointer = new GuestPointerDevice();
        if (!board.addDevice(POINTER_BASE, pointer)) {
            board.removeDevice(keyboard);
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the guest absolute pointer device.");
        }

        framebuffer = new GuestFramebufferDevice();
        if (!board.addDevice(FRAMEBUFFER_BASE, framebuffer)) {
            board.removeDevice(pointer);
            board.removeDevice(keyboard);
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the guest framebuffer.");
        }

        audioDevice = new GuestPcmAudioDevice();
        if (!board.addDevice(AUDIO_BASE, audioDevice)) {
            board.removeDevice(framebuffer);
            board.removeDevice(pointer);
            board.removeDevice(keyboard);
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the guest PCM audio device.");
        }

        uart.getInterrupt().set(UART_INTERRUPT, board.getInterruptController());
        board.setStandardOutputDevice(uart);
        board.setBootArguments("console=ttyS0");

        try {
            board.getCpu().setXLEN(R5.XLEN_64);
            board.initialize(RAM_BASE);
            board.setRunning(true);
        } catch (MemoryAccessException | RuntimeException exception) {
            board.removeDevice(audioDevice);
            board.removeDevice(framebuffer);
            board.removeDevice(pointer);
            board.removeDevice(virtioKeyboard);
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not initialize the RISC-V virtual platform.", exception);
        }
    }

    private void closeRamAfterConstructionFailure() {
        try {
            ram.close();
        } catch (Exception ignored) {
            // Preserve the construction failure.
        }
    }

    /**
     * Loads a bounded firmware or test payload into guest RAM.
     * The platform boot trampoline starts at 0x1000 and jumps to RAM_BASE.
     */
    public synchronized void writePhysicalMemory(long address, byte[] data) {
        ensureOpen();
        Objects.requireNonNull(data, "data");
        long offset = address - RAM_BASE;
        if (address < RAM_BASE || offset > ram.getLength()
                || data.length > ram.getLength() - offset) {
            throw new IllegalArgumentException("Guest memory write is outside mapped RAM.");
        }
        try {
            ram.store((int) offset, ByteBuffer.wrap(data));
        } catch (IOException exception) {
            throw new IllegalStateException("Could not write guest physical memory.", exception);
        }
    }


    /**
     * Installs OpenSBI in guest RAM and EDK2 code/variable images in the
     * QEMU-virt-compatible pflash windows. Must be called before first guest step.
     */
    public synchronized void installFirmware(RiscVFirmwareBundle bundle) {
        ensureOpen();
        Objects.requireNonNull(bundle, "bundle");
        if (bootStarted || firmwareInstalled) {
            throw new IllegalStateException("Firmware can only be installed once, before guest execution.");
        }

        long ramPlacementStarted = System.nanoTime();
        byte[] opensbiImage = bundle.opensbiImage();
        writePhysicalMemory(RAM_BASE, opensbiImage);
        long opensbiRamPlacementNanos = System.nanoTime() - ramPlacementStarted;

        boolean measureFlashReads = Boolean.getBoolean("mineriscraft.benchmark.firmwareFlashReadTiming");
        long flashRegistrationStarted = System.nanoTime();
        FirmwareFlashDevice code = new FirmwareFlashDevice(
                bundle.edk2CodeImageBuffer(), true, measureFlashReads);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(
                bundle.edk2VariablesImageBuffer(), false, measureFlashReads);
        if (!board.addDevice(FIRMWARE_CODE_BASE, code)) {
            throw new IllegalStateException("Could not map EDK2 code flash at 0x20000000.");
        }
        if (!board.addDevice(FIRMWARE_VARIABLES_BASE, variables)) {
            board.removeDevice(code);
            throw new IllegalStateException("Could not map EDK2 variable flash at 0x22000000.");
        }

        long flashDeviceRegistrationNanos = System.nanoTime() - flashRegistrationStarted;
        long boardInitializationStarted = System.nanoTime();
        try {
            board.initialize(RAM_BASE);
            long boardInitializationNanos = System.nanoTime() - boardInitializationStarted;
            firmwareCode = code;
            firmwareVariables = variables;
            firmwareLoadMetrics = bundle.loadMetrics();
            firmwareInstallMetrics = new FirmwareInstallMetrics(
                    opensbiRamPlacementNanos, flashDeviceRegistrationNanos, boardInitializationNanos);
            firmwareInstalled = true;
        } catch (MemoryAccessException | RuntimeException exception) {
            board.removeDevice(variables);
            board.removeDevice(code);
            throw new IllegalStateException("Could not regenerate DTB for OpenSBI/EDK2 firmware.", exception);
        }
    }

    /** Returns the current mutable UEFI variable flash image, or an empty array. */
    public byte[] captureFirmwareVariablesImage() {
        // The volatile device reference is published at firmware installation
        // and cleared at close. Snapshotting the 32 MiB flash image must not
        // hold the VM monitor used by executeInstructions().
        FirmwareFlashDevice variables = firmwareVariables;
        return variables == null ? new byte[0] : variables.snapshotImage();
    }

    public synchronized Optional<RiscVFirmwareBundle.LoadMetrics> firmwareLoadMetrics() {
        ensureOpen();
        return Optional.ofNullable(firmwareLoadMetrics);
    }

    public synchronized Optional<FirmwareInstallMetrics> firmwareInstallMetrics() {
        ensureOpen();
        return Optional.ofNullable(firmwareInstallMetrics);
    }

    /** Snapshot of flash reads timed by the explicit benchmark-only switch. */
    public synchronized FirmwareFlashTimingSnapshot firmwareFlashTimingSnapshot() {
        ensureOpen();
        FirmwareFlashDevice.AccessTimingSnapshot code = firmwareCode == null
                ? new FirmwareFlashDevice.AccessTimingSnapshot(0L, 0L)
                : firmwareCode.accessTimingSnapshot();
        FirmwareFlashDevice.AccessTimingSnapshot variables = firmwareVariables == null
                ? new FirmwareFlashDevice.AccessTimingSnapshot(0L, 0L)
                : firmwareVariables.accessTimingSnapshot();
        return new FirmwareFlashTimingSnapshot(
                code.timedReads(), code.readNanos(),
                variables.timedReads(), variables.readNanos());
    }

    /** Stops or resumes benchmark-only timers without changing flash behavior. */
    public synchronized void setFirmwareFlashReadTimingEnabled(boolean enabled) {
        ensureOpen();
        if (firmwareCode != null) {
            firmwareCode.setReadTimingEnabled(enabled);
        }
        if (firmwareVariables != null) {
            firmwareVariables.setReadTimingEnabled(enabled);
        }
    }

    public synchronized boolean hasFirmwareInstalled() {
        ensureOpen();
        return firmwareInstalled;
    }

    public synchronized boolean isFirmwareInstalled() {
        ensureOpen();
        return firmwareInstalled;
    }

    public synchronized void attachIso(Iso9660Image image, VmTickBudget budget) {
        ensureOpen();
        if (bootStarted) {
            throw new IllegalStateException("ISO media must be attached before guest firmware starts.");
        }
        if (virtioBlock != null) {
            throw new IllegalStateException("A boot ISO is already attached.");
        }
        Iso9660BlockDevice backing = new Iso9660BlockDevice(image, budget);
        VirtIOBlockDevice device = new VirtIOBlockDevice(board.getMemoryMap(), backing);
        device.setMaxBytesPerThousandCycles(32);
        if (!board.addDevice(VIRTIO_BLOCK_BASE, device)) {
            try {
                device.close();
            } catch (IOException ignored) {
            }
            throw new IllegalStateException("Could not map the VirtIO block device.");
        }
        device.getInterrupt().set(VIRTIO_BLOCK_INTERRUPT, board.getInterruptController());
        try {
            board.initialize(RAM_BASE);
            virtioBlock = device;
        } catch (MemoryAccessException | RuntimeException exception) {
            board.removeDevice(device);
            try {
                device.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw new IllegalStateException("Could not update the guest device tree for the ISO.", exception);
        }
    }


    public synchronized boolean detachIso() {
        ensureOpen();
        if (bootStarted || virtioBlock == null) {
            return false;
        }
        VirtIOBlockDevice device = virtioBlock;
        virtioBlock = null;
        board.removeDevice(device);
        try {
            device.close();
            board.initialize(RAM_BASE);
            return true;
        } catch (IOException | RuntimeException exception) {
            throw new IllegalStateException("Could not detach the guest ISO device cleanly.", exception);
        }
    }


    /**
     * Adds the guest Ethernet interface before firmware starts. A host egress
     * backend must consume frames from networkDevice() and enforce the shared
     * byte budget before forwarding them.
     */
    public synchronized void attachNetworkDevice() {
        ensureOpen();
        if (bootStarted) {
            throw new IllegalStateException("The network device must be attached before guest firmware starts.");
        }
        if (virtioNetwork != null) {
            return;
        }
        VirtIONetworkDevice device = new VirtIONetworkDevice(board.getMemoryMap());
        if (!board.addDevice(VIRTIO_NETWORK_BASE, device)) {
            throw new IllegalStateException("Could not map the VirtIO network device.");
        }
        device.getInterrupt().set(VIRTIO_NETWORK_INTERRUPT, board.getInterruptController());
        try {
            board.initialize(RAM_BASE);
            virtioNetwork = device;
        } catch (MemoryAccessException | RuntimeException exception) {
            board.removeDevice(device);
            throw new IllegalStateException("Could not update the guest device tree for VirtIO network.", exception);
        }
    }

    public synchronized boolean hasAudioDevice() {
        ensureOpen();
        return audioDevice != null;
    }

    public int queuedAudioBytes() {
        GuestPcmAudioDevice device = audioDevice;
        return device == null ? 0 : device.queuedBytes();
    }

    public byte[] drainAudio(int maximumBytes) {
        GuestPcmAudioDevice device = audioDevice;
        return device == null ? new byte[0] : device.drain(maximumBytes);
    }

    public synchronized boolean hasFramebufferDevice() {
        ensureOpen();
        return framebuffer != null;
    }

    public byte[] captureFramebuffer() {
        GuestFramebufferDevice device = framebuffer;
        return device == null ? new byte[0] : device.snapshot();
    }

    public synchronized boolean hasKeyboardDevice() {
        ensureOpen();
        return virtioKeyboard != null;
    }

    public synchronized void sendKeyboardEvent(int evdevKeyCode, boolean pressed) {
        ensureOpen();
        if (virtioKeyboard == null || evdevKeyCode < 0 || evdevKeyCode > 0x2ff) {
            return;
        }
        virtioKeyboard.sendKeyEvent(evdevKeyCode, pressed);
    }

    public synchronized boolean hasPointerDevice() {
        ensureOpen();
        return pointer != null;
    }

    /** Updates the host-fed absolute pointer state consumed by the UEFI driver. */
    public synchronized void sendPointerEvent(int x, int y, int buttons) {
        ensureOpen();
        if (pointer != null) {
            pointer.update(x, y, buttons);
        }
    }

    public synchronized boolean hasNetworkDevice() {
        ensureOpen();
        return virtioNetwork != null;
    }

    public synchronized VirtIONetworkDevice networkDevice() {
        ensureOpen();
        if (virtioNetwork == null) {
            throw new IllegalStateException("No VirtIO network device is attached.");
        }
        return virtioNetwork;
    }

    public synchronized boolean hasIsoAttached() {
        ensureOpen();
        return virtioBlock != null;
    }

    /**
     * Pauses scheduler-driven execution at the next completed instruction batch.
     * The guest remains registered and can be resumed without rebuilding its devices.
     */
    public synchronized void pauseExecution() {
        ensureOpen();
        executionPaused = true;
    }

    /** Resumes a guest paused through {@link #pauseExecution()}. */
    public synchronized void resumeExecution() {
        ensureOpen();
        executionPaused = false;
    }

    public synchronized boolean isExecutionPaused() {
        ensureOpen();
        return executionPaused;
    }

    /**
     * Performs a board-level hard CPU/device reset while preserving mapped RAM and
     * attached platform devices. The normal Sedna boot trampoline and DTB are rebuilt.
     */
    public synchronized void resetExecution() {
        ensureOpen();
        try {
            synchronized (sharedRamExecutionLock) {
                board.reset();
                board.initialize(RAM_BASE);
                board.setRunning(true);
            }
            bootStarted = false;
            executionPaused = false;
            executionResetCount = Math.addExact(executionResetCount, 1L);
        } catch (MemoryAccessException | RuntimeException exception) {
            throw new IllegalStateException("Could not reset the guest virtual platform.", exception);
        }
    }

    public synchronized long executionResetCount() {
        ensureOpen();
        return executionResetCount;
    }

    @Override
    public VmExecutionScheduler.BatchResult executeInstructions(int maximumInstructions) {
        final long monitorWaitStarted = NativeDbtLockDiagnostics.startTimer();
        synchronized (this) {
            if (monitorWaitStarted != 0L) {
                NativeDbtLockDiagnostics.recordSednaVmMonitorWait(
                        Math.max(0L, System.nanoTime() - monitorWaitStarted));
            }
            final long monitorHoldStarted = NativeDbtLockDiagnostics.startTimer();
            try {
                return executeInstructionsLocked(maximumInstructions);
            } finally {
                if (monitorHoldStarted != 0L) {
                    NativeDbtLockDiagnostics.recordSednaVmMonitorHold(
                            Math.max(0L, System.nanoTime() - monitorHoldStarted));
                }
            }
        }
    }

    private VmExecutionScheduler.BatchResult executeInstructionsLocked(int maximumInstructions) {
        if (maximumInstructions < 1) {
            throw new IllegalArgumentException("Instruction batch must be positive.");
        }
        if (closed || !board.isRunning()) {
            return new VmExecutionScheduler.BatchResult(0, true);
        }
        if (executionPaused) {
            return new VmExecutionScheduler.BatchResult(0, false);
        }

        bootStarted = true;
        long batchStarted = System.nanoTime();
        long startPc = board.getCpu().getDebugInterface().getProgramCounter();
        long before = instructionsRetiredUnsafe();

        // Sedna distributes the aggregate cycle budget across the harts,
        // preventing vCPU count from multiplying the server-wide instruction quota.
        long boardStepStarted = System.nanoTime();
        synchronized (sharedRamExecutionLock) {
            board.stepHarts(maximumInstructions);
        }
        long boardStepElapsed = Math.max(0L, System.nanoTime() - boardStepStarted);

        long retired = Math.max(0L, instructionsRetiredUnsafe() - before);
        long endPc = board.getCpu().getDebugInterface().getProgramCounter();
        long elapsed = Math.max(0L, System.nanoTime() - batchStarted);
        executionBatches++;
        executionNanos = Math.addExact(executionNanos, elapsed);
        boardStepNanos = Math.addExact(boardStepNanos, boardStepElapsed);
        lastBatchNanos = elapsed;
        maxBatchNanos = Math.max(maxBatchNanos, elapsed);
        lastBatchRetired = retired;
        lastBatchStartPc = startPc;
        lastBatchEndPc = endPc;

        // Sedna 2.1's R5CPU interface does not expose isHalted().
        // R5Board's running flag is the supported platform stop signal.
        boolean halted = !board.isRunning();
        return new VmExecutionScheduler.BatchResult(retired, halted);
    }

    /**
     * Captures non-invasive guest execution state for boot diagnostics.
     * Sedna's debug memory API performs address translation while bypassing
     * guest access permissions and without mutating the CPU TLB.
     */
    public synchronized ExecutionSnapshot executionSnapshot() {
        ensureOpen();
        CPUDebugInterface debug = board.getCpu().getDebugInterface();
        long pc = debug.getProgramCounter();
        long[] registers = debug.getGeneralRegisters().clone();
        // Sedna 2.1.0 exposes integer registers and memory inspection only;
        // privilege and CSR reads are not part of its CPUDebugInterface.
        long privilege = -1L;
        long satp = 0L;
        byte[] instructionBytes;
        String fetchStatus;
        try {
            instructionBytes = debug.loadDebug(pc, 16);
            fetchStatus = instructionBytes.length == 16 ? "ok" : "partial";
        } catch (MemoryAccessException exception) {
            instructionBytes = new byte[0];
            fetchStatus = "unmapped";
        }

        TranslationSnapshot translation = new TranslationSnapshot(
                false, 0L, "csr-unavailable-sedna-2.1.0", -1);
        MappedMemoryRange mapped = translation.translated()
                ? board.getMemoryMap().getMemoryRange(translation.physicalAddress()) : null;
        String mappedDevice = mapped == null ? "unmapped"
                : mapped.device.getClass().getSimpleName();
        long mappedStart = mapped == null ? 0L : mapped.start;
        long mappedEnd = mapped == null ? 0L : mapped.end;

        return new ExecutionSnapshot(pc, registers, instructionBytes, fetchStatus,
                privilege, satp, translation.translated(), translation.physicalAddress(),
                translation.status(), translation.leafLevel(), mappedDevice, mappedStart, mappedEnd,
                disassemble(instructionBytes),
                firmwareCode == null ? null : firmwareCode.accessSnapshot(),
                firmwareVariables == null ? null : firmwareVariables.accessSnapshot());
    }

    private static String disassemble(byte[] bytes) {
        if (bytes.length < 4) return "unavailable";
        int instruction = (bytes[0] & 0xff)
                | ((bytes[1] & 0xff) << 8)
                | ((bytes[2] & 0xff) << 16)
                | ((bytes[3] & 0xff) << 24);
        int opcode = instruction & 0x7f;
        int rd = (instruction >>> 7) & 0x1f;
        int funct3 = (instruction >>> 12) & 7;
        int rs1 = (instruction >>> 15) & 0x1f;
        int rs2 = (instruction >>> 20) & 0x1f;
        int immediateI = instruction >> 20;
        int immediateS = ((instruction >>> 25) << 5) | ((instruction >>> 7) & 0x1f);
        if ((immediateS & 0x800) != 0) immediateS -= 0x1000;

        if ((instruction & 3) != 3) return "compressed-0x" + Integer.toHexString(instruction & 0xffff);
        if (opcode == 0x03) {
            String[] loads = {"lb", "lh", "lw", "ld", "lbu", "lhu", "lwu", "?"};
            return loads[funct3] + " x" + rd + ", " + immediateI + "(x" + rs1 + ")";
        }
        if (opcode == 0x23) {
            String[] stores = {"sb", "sh", "sw", "sd", "?", "?", "?", "?"};
            return stores[funct3] + " x" + rs2 + ", " + immediateS + "(x" + rs1 + ")";
        }
        if (opcode == 0x13 && funct3 == 0) {
            return "addi x" + rd + ", x" + rs1 + ", " + immediateI;
        }
        if (opcode == 0x67 && funct3 == 0) {
            return "jalr x" + rd + ", " + immediateI + "(x" + rs1 + ")";
        }
        if (opcode == 0x33 && funct3 == 0) {
            return ((instruction >>> 30) & 1) != 0
                    ? "sub x" + rd + ", x" + rs1 + ", x" + rs2
                    : "add x" + rd + ", x" + rs1 + ", x" + rs2;
        }
        return "unknown-0x" + Integer.toHexString(instruction);
    }

    private record TranslationSnapshot(boolean translated, long physicalAddress,
                                       String status, int leafLevel) {
    }

    public record ExecutionSnapshot(long programCounter, long[] generalRegisters,
                                    byte[] instructionBytes, String fetchStatus,
                                    long privilege, long satp, boolean physicalAddressValid,
                                    long physicalProgramCounter, String translationStatus,
                                    int pageTableLeafLevel,
                                    String mappedDevice, long mappedRangeStart, long mappedRangeEnd,
                                    String instructionText,
                                    FirmwareFlashDevice.AccessSnapshot codeFlashAccess,
                                    FirmwareFlashDevice.AccessSnapshot variablesFlashAccess) {
        public ExecutionSnapshot {
            generalRegisters = generalRegisters.clone();
            instructionBytes = instructionBytes.clone();
            Objects.requireNonNull(fetchStatus, "fetchStatus");
            Objects.requireNonNull(translationStatus, "translationStatus");
            Objects.requireNonNull(mappedDevice, "mappedDevice");
            Objects.requireNonNull(instructionText, "instructionText");
        }

        @Override
        public long[] generalRegisters() {
            return generalRegisters.clone();
        }

        @Override
        public byte[] instructionBytes() {
            return instructionBytes.clone();
        }
    }

    public synchronized long instructionsRetired() {
        ensureOpen();
        return instructionsRetiredUnsafe();
    }

    private long instructionsRetiredUnsafe() {
        return board.getTotalInstructionsRetired();
    }

    /** Per-hart VM-lifetime retired instruction counters in hart-ID order. */
    public synchronized long[] instructionsRetiredPerHart() {
        ensureOpen();
        return board.getTotalInstructionsRetiredPerHart();
    }

    /** Number of guest-issued SYSCON_RESET operations handled during this VM's lifetime. */
    public synchronized long guestSystemResetCount() {
        ensureOpen();
        return board.getGuestSystemResetCount();
    }

    /** Number of guest-issued SYSCON_POWEROFF operations handled during this VM's lifetime. */
    public synchronized long guestSystemPowerOffCount() {
        ensureOpen();
        return board.getGuestSystemPowerOffCount();
    }

    /**
     * Captures instruction totals, guest reset counts and Native metrics while the
     * VM execution monitor is held, so benchmark deltas share one instruction boundary.
     */
    public synchronized ExecutionAccountingSnapshot executionAccountingSnapshot() {
        ensureOpen();
        return new ExecutionAccountingSnapshot(instructionsRetiredUnsafe(),
                board.getGuestSystemResetCount(), board.getGuestSystemPowerOffCount(),
                nativeExecutionMetrics(), boardStepNanos);
    }

    public record ExecutionAccountingSnapshot(
            long instructionsRetired,
            long guestSystemResetCount,
            long guestSystemPowerOffCount,
            NativeR5Cpu.NativeExecutionMetrics nativeMetrics,
            long boardStepNanos) {
    }

    public int vcpuCount() {
        return vcpuCount;
    }

    public synchronized ExecutionMetrics executionMetrics() {
        ensureOpen();
        return new ExecutionMetrics(executionBatches, executionNanos, boardStepNanos, lastBatchNanos,
                maxBatchNanos, lastBatchRetired, lastBatchStartPc, lastBatchEndPc);
    }

    /** Returns Native/fallback counters; interpreter-only VMs report opt-in disabled. */
    public synchronized NativeR5Cpu.NativeExecutionMetrics nativeExecutionMetrics() {
        ensureOpen();
        if (board.getCpu() instanceof NativeR5Cpu nativeCpu) {
            return nativeCpu.executionMetrics();
        }
        return new NativeR5Cpu.NativeExecutionMetrics(false, false,
                0, 0, 0, 0, 0, 0, 0, 0, "DISABLED", "NATIVE_OPT_IN_DISABLED",
                -1L, -1L, -1L, -1, 0, -1L, -1L, -1, "{}",
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    public record ExecutionMetrics(long batches, long totalNanos, long boardStepNanos,
                                   long lastBatchNanos, long maxBatchNanos, long lastBatchRetired,
                                   long lastBatchStartPc, long lastBatchEndPc) {
    }

    public synchronized long programCounter() {
        ensureOpen();
        return board.getCpu().getDebugInterface().getProgramCounter();
    }

    public synchronized long[] generalRegisters() {
        ensureOpen();
        return board.getCpu().getDebugInterface().getGeneralRegisters().clone();
    }

    /**
     * Sets an integer register for deterministic guest setup and diagnostics.
     * Register x0 remains hardwired to zero.
     */
    public synchronized void setGeneralRegister(int index, long value) {
        ensureOpen();
        if (index < 0 || index >= 32) {
            throw new IllegalArgumentException("General register index must be between 0 and 31.");
        }
        if (index != 0) {
            board.getCpu().getDebugInterface().getGeneralRegisters()[index] = value;
        }
    }

    public synchronized CPUDebugInterface debugInterface(final int hartId) {
        ensureOpen();
        if (hartId < 0 || hartId >= vcpuCount) {
            throw new IllegalArgumentException("Hart ID is outside the configured vCPU range.");
        }
        return board.getCpus().get(hartId).getDebugInterface();
    }

    public synchronized long programCounter(final int hartId) {
        return debugInterface(hartId).getProgramCounter();
    }

    public synchronized long[] generalRegisters(final int hartId) {
        return debugInterface(hartId).getGeneralRegisters();
    }

    public synchronized CPUDebugInterface debugInterface() {
        ensureOpen();
        return board.getCpu().getDebugInterface();
    }

    public synchronized MemoryMap memoryMap() {
        ensureOpen();
        return board.getMemoryMap();
    }


    public SerialDevice serialDevice() {
        ensureOpen();
        return uart;
    }

    public boolean writeSerialInput(byte[] input) {
        Objects.requireNonNull(input, "input");
        synchronized (serialLifecycleLock) {
            ensureOpen();
            return uart.putBytes(input) == input.length;
        }
    }

    /**
     * UART owns a device-level lock for transmit FIFO/register access. Do not
     * take the VM lifecycle monitor here: guest execution holds that monitor
     * for the complete instruction batch and must not stall serial polling.
     */
    public byte[] readSerialOutput(int maximumBytes) {
        synchronized (serialLifecycleLock) {
            ensureOpen();
            return readSerialOutputDevice(maximumBytes);
        }
    }

    /**
     * Verbose-only variant that separates UART device-lock wait from the
     * protected read operation without acquiring the SednaVm instance monitor.
     */
    public SerialOutputRead readSerialOutputTimed(int maximumBytes) {
        synchronized (serialLifecycleLock) {
            ensureOpen();
            if (maximumBytes < 0) {
                throw new IllegalArgumentException("Maximum byte count must not be negative.");
            }
            byte[] result = new byte[maximumBytes];
            int count = 0;
            long lockWaitNanos = 0L;
            long readNanos = 0L;
            while (count < maximumBytes) {
                UART16550A.TimedRead timed = uart.readTimed();
                lockWaitNanos = Math.addExact(lockWaitNanos, timed.lockWaitNanos());
                readNanos = Math.addExact(readNanos, timed.readNanos());
                if (timed.value() < 0) {
                    break;
                }
                result[count++] = (byte) timed.value();
            }
            return new SerialOutputRead(java.util.Arrays.copyOf(result, count),
                    lockWaitNanos, readNanos);
        }
    }

    private byte[] readSerialOutputDevice(int maximumBytes) {
        ensureOpen();
        if (maximumBytes < 0) {
            throw new IllegalArgumentException("Maximum byte count must not be negative.");
        }
        byte[] result = new byte[maximumBytes];
        int count = 0;
        while (count < maximumBytes) {
            int value = uart.read();
            if (value < 0) {
                break;
            }
            result[count++] = (byte) value;
        }
        return java.util.Arrays.copyOf(result, count);
    }

    public record SerialOutputRead(byte[] bytes, long uartLockWaitNanos, long readNanos) {
        public SerialOutputRead {
            Objects.requireNonNull(bytes, "bytes");
            if (uartLockWaitNanos < 0L || readNanos < 0L) {
                throw new IllegalArgumentException("Serial read timings must not be negative.");
            }
        }
    }

    public synchronized boolean isHalted() {
        return closed || !board.isRunning();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Guest VM is closed.");
        }
    }

    @Override
    public synchronized void close() {
        synchronized (serialLifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        board.setRunning(false);
        // The native DBT borrows the RAM allocation; destroy it before closing PhysicalMemory.
        if (board.getCpu() instanceof NativeR5Cpu nativeCpu) {
            nativeCpu.close();
        }
        RuntimeException failure = null;

        if (virtioBlock != null) {
            board.removeDevice(virtioBlock);
            try {
                virtioBlock.close();
            } catch (IOException exception) {
                failure = new IllegalStateException("Failed to close the guest ISO block device.", exception);
            }
            virtioBlock = null;
        }
        if (virtioNetwork != null) {
            board.removeDevice(virtioNetwork);
            virtioNetwork = null;
        }
        board.removeDevice(uart);
        if (virtioKeyboard != null) {
            board.removeDevice(virtioKeyboard);
            virtioKeyboard = null;
        }
        if (pointer != null) {
            board.removeDevice(pointer);
            pointer = null;
        }
        if (framebuffer != null) {
            board.removeDevice(framebuffer);
            framebuffer = null;
        }
        if (audioDevice != null) {
            board.removeDevice(audioDevice);
            audioDevice = null;
        }
        if (firmwareVariables != null) {
            board.removeDevice(firmwareVariables);
            firmwareVariables = null;
        }
        if (firmwareCode != null) {
            board.removeDevice(firmwareCode);
            firmwareCode = null;
        }
        board.removeDevice(ram);
        try {
            ram.close();
        } catch (Exception exception) {
            RuntimeException memoryFailure =
                    new IllegalStateException("Failed to release guest RAM.", exception);
            if (failure == null) {
                failure = memoryFailure;
            } else {
                failure.addSuppressed(memoryFailure);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
