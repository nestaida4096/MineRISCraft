package net.nestaida.mineriscraft.vm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.Locale;
import java.io.IOException;
import java.nio.file.Path;
import net.nestaida.mineriscraft.iso.Iso9660Image;
import net.nestaida.mineriscraft.firmware.RiscVFirmwareBundle;
import net.nestaida.mineriscraft.firmware.FirmwareFlashDevice;
import net.nestaida.mineriscraft.firmware.FirmwareVariableStore;
import net.nestaida.mineriscraft.net.GuestNetworkBridge;

/**
 * Owns the complete server-side lifecycle for Sedna guests: reservation,
 * allocation, scheduler registration, halt/fault cleanup and RAM release.
 *
 * <p>All methods are intended to be called from the logical server thread.</p>
 */
public final class VmRuntimeManager implements AutoCloseable {
    private final VmResourceLimits limits;
    private final VmReservationManager reservations;
    private final VmExecutionScheduler scheduler;
    private final FirmwareVariableStore firmwareVariableStore;
    private final Object schedulerLock = new Object();
    private final Map<UUID, RunningGuest> guests = new LinkedHashMap<>();
    private volatile boolean closed;

    public VmRuntimeManager(VmResourceLimits limits) {
        this(limits, null);
    }

    public VmRuntimeManager(VmResourceLimits limits, Path firmwareVariableDirectory) {
        this.limits = Objects.requireNonNull(limits, "limits");
        firmwareVariableStore = firmwareVariableDirectory == null
                ? null : new FirmwareVariableStore(firmwareVariableDirectory);
        reservations = new VmReservationManager(limits);
        scheduler = new VmExecutionScheduler(limits);
    }

    public synchronized Optional<GuestHandle> create(UUID ownerId, int ramMiB) {
        return create(ownerId, ramMiB, 1);
    }

    public synchronized Optional<GuestHandle> create(UUID ownerId, int ramMiB, int vcpuCount) {
        return create(ownerId, ramMiB, "default", vcpuCount);
    }

    public synchronized Optional<GuestHandle> create(
            UUID ownerId, int ramMiB, String firmwareProfileName) {
        return create(ownerId, ramMiB, firmwareProfileName, 1);
    }

    public synchronized Optional<GuestHandle> create(
            UUID ownerId, int ramMiB, String firmwareProfileName, int vcpuCount) {
        return createPrepared(ownerId, ramMiB, firmwareProfileName, null, null, 0, vcpuCount);
    }

    /**
     * Prepares firmware and boot media before registering the guest with the
     * execution scheduler. This prevents the worker from running BDS before
     * the requested ISO has been attached.
     */
    public synchronized Optional<GuestHandle> createPrepared(
            UUID ownerId,
            int ramMiB,
            String firmwareProfileName,
            Path firmwareDirectory,
            Path isoPath,
            long maxIsoBytes) {
        return createPrepared(ownerId, ramMiB, firmwareProfileName,
                firmwareDirectory, isoPath, maxIsoBytes, 1);
    }

