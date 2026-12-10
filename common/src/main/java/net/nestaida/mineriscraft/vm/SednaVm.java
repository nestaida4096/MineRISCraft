package net.nestaida.mineriscraft.vm;

import li.cil.sedna.Sedna;
import li.cil.sedna.devicetree.DeviceTreeRegistry;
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
import li.cil.sedna.riscv.R5CSR;
import li.cil.sedna.riscv.R5Board;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * A single-hart RV64GC Sedna virtual platform.
 *
 * <p>Uses Sedna's R5Board for the CPU, CLINT, PLIC, system controller,
 * boot trampoline and flattened device tree. MineRISCraft adds bounded RAM
 * and a 16550A UART at the conventional QEMU virt address.</p>
 */
public final class SednaVm implements VmExecutionScheduler.InstructionExecutor, AutoCloseable {
    public static final long RAM_BASE = 0x80000000L;
    public static final long UART_BASE = 0x10000000L;
    public static final int UART_INTERRUPT = 10;
    public static final long VIRTIO_BLOCK_BASE = 0x10001000L;
    public static final int VIRTIO_BLOCK_INTERRUPT = 1;
    public static final long VIRTIO_NETWORK_BASE = 0x10002000L;
    public static final int VIRTIO_NETWORK_INTERRUPT = 2;
    public static final long VIRTIO_KEYBOARD_BASE = 0x10003000L;
    public static final int VIRTIO_KEYBOARD_INTERRUPT = 3;
    public static final long FRAMEBUFFER_BASE = 0x30000000L;
    public static final long AUDIO_BASE = 0x10005000L;
    public static final long FIRMWARE_CODE_BASE = 0x20000000L;
    public static final long FIRMWARE_VARIABLES_BASE = 0x22000000L;

    private final PhysicalMemory ram;
    private final R5Board board;
    private final UART16550A uart;
    private VirtIOBlockDevice virtioBlock;
    private VirtIONetworkDevice virtioNetwork;
    private VirtIOKeyboardDevice virtioKeyboard;
    private GuestFramebufferDevice framebuffer;
    private GuestPcmAudioDevice audioDevice;
    private FirmwareFlashDevice firmwareCode;
    private FirmwareFlashDevice firmwareVariables;
    private boolean firmwareInstalled;
    private boolean bootStarted;
    private boolean closed;
    private long executionBatches;
    private long executionNanos;
    private long lastBatchNanos;
    private long maxBatchNanos;
    private long lastBatchRetired;
    private long lastBatchStartPc;
    private long lastBatchEndPc;

    public SednaVm(int ramMiB, VmResourceLimits limits) {
        Objects.requireNonNull(limits, "limits");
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
        DeviceTreeRegistry.putProvider(GuestPcmAudioDevice.class, new GuestPcmAudioDeviceProvider());
        DeviceTreeRegistry.putProvider(UART16550A.class, new RiscVVirtUartProvider());
        board = new R5Board();
        ram = Memory.create((int) bytes);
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

        framebuffer = new GuestFramebufferDevice();
        if (!board.addDevice(FRAMEBUFFER_BASE, framebuffer)) {
            board.removeDevice(keyboard);
            board.removeDevice(uart);
            board.removeDevice(ram);
            closeRamAfterConstructionFailure();
            throw new IllegalStateException("Could not map the guest framebuffer.");
        }

        audioDevice = new GuestPcmAudioDevice();
        if (!board.addDevice(AUDIO_BASE, audioDevice)) {
            board.removeDevice(framebuffer);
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
            board.getCpu().invalidateCaches();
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

        byte[] opensbiImage = bundle.opensbiImage();
        writePhysicalMemory(RAM_BASE, opensbiImage);

        FirmwareFlashDevice code = new FirmwareFlashDevice(bundle.edk2CodeImageBuffer(), true);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(bundle.edk2VariablesImageBuffer(), false);
        if (!board.addDevice(FIRMWARE_CODE_BASE, code)) {
            throw new IllegalStateException("Could not map EDK2 code flash at 0x20000000.");
        }
        if (!board.addDevice(FIRMWARE_VARIABLES_BASE, variables)) {
            board.removeDevice(code);
            throw new IllegalStateException("Could not map EDK2 variable flash at 0x22000000.");
        }

        try {
            board.initialize(RAM_BASE);
            firmwareCode = code;
            firmwareVariables = variables;
            firmwareInstalled = true;
        } catch (MemoryAccessException | RuntimeException exception) {
            board.removeDevice(variables);
            board.removeDevice(code);
            throw new IllegalStateException("Could not regenerate DTB for OpenSBI/EDK2 firmware.", exception);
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

    public synchronized int queuedAudioBytes() {
        ensureOpen();
        return audioDevice == null ? 0 : audioDevice.queuedBytes();
    }

    public synchronized byte[] drainAudio(int maximumBytes) {
        ensureOpen();
        return audioDevice == null ? new byte[0] : audioDevice.drain(maximumBytes);
    }

    public synchronized boolean hasFramebufferDevice() {
        ensureOpen();
        return framebuffer != null;
    }

    public synchronized byte[] captureFramebuffer() {
        ensureOpen();
        return framebuffer == null ? new byte[0] : framebuffer.snapshot();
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

    @Override
    public synchronized VmExecutionScheduler.BatchResult executeInstructions(int maximumInstructions) {
        if (maximumInstructions < 1) {
            throw new IllegalArgumentException("Instruction batch must be positive.");
        }
        if (closed || !board.isRunning()) {
            return new VmExecutionScheduler.BatchResult(0, true);
        }

        bootStarted = true;
        long batchStarted = System.nanoTime();
        long startPc = board.getCpu().getDebugInterface().getProgramCounter();
        long before = board.getCpu().getInstructionsRetired();

        // R5Board.step(cycles) enters Sedna's normal interpreter loop. Sedna
        // retires at most one instruction per cycle, so this is a bounded batch
        // of up to maximumInstructions rather than one debugger call per opcode.
        board.step(maximumInstructions);

        long retired = Math.max(0L, board.getCpu().getInstructionsRetired() - before);
        long endPc = board.getCpu().getDebugInterface().getProgramCounter();
        long elapsed = Math.max(0L, System.nanoTime() - batchStarted);
        executionBatches++;
        executionNanos = Math.addExact(executionNanos, elapsed);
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
        long privilege = debug.getRegister(68);
        long satp = debug.getRegister(0x1000 + R5CSR.SATP);
        byte[] instructionBytes;
        String fetchStatus;
        try {
            instructionBytes = debug.loadDebug(pc, 16);
            fetchStatus = instructionBytes.length == 16 ? "ok" : "partial";
        } catch (MemoryAccessException exception) {
            instructionBytes = new byte[0];
            fetchStatus = "unmapped";
        }

        TranslationSnapshot translation = translateForDiagnostics(pc, privilege, satp);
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

    private TranslationSnapshot translateForDiagnostics(long virtualAddress, long privilege, long satp) {
        if (privilege == R5.PRIVILEGE_M) {
            return new TranslationSnapshot(true, virtualAddress, "bare-m", -1);
        }

        int mode = (int) (satp >>> 60);
        if (mode == 0) {
            return new TranslationSnapshot(true, virtualAddress, "bare", -1);
        }

        final int levels;
        final String modeName;
        if (mode == 8) {
            levels = 3;
            modeName = "sv39";
        } else if (mode == 9) {
            levels = 4;
            modeName = "sv48";
        } else if (mode == 10) {
            levels = 5;
            modeName = "sv57";
        } else {
            return new TranslationSnapshot(false, 0L, "unsupported-mode-" + mode, -1);
        }

        int addressBits = 12 + 9 * levels;
        int canonicalShift = Long.SIZE - addressBits;
        if ((virtualAddress << canonicalShift >> canonicalShift) != virtualAddress) {
            return new TranslationSnapshot(false, 0L, modeName + "-noncanonical", -1);
        }

        long ppnMask = (1L << 44) - 1L;
        long tableAddress = (satp & ppnMask) << 12;
        try {
            for (int level = levels - 1; level >= 0; level--) {
                int vpnShift = 12 + 9 * level;
                long vpn = (virtualAddress >>> vpnShift) & 0x1ffL;
                long pteAddress = tableAddress + vpn * 8L;
                long pte = board.getMemoryMap().load(pteAddress, 3);

                boolean valid = (pte & 1L) != 0;
                boolean read = (pte & 2L) != 0;
                boolean write = (pte & 4L) != 0;
                boolean execute = (pte & 8L) != 0;
                if (!valid || (write && !read)) {
                    return new TranslationSnapshot(false, 0L,
                            modeName + "-invalid-pte-l" + level, level);
                }

                if (!read && !write && !execute) {
                    tableAddress = ((pte >>> 10) & ppnMask) << 12;
                    continue;
                }

                long ppn = (pte >>> 10) & ppnMask;
                if (level > 0) {
                    long lowerPpnMask = (1L << (9 * level)) - 1L;
                    if ((ppn & lowerPpnMask) != 0) {
                        return new TranslationSnapshot(false, 0L,
                                modeName + "-misaligned-superpage-l" + level, level);
                    }
                }
                long pageMask = (1L << vpnShift) - 1L;
                long physicalAddress = ((ppn << 12) & ~pageMask)
                        | (virtualAddress & pageMask);
                return new TranslationSnapshot(true, physicalAddress,
                        modeName + "-leaf-l" + level, level);
            }
            return new TranslationSnapshot(false, 0L, modeName + "-no-leaf", -1);
        } catch (MemoryAccessException | ArithmeticException exception) {
            return new TranslationSnapshot(false, 0L, modeName + "-page-walk-failed", -1);
        }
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
        return board.getCpu().getInstructionsRetired();
    }

    public synchronized ExecutionMetrics executionMetrics() {
        ensureOpen();
        return new ExecutionMetrics(executionBatches, executionNanos, lastBatchNanos,
                maxBatchNanos, lastBatchRetired, lastBatchStartPc, lastBatchEndPc);
    }

    public record ExecutionMetrics(long batches, long totalNanos, long lastBatchNanos,
                                   long maxBatchNanos, long lastBatchRetired,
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

    public synchronized boolean writeSerialInput(byte[] input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        for (byte value : input) {
            if (!uart.canPutByte()) {
                return false;
            }
            uart.putByte(value);
        }
        return true;
    }

    public synchronized byte[] readSerialOutput(int maximumBytes) {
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
        if (closed) {
            return;
        }
        closed = true;
        board.setRunning(false);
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