    public synchronized Optional<GuestHandle> createPrepared(
            UUID ownerId,
            int ramMiB,
            String firmwareProfileName,
            Path firmwareDirectory,
            Path isoPath,
            long maxIsoBytes,
            int vcpuCount) {
        ensureOpen();
        firmwareProfileName = normalizeFirmwareProfileName(firmwareProfileName);
        for (RunningGuest existing : guests.values()) {
            if (existing.reservation().ownerId().equals(ownerId)
                    && existing.firmwareProfileName().equals(firmwareProfileName)) {
                // A profile is exclusive while its VM is active. Creation APIs
                // report this resource conflict through the same empty result
                // used for server-wide and per-owner capacity limits.
                return Optional.empty();
            }
        }

        Optional<VmReservationManager.Reservation> reservation = reservations.reserve(ownerId, ramMiB, vcpuCount);
        if (reservation.isEmpty()) {
            return Optional.empty();
        }

        VmReservationManager.Reservation slot = reservation.get();
        SednaVm vm = null;
        try {
            vm = new SednaVm(ramMiB, limits, vcpuCount);
            vm.attachNetworkDevice();

            Optional<RiscVFirmwareBundle> embedded = RiscVFirmwareBundle.loadEmbeddedIfPresent();
            if (embedded.isPresent()) {
                vm.installFirmware(restoreVariables(embedded.get(), ownerId, firmwareProfileName));
            } else if (firmwareDirectory != null) {
                vm.installFirmware(restoreVariables(
                        RiscVFirmwareBundle.load(firmwareDirectory), ownerId, firmwareProfileName));
            }

            if (isoPath != null) {
                attachIsoBeforeStart(vm, isoPath, maxIsoBytes);
            }

            boolean registered;
            synchronized (schedulerLock) {
                registered = scheduler.register(slot.id(), vm);
            }
            if (!registered) {
                vm.close();
                reservations.release(slot.id());
                return Optional.empty();
            }
            guests.put(slot.id(), new RunningGuest(slot, vm, System.nanoTime(), firmwareProfileName));
            return Optional.of(new GuestHandle(slot.id(), slot.ownerId(), slot.ramMiB(), slot.vcpuCount()));
        } catch (IOException exception) {
            if (vm != null) {
                try {
                    vm.close();
                } catch (RuntimeException closeFailure) {
                    exception.addSuppressed(closeFailure);
                }
            }
            reservations.release(slot.id());
            throw new IllegalStateException("Could not prepare MineRISCraft firmware or boot media.", exception);
        } catch (RuntimeException exception) {
            if (vm != null) {
                try {
                    vm.close();
                } catch (RuntimeException closeFailure) {
                    exception.addSuppressed(closeFailure);
                }
            }
            reservations.release(slot.id());
            throw exception;
        }
    }

    private void attachIsoBeforeStart(SednaVm vm, Path isoPath, long maxIsoBytes) throws IOException {
        Iso9660Image image = Iso9660Image.open(isoPath, maxIsoBytes);
        try {
            if (image.efiBootEntry().isEmpty()) {
                throw new IOException("The ISO does not contain a bootable EFI El Torito entry.");
            }
            vm.attachIso(image, scheduler.budget());
        } catch (IOException | RuntimeException exception) {
            try {
                image.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
    }



    /**
     * Installs the OpenSBI/EDK2 images bundled inside the MineRISCraft mod JAR.
     */
    public synchronized boolean installEmbeddedFirmware(UUID guestId) throws IOException {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        guest.vm().installFirmware(restoreVariables(
                RiscVFirmwareBundle.loadEmbedded(), guest.reservation().ownerId(), guest.firmwareProfileName()));
        return true;
    }

    /**
     * Installs administrator-built OpenSBI/EDK2 images before the guest boots.
     */
    public synchronized boolean installFirmware(UUID guestId, Path firmwareDirectory) throws IOException {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        guest.vm().installFirmware(restoreVariables(
                RiscVFirmwareBundle.load(firmwareDirectory),
                guest.reservation().ownerId(), guest.firmwareProfileName()));
        return true;
    }

    /**
     * Attach an administrator-selected ISO before the guest executes its first
     * instruction. The VM's DTB is regenerated so firmware can discover VirtIO.
     */
    public synchronized boolean attachIso(UUID guestId, Path isoPath, long maxIsoBytes) throws IOException {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        Iso9660Image image = Iso9660Image.open(isoPath, maxIsoBytes);
        try {
            if (image.efiBootEntry().isEmpty()) {
                throw new IOException("The ISO does not contain a bootable EFI El Torito entry.");
            }
            guest.vm().attachIso(image, scheduler.budget());
            return true;
        } catch (IOException | RuntimeException exception) {
            try {
                image.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
    }

    public synchronized boolean detachIso(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        return guest != null && guest.vm().detachIso();
    }



    public synchronized Optional<GuestNetworkBridge> createNetworkBridge(
            UUID guestId, GuestNetworkBridge.FrameSink sink) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null || !guest.vm().hasNetworkDevice()) {
            return Optional.empty();
        }
        return Optional.of(new GuestNetworkBridge(
                guest.vm().networkDevice(), scheduler.budget(), sink));
    }

    /** Returns a stable snapshot of currently registered guests. */
    public synchronized List<GuestHandle> listHandles() {
        ensureOpen();
        List<GuestHandle> result = new ArrayList<>(guests.size());
        for (RunningGuest guest : guests.values()) {
            VmReservationManager.Reservation reservation = guest.reservation();
            result.add(new GuestHandle(reservation.id(), reservation.ownerId(), reservation.ramMiB(), reservation.vcpuCount()));
        }
        return List.copyOf(result);
    }

    /** Pauses a guest at a completed scheduler batch without unregistering it. */
    public synchronized boolean pauseGuest(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        guest.vm().pauseExecution();
        return true;
    }

    /** Resumes a guest previously paused with {@link #pauseGuest(UUID)}. */
    public synchronized boolean resumeGuest(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        guest.vm().resumeExecution();
        return true;
    }

    /**
     * Resets the guest CPU and resettable devices at a scheduler boundary.
     * RAM, VM identity, reservations and attached non-resettable resources remain allocated.
     */
    public synchronized boolean resetGuest(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return false;
        }
        synchronized (schedulerLock) {
            guest.vm().resetExecution();
        }
        return true;
    }

    public Optional<GuestInfo> getGuestInfo(UUID guestId) {
        RunningGuest guest = findGuest(guestId);
        if (guest == null) {
            return Optional.empty();
        }
        SednaVm vm = guest.vm();
        long elapsedNanos = Math.max(0L, System.nanoTime() - guest.createdAtNanos());
        return Optional.of(new GuestInfo(
                new GuestHandle(guest.reservation().id(), guest.reservation().ownerId(),
                        guest.reservation().ramMiB(), guest.reservation().vcpuCount()),
                elapsedNanos / 1_000_000_000L,
                vm.isHalted(),
                vm.isExecutionPaused(),
                vm.executionResetCount(),
                vm.programCounter(),
                vm.instructionsRetired(),
                vm.executionMetrics(),
                vm.hasFirmwareInstalled(),
                vm.hasIsoAttached(),
                vm.hasNetworkDevice(),
                vm.hasKeyboardDevice(),
                vm.hasFramebufferDevice(),
                vm.hasAudioDevice(),
                vm.nativeExecutionMetrics()));
    }

    public Optional<SednaVm.ExecutionSnapshot> getExecutionSnapshot(UUID guestId) {
        RunningGuest guest = findGuest(guestId);
        return guest == null ? Optional.empty() : Optional.of(guest.vm().executionSnapshot());
    }

    public int queuedAudioBytes(UUID guestId) {
        RunningGuest guest = findGuest(guestId);
        return guest == null ? 0 : guest.vm().queuedAudioBytes();
    }

    public synchronized boolean tryConsumeNetworkBytes(long amount) {
        ensureOpen();
        return scheduler.budget().tryConsumeNetworkBytes(amount);
    }

    public byte[] drainAudio(UUID guestId, int maximumBytes) {
        RunningGuest guest = findGuest(guestId);
        return guest == null ? new byte[0] : guest.vm().drainAudio(maximumBytes);
    }

    public byte[] captureFramebuffer(UUID guestId) {
        RunningGuest guest = findGuest(guestId);
        return guest == null ? new byte[0] : guest.vm().captureFramebuffer();
    }

    public synchronized boolean sendKeyboardEvent(UUID guestId, int evdevKeyCode, boolean pressed) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null || !guest.vm().hasKeyboardDevice()) {
            return false;
        }
        guest.vm().sendKeyboardEvent(evdevKeyCode, pressed);
        return true;
    }

    public synchronized boolean sendPointerEvent(UUID guestId, int x, int y, int buttons) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null || !guest.vm().hasPointerDevice()) {
            return false;
        }
        guest.vm().sendPointerEvent(x, y, buttons);
        return true;
    }

    /**
     * Periodic checkpoint of UEFI variables. The worker invokes this from its
     * bounded background thread; images are compressed and atomically replaced.
     */
    public void persistFirmwareVariables() throws IOException {
        if (firmwareVariableStore == null) return;
        // Registry snapshot only: flash copy, compression and file I/O run
        // without holding the manager monitor.
        List<RunningGuest> snapshot;
        synchronized (this) {
            ensureOpen();
            snapshot = List.copyOf(guests.values());
        }
        IOException failure = null;
        for (RunningGuest guest : snapshot) {
            try {
                persistGuestVariables(guest);
            } catch (IOException exception) {
                if (failure == null) failure = exception;
                else failure.addSuppressed(exception);
            }
        }
        if (failure != null) throw failure;
    }

    public synchronized boolean writeSerialInput(UUID guestId, byte[] input) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        return guest != null && guest.vm().writeSerialInput(input);
    }

    public byte[] readSerialOutput(UUID guestId, int maximumBytes) {
        RunningGuest guest = findGuest(guestId);
        return guest == null ? new byte[0] : guest.vm().readSerialOutput(maximumBytes);
    }

    /**
     * Verbose-diagnostics variant that separates manager-registry monitor wait,
     * UART device-lock wait, and the actual UART drain. It does not acquire the
     * Sedna VM execution monitor.
     */
    public TimedSerialOutput readSerialOutputTimed(UUID guestId, int maximumBytes) {
        long managerWaitStarted = System.nanoTime();
        RunningGuest guest;
        long managerWaitNanos;
        synchronized (this) {
            long acquiredAt = System.nanoTime();
            ensureOpen();
            guest = guests.get(guestId);
            managerWaitNanos = Math.max(0L, acquiredAt - managerWaitStarted);
        }
        if (guest == null) {
            return new TimedSerialOutput(new byte[0], managerWaitNanos, 0L, 0L);
        }
        SednaVm.SerialOutputRead read = guest.vm().readSerialOutputTimed(maximumBytes);
        return new TimedSerialOutput(read.bytes(), managerWaitNanos,
                read.uartLockWaitNanos(), read.readNanos());
    }

    public record TimedSerialOutput(byte[] bytes, long managerWaitNanos,
                                    long uartLockWaitNanos, long readNanos) {
        public TimedSerialOutput {
            Objects.requireNonNull(bytes, "bytes");
            if (managerWaitNanos < 0L || uartLockWaitNanos < 0L || readNanos < 0L) {
                throw new IllegalArgumentException("Timed serial output values must not be negative.");
            }
        }
    }

    public synchronized Optional<GuestHandle> getHandle(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        if (guest == null) {
            return Optional.empty();
        }
        VmReservationManager.Reservation reservation = guest.reservation();
        return Optional.of(new GuestHandle(reservation.id(), reservation.ownerId(), reservation.ramMiB(), reservation.vcpuCount()));
    }

    public synchronized Optional<SednaVm> getVm(UUID guestId) {
        ensureOpen();
        RunningGuest guest = guests.get(guestId);
        return guest == null ? Optional.empty() : Optional.of(guest.vm());
    }

    public synchronized boolean closeGuest(UUID guestId) {
        RunningGuest guest = guests.remove(guestId);
        if (guest == null) {
            return false;
        }
        synchronized (schedulerLock) {
            scheduler.unregister(guestId);
        }
        RuntimeException closeFailure = null;
        IOException persistenceFailure = null;
        try {
            persistGuestVariables(guest);
        } catch (IOException exception) {
            persistenceFailure = exception;
        }
        try {
            guest.vm().close();
        } catch (RuntimeException exception) {
            closeFailure = exception;
        } finally {
            reservations.release(guestId);
        }
        if (persistenceFailure != null) {
            IllegalStateException wrapped = new IllegalStateException(
                    "Could not persist this VM's UEFI variable store.", persistenceFailure);
            if (closeFailure != null) {
                wrapped.addSuppressed(closeFailure);
            }
            throw wrapped;
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
        return true;
    }

    public VmExecutionScheduler.TickResult tick(long serverTick) {
        return tick(serverTick, Long.MAX_VALUE);
    }

    public VmExecutionScheduler.TickResult tick(long interval, long maximumInstructions) {
        ensureOpen();
        VmExecutionScheduler.TickResult result;
        synchronized (schedulerLock) {
            result = scheduler.tick(interval, maximumInstructions);
        }
        if (!result.haltedGuests().isEmpty() || !result.failures().isEmpty()) {
            synchronized (this) {
                for (UUID haltedId : result.haltedGuests()) closeGuest(haltedId);
                for (VmExecutionScheduler.GuestFailure failure : result.failures()) closeGuest(failure.guestId());
            }
        }
        return result;
    }

    public VmExecutionScheduler.Metrics executionSchedulerMetrics() {
        synchronized (schedulerLock) {
            return scheduler.metrics();
        }
    }

    public long maxInstructionsPerInterval() {
        return limits.maxInstructionsPerTick();
    }

    public long remainingInstructionBudget() {
        return scheduler.budget().remainingInstructions();
    }

    public synchronized int activeCount() {
        return guests.size();
    }

    public synchronized int reservedRamMiB() {
        return reservations.reservedRamMiB();
    }

    public synchronized int reservedVcpus() {
        return reservations.reservedVcpus();
    }

    private synchronized RunningGuest findGuest(UUID guestId) {
        ensureOpen();
        return guests.get(guestId);
    }

    private static String normalizeFirmwareProfileName(String profileName) {
        if (profileName == null || !profileName.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) {
            throw new IllegalArgumentException(
                    "VM profile names must be 1-32 ASCII letters, digits, dots, underscores or hyphens.");
        }
        return profileName.toLowerCase(Locale.ROOT);
    }

    private RiscVFirmwareBundle restoreVariables(
            RiscVFirmwareBundle bundle, UUID ownerId, String profileName) throws IOException {
        if (firmwareVariableStore == null) {
            return bundle;
        }
        byte[] saved = firmwareVariableStore.load(ownerId, profileName);
        return saved == null ? bundle : bundle.withVariables(saved);
    }

    private void persistGuestVariables(RunningGuest guest) throws IOException {
        if (firmwareVariableStore == null) return;

        // Serialize snapshot + save per guest. An older periodic checkpoint
        // must not finish after closeGuest's final checkpoint and overwrite it.
        synchronized (guest) {
            byte[] image;
            try {
                image = guest.vm().captureFirmwareVariablesImage();
            } catch (IllegalStateException exception) {
                if ("Guest VM is closed.".equals(exception.getMessage())) return;
                throw exception;
            }
            if (image.length == FirmwareFlashDevice.IMAGE_SIZE) {
                firmwareVariableStore.save(
                        guest.reservation().ownerId(), guest.firmwareProfileName(), image);
            }
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VM runtime manager is closed.");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        List<UUID> ids = new ArrayList<>(guests.keySet());
        RuntimeException failure = null;
        for (UUID id : ids) {
            try {
                closeGuest(id);
            } catch (RuntimeException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        // Emit opt-in timing metrics after every guest CPU has been closed. The shutdown hook
        // remains a fallback for processes that do not close their runtime manager cleanly.
        NativeDbtLockDiagnostics.printSummaryNow();
        if (failure != null) {
            throw failure;
        }
    }

    public record GuestHandle(UUID id, UUID ownerId, int ramMiB, int vcpuCount) {
        public GuestHandle(UUID id, UUID ownerId, int ramMiB) {
            this(id, ownerId, ramMiB, 1);
        }
    }

    public record GuestInfo(GuestHandle handle, long uptimeSeconds, boolean halted,
                            boolean paused, long resetCount,
                            long programCounter, long instructionsRetired,
                            SednaVm.ExecutionMetrics executionMetrics,
                            boolean firmwareInstalled, boolean isoAttached,
                            boolean networkAttached, boolean keyboardAttached,
                            boolean framebufferAttached, boolean audioAttached,
                            NativeR5Cpu.NativeExecutionMetrics nativeExecutionMetrics) {
    }

    private record RunningGuest(VmReservationManager.Reservation reservation, SednaVm vm,
                                long createdAtNanos, String firmwareProfileName) {
    }
}
