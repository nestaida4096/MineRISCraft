package net.nestaida.mineriscraft.vm;

import net.nestaida.mineriscraft.MineRISCraft;
import net.nestaida.mineriscraft.firmware.FirmwareFlashDevice;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;

/**
 * Bounded guest-I/O sampler owned by the VM worker. It never calls Minecraft
 * APIs; the logical server thread drains the mailboxes and performs networking.
 */
public final class VmExecutionWorker implements AutoCloseable {
    private static final long ACCOUNTING_INTERVAL_NANOS = 50_000_000L;
    private static final long MAX_INSTRUCTIONS_PER_SLICE = 1_000_000L;
    private static final long IDLE_POLL_DELAY_NANOS = 1_000_000L;
    private static final long DIAGNOSTIC_INTERVAL_NANOS = 5_000_000_000L;
    private static final boolean VERBOSE_DIAGNOSTICS =
            Boolean.getBoolean("mineriscraft.vm.diagnostics.verbose");
    private static final long AUDIO_INTERVAL_NANOS = 10_000_000L;
    private static final long FRAME_INTERVAL_NANOS = 100_000_000L;
    private static final long FIRMWARE_SAVE_INTERVAL_NANOS = 60_000_000_000L;
    private static final int MAX_AUDIO_CHUNKS = 8;
    private static final int MAX_SERIAL_CHUNKS = 16;
    private static final int MAX_FRAME_BYTES = 1024 * 1024;

    private final VmRuntimeManager manager;
    private final long maximumInstructionsPerSlice;
    private final long startedAtNanos = System.nanoTime();
    private final ScheduledExecutorService executor;
    private final ExecutorService ioExecutor;
    private final ExecutorService persistenceExecutor;
    private final ExecutorService framebufferExecutor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean ioSamplePending = new AtomicBoolean();
    private final AtomicBoolean diagnosticsPending = new AtomicBoolean();
    private final AtomicBoolean firmwareSavePending = new AtomicBoolean();
    private final Map<UUID, IoMailbox> mailboxes = new ConcurrentHashMap<>();
    private volatile long nextAudioSampleNanos;
    private volatile long nextSerialSampleNanos;
    private volatile long nextFramebufferSampleNanos;
    private volatile long nextFirmwareSaveNanos;
    private volatile long nextDiagnosticNanos;
    private final Map<UUID, Long> lastRetiredInstructions = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastDiagnosticSampleNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastBoardStepNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastExecutionNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastBoardStepBatches = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastNativeRuns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastNativeRetired = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastNativeFallbacks = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> lastNativeFallbackReasonCounts = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> lastNativeFallbackInterpreterNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> lastNativeFallbackInterpreterSamples = new ConcurrentHashMap<>();
    private final Map<UUID, FrameTimingSnapshot> lastFrameTimingSnapshots = new ConcurrentHashMap<>();
    private Map<String, Long> lastLockTimingNanos;
    private Map<String, Long> lastLockTimingSamples;
    private final AtomicLong windowSliceNanos = new AtomicLong();
    private final AtomicLong windowManagerTickNanos = new AtomicLong();
    private final AtomicLong windowGuestIoNanos = new AtomicLong();
    private final AtomicLong windowGuestIoSampleTasks = new AtomicLong();
    private final AtomicLong windowIoQueueWaitNanos = new AtomicLong();
    private final AtomicLong windowIoQueueWaitSamples = new AtomicLong();
    private final AtomicLong windowGuestListNanos = new AtomicLong();
    private final AtomicLong windowGuestListSamples = new AtomicLong();
    private final AtomicLong windowSerialManagerWaitNanos = new AtomicLong();
    private final AtomicLong windowSerialVmMonitorWaitNanos = new AtomicLong();
    private final AtomicLong windowSerialReadNanos = new AtomicLong();
    private final AtomicLong windowSerialSamples = new AtomicLong();
    private final AtomicLong windowAudioPollNanos = new AtomicLong();
    private final AtomicLong windowAudioPollSamples = new AtomicLong();
    private final AtomicLong windowAudioDrainNanos = new AtomicLong();
    private final AtomicLong windowAudioDrainSamples = new AtomicLong();
    private final AtomicLong windowFramebufferCaptureNanos = new AtomicLong();
    private final AtomicLong windowFramebufferCaptureSamples = new AtomicLong();
    private final AtomicLong windowMailboxCleanupNanos = new AtomicLong();
    private final AtomicLong windowMailboxCleanupSamples = new AtomicLong();
    private final AtomicLong windowSliceGapNanos = new AtomicLong();
    private final AtomicLong windowSliceGapSamples = new AtomicLong();
    private final AtomicLong windowSliceCount = new AtomicLong();
    private final AtomicLong windowBudgetWaitNanos = new AtomicLong();
    private final AtomicLong windowBudgetWaitSamples = new AtomicLong();
    private volatile long lastSliceEndNanos;
    private long previousSchedulerTicks;
    private long previousSchedulerNanos;
    private long previousSchedulerExecutorNanos;
    private long previousGcCollectionMillis = gcCollectionMillis();

    public VmExecutionWorker(VmRuntimeManager manager, VmResourceLimits limits) {
        this.manager = Objects.requireNonNull(manager, "manager");
        Objects.requireNonNull(limits, "limits");
        // Bound one worker turn for responsive I/O and diagnostics, not guest throughput.
        maximumInstructionsPerSlice = MAX_INSTRUCTIONS_PER_SLICE;
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "MineRISCraft-VM-CPU");
            thread.setDaemon(true);
            return thread;
        };
        executor = Executors.newSingleThreadScheduledExecutor(factory);
        ioExecutor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "MineRISCraft-VM-IO");
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            return thread;
        });
        persistenceExecutor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "MineRISCraft-UEFI-Persistence");
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            return thread;
        });
        ThreadFactory framebufferFactory = task -> {
            Thread thread = new Thread(task, "MineRISCraft-Framebuffer");
            thread.setDaemon(true);
            thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            return thread;
        };
        framebufferExecutor = Executors.newSingleThreadExecutor(framebufferFactory);
        MineRISCraft.LOGGER.info(
                "MineRISCraft VM diagnostics environment: os={} {}, arch={}, java={} {}, processors={}, " +
                        "maxHeapMiB={}, totalMemoryMiB={}, maxInstructionsPerSlice={}, accountingIntervalMs={}, " +
                        "diagnosticIntervalMs={}",
                System.getProperty("os.name", "unknown"), System.getProperty("os.version", "unknown"),
                System.getProperty("os.arch", "unknown"), System.getProperty("java.version", "unknown"),
                System.getProperty("java.vm.name", "unknown"), Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory() / 1_048_576L,
                Runtime.getRuntime().totalMemory() / 1_048_576L,
                maximumInstructionsPerSlice, ACCOUNTING_INTERVAL_NANOS / 1_000_000L,
                DIAGNOSTIC_INTERVAL_NANOS / 1_000_000L);
        executor.scheduleWithFixedDelay(this::runSlice, 0L, 1L, TimeUnit.NANOSECONDS);
    }

    private void runSlice() {
        if (closed.get()) {
            return;
        }
        if (manager.activeCount() == 0) {
            LockSupport.parkNanos(IDLE_POLL_DELAY_NANOS);
            return;
        }
        long sliceStarted = System.nanoTime();
        long previousEnd = lastSliceEndNanos;
        if (previousEnd > 0L && sliceStarted >= previousEnd) {
            windowSliceGapNanos.addAndGet(sliceStarted - previousEnd);
            windowSliceGapSamples.incrementAndGet();
        }
        long interval = Math.max(0L, (sliceStarted - startedAtNanos) / ACCOUNTING_INTERVAL_NANOS);
        try {
            long tickStarted = System.nanoTime();
            manager.tick(interval, maximumInstructionsPerSlice);
            windowManagerTickNanos.addAndGet(Math.max(0L, System.nanoTime() - tickStarted));

            scheduleGuestIoSample();

            long now = System.nanoTime();
            if (now >= nextFirmwareSaveNanos) {
                nextFirmwareSaveNanos = now + FIRMWARE_SAVE_INTERVAL_NANOS;
                scheduleFirmwarePersistence();
            }
            if (now >= nextDiagnosticNanos) {
                nextDiagnosticNanos = now + DIAGNOSTIC_INTERVAL_NANOS;
                scheduleDiagnostics(now);
            }
        } catch (RuntimeException exception) {
            MineRISCraft.LOGGER.error("MineRISCraft background VM execution slice failed.", exception);
        } finally {
            long ended = System.nanoTime();
            windowSliceNanos.addAndGet(Math.max(0L, ended - sliceStarted));
            windowSliceCount.incrementAndGet();
            lastSliceEndNanos = ended;
        }
        waitForNextInstructionInterval(interval);
    }

    static boolean isGuestIoSampleDue(long now, long nextSerialSample,
                                      long nextAudioSample, long nextFramebufferSample) {
        return now >= nextSerialSample || now >= nextAudioSample
                || now >= nextFramebufferSample;
    }

    private void scheduleGuestIoSample() {
        if (closed.get()) return;
        long now = System.nanoTime();
        // runSlice() can execute many times between the 10/50/100 ms I/O
        // sampling boundaries. Do not enqueue empty I/O tasks for those slices.
        if (!isGuestIoSampleDue(now, nextSerialSampleNanos,
                nextAudioSampleNanos, nextFramebufferSampleNanos)) return;
        if (!ioSamplePending.compareAndSet(false, true)) return;
        long queuedAt = startIoTiming();
        try {
            ioExecutor.execute(() -> {
                recordIoTiming(windowIoQueueWaitNanos, windowIoQueueWaitSamples, queuedAt);
                if (VERBOSE_DIAGNOSTICS) windowGuestIoSampleTasks.incrementAndGet();
                long started = System.nanoTime();
                try {
                    sampleGuestIo(System.nanoTime());
                } catch (RuntimeException exception) {
                    if (!closed.get()) MineRISCraft.LOGGER.error("MineRISCraft guest-I/O sampling failed.", exception);
                } finally {
                    windowGuestIoNanos.addAndGet(Math.max(0L, System.nanoTime() - started));
                    ioSamplePending.set(false);
                }
            });
        } catch (RejectedExecutionException exception) {
            ioSamplePending.set(false);
            if (!closed.get()) MineRISCraft.LOGGER.warn("Could not queue MineRISCraft guest-I/O sampling.");
        }
    }

    private void scheduleDiagnostics(long now) {
        if (closed.get() || !diagnosticsPending.compareAndSet(false, true)) return;
        try {
            ioExecutor.execute(() -> {
                try {
                    logGuestProgress(now);
                } catch (RuntimeException exception) {
                    if (!closed.get()) MineRISCraft.LOGGER.error("MineRISCraft VM diagnostics failed.", exception);
                } finally {
                    diagnosticsPending.set(false);
                }
            });
        } catch (RejectedExecutionException exception) {
            diagnosticsPending.set(false);
            if (!closed.get()) MineRISCraft.LOGGER.warn("Could not queue MineRISCraft VM diagnostics.");
        }
    }

    private void scheduleFirmwarePersistence() {
        if (closed.get() || !firmwareSavePending.compareAndSet(false, true)) return;
        try {
            persistenceExecutor.execute(() -> {
                try {
                    manager.persistFirmwareVariables();
                } catch (IOException exception) {
                    MineRISCraft.LOGGER.error("Could not checkpoint MineRISCraft UEFI variables.", exception);
                } catch (RuntimeException exception) {
                    if (!closed.get()) MineRISCraft.LOGGER.error("UEFI variable checkpoint task failed.", exception);
                } finally {
                    firmwareSavePending.set(false);
                }
            });
        } catch (RejectedExecutionException exception) {
            firmwareSavePending.set(false);
            if (!closed.get()) MineRISCraft.LOGGER.warn("Could not queue MineRISCraft UEFI variable checkpoint.");
        }
    }

    /**
     * Runs slices back-to-back while the current 50 ms instruction budget has
     * capacity. Once exhausted, park until the next accounting boundary rather
     * than polling the scheduler or imposing a fixed delay after every slice.
     */
    private void waitForNextInstructionInterval(long interval) {
        if (closed.get() || manager.remainingInstructionBudget() > 0L) {
            return;
        }
        long nextInterval = startedAtNanos + (interval + 1L) * ACCOUNTING_INTERVAL_NANOS;
        long waitStarted = System.nanoTime();
        while (!closed.get() && manager.remainingInstructionBudget() <= 0L) {
            long remaining = nextInterval - System.nanoTime();
            if (remaining <= 0L || Thread.currentThread().isInterrupted()) {
                break;
            }
            LockSupport.parkNanos(remaining);
        }
        long waited = Math.max(0L, System.nanoTime() - waitStarted);
        if (waited > 0L) {
            windowBudgetWaitNanos.addAndGet(waited);
            windowBudgetWaitSamples.incrementAndGet();
        }
    }

    static double calculateMips(long instructions, long elapsedNanos) {
        if (instructions <= 0L || elapsedNanos <= 0L) return 0.0;
        return instructions * 1_000.0 / elapsedNanos;
    }

    private void logGuestProgress(long now) {
        Map<String, Long> lockTimingNanosNow = NativeDbtLockDiagnostics.totalNanosSnapshot();
        Map<String, Long> lockTimingSamplesNow = NativeDbtLockDiagnostics.samplesSnapshot();
        Map<String, Long> lockTimingNanosDelta = counterDeltas(lockTimingNanosNow, lastLockTimingNanos);
        Map<String, Long> lockTimingSamplesDelta = counterDeltas(lockTimingSamplesNow, lastLockTimingSamples);
        lastLockTimingNanos = new TreeMap<>(lockTimingNanosNow);
        lastLockTimingSamples = new TreeMap<>(lockTimingSamplesNow);
        long slices = windowSliceCount.getAndSet(0L);
        long sliceNanos = windowSliceNanos.getAndSet(0L);
        long tickNanos = windowManagerTickNanos.getAndSet(0L);
        long ioNanos = windowGuestIoNanos.getAndSet(0L);
        long ioSampleTasks = VERBOSE_DIAGNOSTICS
                ? windowGuestIoSampleTasks.getAndSet(0L) : 0L;
        long ioQueueWaitNanos = takeVerboseTiming(windowIoQueueWaitNanos);
        long ioQueueWaitSamples = takeVerboseTiming(windowIoQueueWaitSamples);
        long guestListNanos = takeVerboseTiming(windowGuestListNanos);
        long guestListSamples = takeVerboseTiming(windowGuestListSamples);
        long serialManagerWaitNanos = takeVerboseTiming(windowSerialManagerWaitNanos);
        long serialVmMonitorWaitNanos = takeVerboseTiming(windowSerialVmMonitorWaitNanos);
        long serialReadNanos = takeVerboseTiming(windowSerialReadNanos);
        long serialSamples = takeVerboseTiming(windowSerialSamples);
        long audioPollNanos = takeVerboseTiming(windowAudioPollNanos);
        long audioPollSamples = takeVerboseTiming(windowAudioPollSamples);
        long audioDrainNanos = takeVerboseTiming(windowAudioDrainNanos);
        long audioDrainSamples = takeVerboseTiming(windowAudioDrainSamples);
        long framebufferCaptureNanos = takeVerboseTiming(windowFramebufferCaptureNanos);
        long framebufferCaptureSamples = takeVerboseTiming(windowFramebufferCaptureSamples);
        long mailboxCleanupNanos = takeVerboseTiming(windowMailboxCleanupNanos);
        long mailboxCleanupSamples = takeVerboseTiming(windowMailboxCleanupSamples);
        long gapSamples = windowSliceGapSamples.getAndSet(0L);
        long gapNanos = windowSliceGapNanos.getAndSet(0L);
        long budgetWaitSamples = windowBudgetWaitSamples.getAndSet(0L);
        long budgetWaitNanos = windowBudgetWaitNanos.getAndSet(0L);
        long budgetWaitAvgUs = budgetWaitSamples == 0 ? 0
                : budgetWaitNanos / budgetWaitSamples / 1_000L;
        long gcNow = gcCollectionMillis();
        long gcCollectionMillis = Math.max(0L, gcNow - previousGcCollectionMillis);
        previousGcCollectionMillis = gcNow;

        VmExecutionScheduler.Metrics scheduler = manager.executionSchedulerMetrics();
        long schedulerTicks = Math.max(0L, scheduler.ticks() - previousSchedulerTicks);
        long schedulerNanos = Math.max(0L, scheduler.totalTickNanos() - previousSchedulerNanos);
        long executorNanos = Math.max(0L,
                scheduler.totalExecutorNanos() - previousSchedulerExecutorNanos);
        previousSchedulerTicks = scheduler.ticks();
        previousSchedulerNanos = scheduler.totalTickNanos();
        previousSchedulerExecutorNanos = scheduler.totalExecutorNanos();
        long schedulerOverheadNanos = Math.max(0L, schedulerNanos - executorNanos);
        long sliceAvgUs = slices == 0 ? 0 : sliceNanos / slices / 1_000L;
        long managerTickAvgUs = slices == 0 ? 0 : tickNanos / slices / 1_000L;
        long guestIoAvgUs = slices == 0 ? 0 : ioNanos / slices / 1_000L;
        long sliceGapAvgUs = gapSamples == 0 ? 0 : gapNanos / gapSamples / 1_000L;
        long schedulerAvgUs = schedulerTicks == 0 ? 0
                : schedulerOverheadNanos / schedulerTicks / 1_000L;
        if (VERBOSE_DIAGNOSTICS) {
            MineRISCraft.LOGGER.info(
                    "MineRISCraft guest-I/O scheduling: slices={}, sampleTasks={}, windowGuestIoMs={}",
                    slices, ioSampleTasks, ioNanos / 1.0e6);
            MineRISCraft.LOGGER.info(
                    "MineRISCraft guest-I/O timing: queueWaitMs={}, queueWaitSamples={}, guestListMs={}, guestListSamples={}, "
                            + "serialCalls={}, serialManagerWaitMs={}, serialVmMonitorWaitMs={}, serialReadMs={}, "
                            + "audioPollCalls={}, audioPollMs={}, audioDrainCalls={}, audioDrainMs={}, "
                            + "framebufferCaptures={}, framebufferCaptureMs={}, mailboxCleanupCalls={}, mailboxCleanupMs={}",
                    ioQueueWaitNanos / 1.0e6, ioQueueWaitSamples,
                    guestListNanos / 1.0e6, guestListSamples,
                    serialSamples, serialManagerWaitNanos / 1.0e6,
                    serialVmMonitorWaitNanos / 1.0e6, serialReadNanos / 1.0e6,
                    audioPollSamples, audioPollNanos / 1.0e6,
                    audioDrainSamples, audioDrainNanos / 1.0e6,
                    framebufferCaptureSamples, framebufferCaptureNanos / 1.0e6,
                    mailboxCleanupSamples, mailboxCleanupNanos / 1.0e6);
        }

        for (VmRuntimeManager.GuestHandle handle : manager.listHandles()) {
            manager.getGuestInfo(handle.id()).ifPresent(info -> {
                long previous = lastRetiredInstructions.getOrDefault(handle.id(), info.instructionsRetired());
                long delta = Math.max(0L, info.instructionsRetired() - previous);
                lastRetiredInstructions.put(handle.id(), info.instructionsRetired());
                long previousSampleNanos = lastDiagnosticSampleNanos.getOrDefault(handle.id(), now);
                long sampleElapsedNanos = Math.max(0L, now - previousSampleNanos);
                lastDiagnosticSampleNanos.put(handle.id(), now);
                double measuredMips = calculateMips(delta, sampleElapsedNanos);

                SednaVm.ExecutionSnapshot snapshot = manager.getExecutionSnapshot(handle.id()).orElse(null);
                long[] registers = snapshot == null ? new long[32] : snapshot.generalRegisters();
                byte[] instructionBytes = snapshot == null ? new byte[0] : snapshot.instructionBytes();
                String fetchStatus = snapshot == null ? "unavailable" : snapshot.fetchStatus();

                long boardStepTotalNanos = info.executionMetrics().boardStepNanos();
                long previousBoardStepNanos = lastBoardStepNanos.getOrDefault(handle.id(), boardStepTotalNanos);
                long previousExecutionNanos = lastExecutionNanos.getOrDefault(
                        handle.id(), info.executionMetrics().totalNanos());
                long boardStepDeltaNanos = Math.max(0L, boardStepTotalNanos - previousBoardStepNanos);
                long executionDeltaNanos = Math.max(0L,
                        info.executionMetrics().totalNanos() - previousExecutionNanos);
                long batchDelta = Math.max(0L, info.executionMetrics().batches()
                        - lastBoardStepBatches.getOrDefault(handle.id(), info.executionMetrics().batches()));
                lastBoardStepNanos.put(handle.id(), boardStepTotalNanos);
                lastExecutionNanos.put(handle.id(), info.executionMetrics().totalNanos());
                lastBoardStepBatches.put(handle.id(), info.executionMetrics().batches());
                long boardStepAvgUs = batchDelta == 0 ? 0
                        : boardStepDeltaNanos / batchDelta / 1_000L;
                long boardStepPerSliceAvgUs = slices == 0 ? 0
                        : boardStepDeltaNanos / slices / 1_000L;
                double batchesPerSlice = slices == 0 ? 0.0 : (double) batchDelta / (double) slices;
                double executionMips = calculateMips(delta, boardStepDeltaNanos);
                long batchOverheadDeltaNanos = Math.max(0L, executionDeltaNanos - boardStepDeltaNanos);
                long batchOverheadAvgUs = batchDelta == 0 ? 0
                        : batchOverheadDeltaNanos / batchDelta / 1_000L;

                IoMailbox mailbox = mailboxes.get(handle.id());
                String serialTail = mailbox == null ? "" : mailbox.serialTail.toString();
                long frameSnapshotAvgUs = mailbox == null ? 0 : mailbox.averageSnapshotMicros();
                long frameEncodeAvgUs = mailbox == null ? 0 : mailbox.averageEncodeMicros();
                long frameEncodeMaxMs = mailbox == null ? 0 : mailbox.maxEncodeNanos.get() / 1_000_000L;
                long frameQueueWaitAvgUs = mailbox == null ? 0 : mailbox.averageQueueWaitMicros();
                long frameQueueWaitMaxMs = mailbox == null ? 0 : mailbox.maxQueueWaitNanos.get() / 1_000_000L;
                long frameQueueWaitSamples = mailbox == null ? 0 : mailbox.queueWaitSamples.get();
                FrameTimingSnapshot frameTimingNow = mailbox == null ? FrameTimingSnapshot.ZERO
                        : new FrameTimingSnapshot(mailbox.frameSnapshotNanos.get(), mailbox.frameSnapshotSamples.get(),
                        mailbox.frameEncodeNanos.get(), mailbox.frameEncodeSamples.get(),
                        mailbox.frameQueueWaitNanos.get(), mailbox.queueWaitSamples.get());
                FrameTimingSnapshot frameTimingBefore = lastFrameTimingSnapshots.put(handle.id(), frameTimingNow);
                if (frameTimingBefore == null) frameTimingBefore = frameTimingNow;
                long frameSnapshotNanosDelta = delta(frameTimingNow.snapshotNanos(), frameTimingBefore.snapshotNanos());
                long frameSnapshotSamplesDelta = delta(frameTimingNow.snapshotSamples(), frameTimingBefore.snapshotSamples());
                long frameEncodeNanosDelta = delta(frameTimingNow.encodeNanos(), frameTimingBefore.encodeNanos());
                long frameEncodeSamplesDelta = delta(frameTimingNow.encodeSamples(), frameTimingBefore.encodeSamples());
                long frameQueueWaitNanosDelta = delta(frameTimingNow.queueWaitNanos(), frameTimingBefore.queueWaitNanos());
                long frameQueueWaitSamplesDelta = delta(frameTimingNow.queueWaitSamples(), frameTimingBefore.queueWaitSamples());
                long frameSnapshotWindowAvgUs = frameSnapshotSamplesDelta == 0 ? 0
                        : frameSnapshotNanosDelta / frameSnapshotSamplesDelta / 1_000L;
                long frameEncodeWindowAvgUs = frameEncodeSamplesDelta == 0 ? 0
                        : frameEncodeNanosDelta / frameEncodeSamplesDelta / 1_000L;
                long frameQueueWaitWindowAvgUs = frameQueueWaitSamplesDelta == 0 ? 0
                        : frameQueueWaitNanosDelta / frameQueueWaitSamplesDelta / 1_000L;
                long frameEncoded = mailbox == null ? 0 : mailbox.encodedFrames.get();
                long frameCoalesced = mailbox == null ? 0 : mailbox.coalescedFrames.get();
                FirmwareFlashDevice.AccessSnapshot codeFlash = snapshot == null ? null : snapshot.codeFlashAccess();
                FirmwareFlashDevice.AccessSnapshot varsFlash = snapshot == null ? null : snapshot.variablesFlashAccess();
                NativeR5Cpu.NativeExecutionMetrics nativeMetrics = info.nativeExecutionMetrics();
                long nativeRunDelta = Math.max(0L, nativeMetrics.nativeRunCount()
                        - lastNativeRuns.getOrDefault(handle.id(), nativeMetrics.nativeRunCount()));
                long nativeRetiredDelta = Math.max(0L, nativeMetrics.nativeInstructionsRetired()
                        - lastNativeRetired.getOrDefault(handle.id(), nativeMetrics.nativeInstructionsRetired()));
                long nativeFallbackDelta = Math.max(0L, nativeMetrics.interpreterFallbackCount()
                        - lastNativeFallbacks.getOrDefault(handle.id(), nativeMetrics.interpreterFallbackCount()));
                Map<String, Long> fallbackReasonCountsNow = nativeMetrics.fallbackReasonCountsByReason();
                Map<String, Long> fallbackReasonCountsBefore = lastNativeFallbackReasonCounts.put(
                        handle.id(), new TreeMap<>(fallbackReasonCountsNow));
                Map<String, Long> fallbackReasonDelta = counterDeltas(fallbackReasonCountsNow, fallbackReasonCountsBefore);
                Map<String, Long> fallbackInterpreterNanosNow = nativeMetrics.fallbackInterpreterNanosByReason();
                Map<String, Long> fallbackInterpreterNanosBefore = lastNativeFallbackInterpreterNanos.put(
                        handle.id(), new TreeMap<>(fallbackInterpreterNanosNow));
                Map<String, Long> fallbackInterpreterNanosDelta = counterDeltas(
                        fallbackInterpreterNanosNow, fallbackInterpreterNanosBefore);
                Map<String, Long> fallbackInterpreterSamplesNow = nativeMetrics.fallbackInterpreterSamplesByReason();
                Map<String, Long> fallbackInterpreterSamplesBefore = lastNativeFallbackInterpreterSamples.put(
                        handle.id(), new TreeMap<>(fallbackInterpreterSamplesNow));
                Map<String, Long> fallbackInterpreterSamplesDelta = counterDeltas(
                        fallbackInterpreterSamplesNow, fallbackInterpreterSamplesBefore);
                long fallbackInterpreterNanosDeltaTotal = sumCounters(fallbackInterpreterNanosDelta);
                long fallbackInterpreterSamplesDeltaTotal = sumCounters(fallbackInterpreterSamplesDelta);
                double fallbackInterpreterAvgUs = fallbackInterpreterSamplesDeltaTotal == 0 ? 0.0
                        : (double) fallbackInterpreterNanosDeltaTotal / (double) fallbackInterpreterSamplesDeltaTotal / 1_000.0;
                long nativeHookNanosDelta = lockTimingNanosDelta.getOrDefault(
                        "native-rv64-dbt.tryStepNative.hook-duration", 0L);
                long nativeRunJniNanosDelta = lockTimingNanosDelta.getOrDefault(
                        "native-rv64-dbt.run-jni-duration", 0L);
                double nativeHookNonRunMsDelta = Math.max(0L,
                        nativeHookNanosDelta - nativeRunJniNanosDelta) / 1.0e6;
                lastNativeRuns.put(handle.id(), nativeMetrics.nativeRunCount());
                lastNativeRetired.put(handle.id(), nativeMetrics.nativeInstructionsRetired());
                lastNativeFallbacks.put(handle.id(), nativeMetrics.interpreterFallbackCount());

                if (VERBOSE_DIAGNOSTICS) {
                    MineRISCraft.LOGGER.info(
                        "MineRISCraft VM progress: guest={}, pc=0x{}, retired={}, delta={}, " +
                                "mips={}, execMips={}, sampleMs={}, sampleStartNanos={}, sampleEndNanos={}, batches={}, execMs={}, lastBatch={}/{}ns, maxBatchMs={}, " +
                                "lastPc=0x{}->0x{}, halted={}, fetch={}, inst={}, disasm={}, " +
                                "priv={}, satp=0x{}, pa={}, translation={}, leaf={}, mapped={}@[0x{},0x{}], " +
                                "ra=0x{}, sp=0x{}, a0=0x{}, a1=0x{}, a2=0x{}, " +
                                "codeFlash={}, varsFlash={}, serialTail={}, " +
                                "frameSnapshotAvgUs={}, frameEncodeAvgUs={}, frameEncodeMaxMs={}, " +
                                "frameQueueWaitAvgUs={}, frameQueueWaitMaxMs={}, frameQueueWaitSamples={}, " +
                                "frameEncoded={}, frameCoalesced={}, " +
                                "frameSnapshotWindowMs={}, frameSnapshotSamplesWindow={}, frameSnapshotWindowAvgUs={}, " +
                                "frameEncodeWindowMs={}, frameEncodeSamplesWindow={}, frameEncodeWindowAvgUs={}, " +
                                "frameQueueWaitWindowMs={}, frameQueueWaitSamplesWindow={}, frameQueueWaitWindowAvgUs={}, " +
                                "boardStepAvgUs={}, batchOverheadAvgUs={}, " +
                                "schedulerAvgUs={}, managerTickAvgUs={}, guestIoAvgUs={}, sliceAvgUs={}, " +
                                "sliceGapAvgUs={}, budgetWaitAvgUs={}, budgetWaits={}, " +
                                "windowSliceTotalMs={}, windowManagerTickTotalMs={}, windowGuestIoTotalMs={}, " +
                                "windowSliceGapTotalMs={}, windowBudgetWaitTotalMs={}, schedulerTicksDelta={}, " +
                                "schedulerTotalMs={}, schedulerExecutorMs={}, schedulerOverheadMs={}, " +
                                "boardStepDeltaMs={}, executionDeltaMs={}, batchOverheadTotalMs={}, batchDelta={}, " +
                                "boardStepPerSliceAvgUs={}, batchesPerSlice={}, sliceCountWindow={}, " +
                                "nativeRunDelta={}, nativeRetiredDelta={}, nativeFallbackDelta={}, " +
                                "nativeOptIn={}, nativeEngine={}, nativeHooks={}, nativeRuns={}, " +
                                "nativeRetired={}, nativeFallbacks={}, nativeFallbackRate={}, nativeFallbackReasonCounts={}, " +
                                "nativeFallbackReasonDelta={}, nativeFallbackInterpreterMsDelta={}, nativeFallbackInterpreterMsTotal={}, " +
                                "nativeFallbackInterpreterSamplesDelta={}, nativeFallbackInterpreterSamplesTotal={}, nativeFallbackInterpreterAvgUs={}, " +
                                "nativeDbtTimingMsDelta={}, nativeDbtTimingSamplesDelta={}, nativeHookNonRunMsDelta={}, " +
                                "externalRamWrites={}, externalRamWriteBytes={}, " +
                                "nativeCachedBlocks={}, nativeLastExit={}, nativeLastFallbackReason={}, " +
                                "nativeLastFaultPc=0x{}, nativeLastFaultValue=0x{}, nativeLastFaultInstruction=0x{}, nativeLastFaultCause={}, " +
                                "instructionBudgetMax={}, instructionBudgetRemaining={}, " +
                                "gcCollectionMs={}, slices={}",
                        handle.id(), Long.toUnsignedString(info.programCounter(), 16),
                        info.instructionsRetired(), delta, measuredMips, executionMips,
                        sampleElapsedNanos / 1_000_000.0, previousSampleNanos, now,
                        info.executionMetrics().batches(),
                        info.executionMetrics().totalNanos() / 1_000_000.0,
                        info.executionMetrics().lastBatchRetired(),
                        info.executionMetrics().lastBatchNanos(),
                        info.executionMetrics().maxBatchNanos() / 1_000_000.0,
                        Long.toUnsignedString(info.executionMetrics().lastBatchStartPc(), 16),
                        Long.toUnsignedString(info.executionMetrics().lastBatchEndPc(), 16),
                        info.halted(), fetchStatus, toHex(instructionBytes),
                        snapshot == null ? "unavailable" : snapshot.instructionText(),
                        snapshot == null ? -1L : snapshot.privilege(),
                        snapshot == null ? "unavailable" : Long.toUnsignedString(snapshot.satp(), 16),
                        snapshot == null || !snapshot.physicalAddressValid()
                                ? "unavailable" : "0x" + Long.toUnsignedString(snapshot.physicalProgramCounter(), 16),
                        snapshot == null ? "unavailable" : snapshot.translationStatus(),
                        snapshot == null ? -1 : snapshot.pageTableLeafLevel(),
                        snapshot == null ? "unavailable" : snapshot.mappedDevice(),
                        snapshot == null ? "0" : Long.toUnsignedString(snapshot.mappedRangeStart(), 16),
                        snapshot == null ? "0" : Long.toUnsignedString(snapshot.mappedRangeEnd(), 16),
                        hexRegister(registers, 1), hexRegister(registers, 2),
                        hexRegister(registers, 10), hexRegister(registers, 11),
                        hexRegister(registers, 12),
                        formatFlashAccess(codeFlash), formatFlashAccess(varsFlash),
                        sanitizeSerialTail(serialTail), frameSnapshotAvgUs, frameEncodeAvgUs,
                        frameEncodeMaxMs, frameQueueWaitAvgUs, frameQueueWaitMaxMs, frameQueueWaitSamples,
                        frameEncoded, frameCoalesced,
                        frameSnapshotNanosDelta / 1_000_000.0, frameSnapshotSamplesDelta, frameSnapshotWindowAvgUs,
                        frameEncodeNanosDelta / 1_000_000.0, frameEncodeSamplesDelta, frameEncodeWindowAvgUs,
                        frameQueueWaitNanosDelta / 1_000_000.0, frameQueueWaitSamplesDelta, frameQueueWaitWindowAvgUs,
                        boardStepAvgUs, batchOverheadAvgUs, schedulerAvgUs, managerTickAvgUs,
                        guestIoAvgUs, sliceAvgUs, sliceGapAvgUs, budgetWaitAvgUs, budgetWaitSamples,
                        sliceNanos / 1_000_000.0, tickNanos / 1_000_000.0, ioNanos / 1_000_000.0,
                        gapNanos / 1_000_000.0, budgetWaitNanos / 1_000_000.0, schedulerTicks,
                        schedulerNanos / 1_000_000.0, executorNanos / 1_000_000.0,
                        schedulerOverheadNanos / 1_000_000.0, boardStepDeltaNanos / 1_000_000.0,
                        executionDeltaNanos / 1_000_000.0, batchOverheadDeltaNanos / 1_000_000.0,
                        batchDelta, boardStepPerSliceAvgUs, batchesPerSlice, slices,
                        nativeRunDelta, nativeRetiredDelta, nativeFallbackDelta,
                        nativeMetrics.optInEnabled(), nativeMetrics.engineAvailable(),
                        nativeMetrics.nativeHookCount(), nativeMetrics.nativeRunCount(),
                        nativeMetrics.nativeInstructionsRetired(), nativeMetrics.interpreterFallbackCount(),
                        nativeMetrics.fallbackRate(), nativeMetrics.fallbackReasonCounts(),
                        fallbackReasonDelta, formatNanosAsMillis(fallbackInterpreterNanosDelta),
                        formatNanosAsMillis(fallbackInterpreterNanosNow),
                        fallbackInterpreterSamplesDelta, fallbackInterpreterSamplesNow,
                        fallbackInterpreterAvgUs,
                        formatNanosAsMillis(lockTimingNanosDelta), lockTimingSamplesDelta, nativeHookNonRunMsDelta,
                        nativeMetrics.externalRamWriteCount(),
                        nativeMetrics.externalRamWriteBytes(), nativeMetrics.cachedBlockCount(),
                        nativeMetrics.lastExitReason(), nativeMetrics.lastFallbackReason(),
                        Long.toUnsignedString(nativeMetrics.lastFaultPc(), 16),
                        Long.toUnsignedString(nativeMetrics.lastFaultValue(), 16),
                        Integer.toUnsignedString(nativeMetrics.lastFaultInstruction(), 16),
                        nativeMetrics.lastFaultCause(),
                        manager.maxInstructionsPerInterval(), manager.remainingInstructionBudget(),
                        gcCollectionMillis, slices);
                } else {
                    MineRISCraft.LOGGER.info(
                            "MineRISCraft VM progress: guest={}, pc=0x{}, retired={}, delta={}, "
                                    + "mips={}, execMips={}, sampleMs={}, batches={}, execMs={}, "
                                    + "nativeEngine={}, nativeRunsDelta={}, nativeRetiredDelta={}, "
                                    + "nativeFallbackDelta={}, nativeLastExit={}, nativeLastFallbackReason={}, "
                                    + "instructionBudgetRemaining={}, gcCollectionMs={}, slices={}",
                            handle.id(), Long.toUnsignedString(info.programCounter(), 16),
                            info.instructionsRetired(), delta, measuredMips, executionMips,
                            sampleElapsedNanos / 1_000_000.0, info.executionMetrics().batches(),
                            info.executionMetrics().totalNanos() / 1_000_000.0,
                            nativeMetrics.engineAvailable(), nativeRunDelta, nativeRetiredDelta,
                            nativeFallbackDelta, nativeMetrics.lastExitReason(),
                            nativeMetrics.lastFallbackReason(), manager.remainingInstructionBudget(),
                            gcCollectionMillis, slices);
                }
            });
        }
        lastRetiredInstructions.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastDiagnosticSampleNanos.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastBoardStepNanos.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastExecutionNanos.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastBoardStepBatches.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeRuns.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeRetired.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeFallbacks.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeFallbackReasonCounts.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeFallbackInterpreterNanos.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastNativeFallbackInterpreterSamples.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        lastFrameTimingSnapshots.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
    }

    private static long delta(long current, long previous) {
        return Math.max(0L, current - previous);
    }

    private static Map<String, Long> counterDeltas(Map<String, Long> current, Map<String, Long> previous) {
        Map<String, Long> deltas = new TreeMap<>();
        if (previous == null) return deltas;
        current.forEach((name, value) -> {
            long delta = value - previous.getOrDefault(name, 0L);
            if (delta > 0L) deltas.put(name, delta);
        });
        return deltas;
    }

    private static long sumCounters(Map<String, Long> counters) {
        long total = 0L;
        for (long value : counters.values()) total = Math.addExact(total, value);
        return total;
    }

    private static Map<String, Double> formatNanosAsMillis(Map<String, Long> nanosByName) {
        Map<String, Double> millis = new TreeMap<>();
        nanosByName.forEach((name, nanos) -> millis.put(name, nanos / 1.0e6));
        return millis;
    }

    private static long gcCollectionMillis() {
        long total = 0L;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long value = bean.getCollectionTime();
            if (value > 0L) total = Math.addExact(total, value);
        }
        return total;
    }

    private static String formatFlashAccess(FirmwareFlashDevice.AccessSnapshot access) {
        if (access == null) return "absent";
        return "{reads=" + access.reads()
                + ",writeAttempts=" + access.writeAttempts()
                + ",writes=" + access.writes()
                + ",lastRead=0x" + Long.toUnsignedString(access.lastReadOffset(), 16)
                + "/sizeLog2=" + access.lastReadSizeLog2()
                + "/v0x" + Long.toUnsignedString(access.lastReadValue(), 16)
                + ",lastWrite=0x" + Long.toUnsignedString(access.lastWriteOffset(), 16)
                + "/sizeLog2=" + access.lastWriteSizeLog2()
                + "/v0x" + Long.toUnsignedString(access.lastWriteValue(), 16)
                + ",ro=" + access.readOnly()
                + ",status=0x" + Integer.toHexString(access.statusRegister())
                + ",pending=" + access.pendingOperation()
                + ",bufferTarget=0x" + Integer.toHexString(access.bufferTargetOffset())
                + ",bufferWords=" + access.bufferWordsWritten() + "/" + access.bufferWordCount() + "}";
    }

    private static String sanitizeSerialTail(String value) {
        StringBuilder safe = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\n') safe.append("\\n");
            else if (ch == '\r') safe.append("\\r");
            else if (ch == '\t') safe.append("\\t");
            else if (ch >= 32 && ch <= 126) safe.append(ch);
            else safe.append('.');
        }
        return safe.toString();
    }

    private static String hexRegister(long[] registers, int index) {
        return index < registers.length
                ? Long.toUnsignedString(registers[index], 16) : "n/a";
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            if (unsigned < 16) result.append('0');
            result.append(Integer.toHexString(unsigned));
        }
        return result.toString();
    }

    private static long startIoTiming() {
        return VERBOSE_DIAGNOSTICS ? System.nanoTime() : Long.MIN_VALUE;
    }

    private static long takeVerboseTiming(AtomicLong counter) {
        return VERBOSE_DIAGNOSTICS ? counter.getAndSet(0L) : 0L;
    }

    private static void recordIoTiming(AtomicLong totalNanos, AtomicLong samples, long startedAtNanos) {
        if (startedAtNanos != Long.MIN_VALUE) {
            totalNanos.addAndGet(Math.max(0L, System.nanoTime() - startedAtNanos));
            samples.incrementAndGet();
        }
    }

    private void sampleGuestIo(long now) {
        boolean sampleSerial = now >= nextSerialSampleNanos;
        boolean sampleAudio = now >= nextAudioSampleNanos;
        boolean sampleFramebuffer = now >= nextFramebufferSampleNanos;
        if (!sampleSerial && !sampleAudio && !sampleFramebuffer) {
            return;
        }
        if (sampleSerial) nextSerialSampleNanos = now + 50_000_000L;
        if (sampleAudio) nextAudioSampleNanos = now + AUDIO_INTERVAL_NANOS;
        if (sampleFramebuffer) nextFramebufferSampleNanos = now + FRAME_INTERVAL_NANOS;

        long guestListStarted = startIoTiming();
        java.util.List<VmRuntimeManager.GuestHandle> guests = manager.listHandles();
        recordIoTiming(windowGuestListNanos, windowGuestListSamples, guestListStarted);
        for (VmRuntimeManager.GuestHandle guest : guests) {
            IoMailbox mailbox = mailboxes.computeIfAbsent(guest.id(), ignored -> new IoMailbox());
            if (sampleSerial) {
                byte[] serial;
                if (VERBOSE_DIAGNOSTICS) {
                    VmRuntimeManager.TimedSerialOutput timed =
                            manager.readSerialOutputTimed(guest.id(), 256);
                    serial = timed.bytes();
                    windowSerialManagerWaitNanos.addAndGet(timed.managerWaitNanos());
                    windowSerialVmMonitorWaitNanos.addAndGet(timed.vmMonitorWaitNanos());
                    windowSerialReadNanos.addAndGet(timed.readNanos());
                    windowSerialSamples.incrementAndGet();
                } else {
                    serial = manager.readSerialOutput(guest.id(), 256);
                }
                if (serial.length > 0) {
                    offerBounded(mailbox.serial, serial);
                    appendSerialTail(mailbox.serialTail, serial);
                }
            }
            if (sampleAudio) {
                long audioPollStarted = startIoTiming();
                int available = Math.min(manager.queuedAudioBytes(guest.id()), 12_288);
                recordIoTiming(windowAudioPollNanos, windowAudioPollSamples, audioPollStarted);
                available -= available % 4;
                if (available > 0) {
                    long audioDrainStarted = startIoTiming();
                    byte[] pcm = manager.drainAudio(guest.id(), available);
                    recordIoTiming(windowAudioDrainNanos, windowAudioDrainSamples, audioDrainStarted);
                    if (pcm.length > 0) offerBounded(mailbox.audio, pcm);
                }
            }
            if (sampleFramebuffer && !closed.get()) {
                long snapshotStarted = System.nanoTime();
                byte[] pixels = manager.captureFramebuffer(guest.id());
                long snapshotNanos = Math.max(0L, System.nanoTime() - snapshotStarted);
                if (VERBOSE_DIAGNOSTICS) {
                    windowFramebufferCaptureNanos.addAndGet(snapshotNanos);
                    windowFramebufferCaptureSamples.incrementAndGet();
                }
                mailbox.frameSnapshotNanos.addAndGet(snapshotNanos);
                mailbox.frameSnapshotSamples.incrementAndGet();
                if (pixels.length == 640 * 480 * 4) {
                    byte[] replaced = mailbox.pendingFramebufferPixels.getAndSet(pixels);
                    if (replaced != null) mailbox.coalescedFrames.incrementAndGet();
                    scheduleFramebufferEncoding(guest.id(), mailbox);
                }
            }
        }
        long cleanupStarted = startIoTiming();
        mailboxes.keySet().removeIf(id -> manager.getHandle(id).isEmpty());
        recordIoTiming(windowMailboxCleanupNanos, windowMailboxCleanupSamples, cleanupStarted);
    }

    private static void offerBounded(ArrayBlockingQueue<byte[]> queue, byte[] bytes) {
        if (!queue.offer(bytes)) {
            queue.poll();
            queue.offer(bytes);
        }
    }

    private void scheduleFramebufferEncoding(UUID guestId, IoMailbox mailbox) {
        if (closed.get() || !mailbox.framebufferEncoding.compareAndSet(false, true)) return;
        mailbox.frameEncodeQueuedAtNanos.set(System.nanoTime());
        try {
            framebufferExecutor.execute(() -> encodePendingFramebufferFrames(guestId, mailbox));
        } catch (RejectedExecutionException exception) {
            mailbox.framebufferEncoding.set(false);
            mailbox.pendingFramebufferPixels.set(null);
            if (!closed.get()) {
                MineRISCraft.LOGGER.warn("Could not queue MineRISCraft framebuffer encoding for guest {}.", guestId);
            }
        }
    }

    private void encodePendingFramebufferFrames(UUID guestId, IoMailbox mailbox) {
        long queuedAt = mailbox.frameEncodeQueuedAtNanos.getAndSet(0L);
        if (queuedAt != 0L) {
            long queueWait = Math.max(0L, System.nanoTime() - queuedAt);
            mailbox.frameQueueWaitNanos.addAndGet(queueWait);
            mailbox.queueWaitSamples.incrementAndGet();
            mailbox.maxQueueWaitNanos.accumulateAndGet(queueWait, Math::max);
        }
        try {
            while (!closed.get() && mailboxes.get(guestId) == mailbox) {
                byte[] pixels = mailbox.pendingFramebufferPixels.getAndSet(null);
                if (pixels == null) break;
                long started = System.nanoTime();
                byte[] png = encodeThumbnail(pixels);
                long elapsed = Math.max(0L, System.nanoTime() - started);
                mailbox.frameEncodeNanos.addAndGet(elapsed);
                mailbox.frameEncodeSamples.incrementAndGet();
                mailbox.maxEncodeNanos.accumulateAndGet(elapsed, Math::max);
                if (png.length > 0 && png.length <= MAX_FRAME_BYTES
                        && !closed.get() && mailboxes.get(guestId) == mailbox) {
                    mailbox.framebuffer.set(png);
                    mailbox.encodedFrames.incrementAndGet();
                }
            }
        } finally {
            mailbox.framebufferEncoding.set(false);
            if (!closed.get() && mailboxes.get(guestId) == mailbox
                    && mailbox.pendingFramebufferPixels.get() != null) {
                scheduleFramebufferEncoding(guestId, mailbox);
            }
        }
    }

    private static byte[] encodeThumbnail(byte[] pixels) {
        try {
            BufferedImage image = new BufferedImage(320, 240, BufferedImage.TYPE_INT_ARGB);
            int[] thumbnail = new int[320 * 240];
            for (int y = 0; y < 240; y++) {
                for (int x = 0; x < 320; x++) {
                    int offset = ((y * 2) * 640 + x * 2) * 4;
                    int blue = pixels[offset] & 0xff;
                    int green = pixels[offset + 1] & 0xff;
                    int red = pixels[offset + 2] & 0xff;
                    thumbnail[y * 320 + x] = 0xff000000 | red << 16 | green << 8 | blue;
                }
            }
            image.setRGB(0, 0, 320, 240, thumbnail, 0, 320);
            ByteArrayOutputStream output = new ByteArrayOutputStream(32_768);
            ImageIO.write(image, "png", output);
            return output.toByteArray();
        } catch (IOException exception) {
            return new byte[0];
        }
    }

    public int queuedSerialBytes(UUID guestId) {
        IoMailbox mailbox = mailboxes.get(guestId);
        return mailbox == null ? 0 : queuedBytes(mailbox.serial);
    }

    public int queuedAudioBytes(UUID guestId) {
        IoMailbox mailbox = mailboxes.get(guestId);
        return mailbox == null ? 0 : queuedBytes(mailbox.audio);
    }

    private static int queuedBytes(ArrayBlockingQueue<byte[]> queue) {
        int total = 0;
        for (byte[] chunk : queue) {
            total = Math.min(Integer.MAX_VALUE, total + chunk.length);
        }
        return total;
    }

    public byte[] drainSerial(UUID guestId, int maximumBytes) {
        IoMailbox mailbox = mailboxes.get(guestId);
        return drain(mailbox == null ? null : mailbox.serial, maximumBytes);
    }

    public byte[] drainAudio(UUID guestId, int maximumBytes) {
        IoMailbox mailbox = mailboxes.get(guestId);
        return drain(mailbox == null ? null : mailbox.audio, maximumBytes);
    }

    private static byte[] drain(ArrayBlockingQueue<byte[]> queue, int maximumBytes) {
        if (queue == null || maximumBytes <= 0) return new byte[0];
        byte[] result = new byte[maximumBytes];
        int offset = 0;
        while (offset < maximumBytes) {
            byte[] chunk = queue.peek();
            if (chunk == null) break;
            int copy = Math.min(chunk.length, maximumBytes - offset);
            System.arraycopy(chunk, 0, result, offset, copy);
            offset += copy;
            if (copy == chunk.length) {
                queue.poll();
            } else {
                queue.poll();
                queue.offer(Arrays.copyOfRange(chunk, copy, chunk.length));
                break;
            }
        }
        return Arrays.copyOf(result, offset);
    }

    public byte[] takeFramebuffer(UUID guestId) {
        IoMailbox mailbox = mailboxes.get(guestId);
        return mailbox == null ? new byte[0] : valueOrEmpty(mailbox.framebuffer.getAndSet(null));
    }

    private static byte[] valueOrEmpty(byte[] value) {
        return value == null ? new byte[0] : value;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        executor.shutdownNow();
        ioExecutor.shutdownNow();
        framebufferExecutor.shutdownNow();
        persistenceExecutor.shutdown();
        try {
            if (!executor.awaitTermination(2L, TimeUnit.SECONDS)) {
                MineRISCraft.LOGGER.warn("MineRISCraft VM worker did not stop within two seconds.");
            }
            if (!ioExecutor.awaitTermination(2L, TimeUnit.SECONDS)) {
                MineRISCraft.LOGGER.warn("MineRISCraft guest-I/O worker did not stop within two seconds.");
            }
            if (!framebufferExecutor.awaitTermination(2L, TimeUnit.SECONDS)) {
                MineRISCraft.LOGGER.warn("MineRISCraft framebuffer worker did not stop within two seconds.");
            }
            if (!persistenceExecutor.awaitTermination(10L, TimeUnit.SECONDS)) {
                persistenceExecutor.shutdownNow();
                MineRISCraft.LOGGER.warn("MineRISCraft UEFI persistence worker did not stop within ten seconds.");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            MineRISCraft.LOGGER.warn("Interrupted while stopping MineRISCraft background workers.");
        } finally {
            mailboxes.clear();
            lastRetiredInstructions.clear();
            lastBoardStepNanos.clear();
            lastExecutionNanos.clear();
            lastBoardStepBatches.clear();
            lastNativeRuns.clear();
            lastNativeRetired.clear();
            lastNativeFallbacks.clear();
            lastNativeFallbackReasonCounts.clear();
            lastNativeFallbackInterpreterNanos.clear();
            lastNativeFallbackInterpreterSamples.clear();
            lastFrameTimingSnapshots.clear();
            lastLockTimingNanos = null;
            lastLockTimingSamples = null;
        }
    }

    private static void appendSerialTail(StringBuilder tail, byte[] bytes) {
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            if (unsigned >= 32 && unsigned <= 126) tail.append((char) unsigned);
            else if (unsigned == 10) tail.append('\n');
            else if (unsigned == 13) tail.append('\r');
            else if (unsigned == 9) tail.append('\t');
            else tail.append('.');
        }
        if (tail.length() > 512) tail.delete(0, tail.length() - 512);
    }

    private record FrameTimingSnapshot(long snapshotNanos, long snapshotSamples,
                                       long encodeNanos, long encodeSamples,
                                       long queueWaitNanos, long queueWaitSamples) {
        private static final FrameTimingSnapshot ZERO = new FrameTimingSnapshot(0L, 0L, 0L, 0L, 0L, 0L);
    }

    private static final class IoMailbox {
        private final StringBuilder serialTail = new StringBuilder(512);
        private final ArrayBlockingQueue<byte[]> serial = new ArrayBlockingQueue<>(MAX_SERIAL_CHUNKS);
        private final ArrayBlockingQueue<byte[]> audio = new ArrayBlockingQueue<>(MAX_AUDIO_CHUNKS);
        private final AtomicReference<byte[]> framebuffer = new AtomicReference<>();
        private final AtomicReference<byte[]> pendingFramebufferPixels = new AtomicReference<>();
        private final AtomicBoolean framebufferEncoding = new AtomicBoolean();
        private final AtomicLong frameSnapshotNanos = new AtomicLong();
        private final AtomicLong frameSnapshotSamples = new AtomicLong();
        private final AtomicLong frameEncodeNanos = new AtomicLong();
        private final AtomicLong frameEncodeSamples = new AtomicLong();
        private final AtomicLong frameEncodeQueuedAtNanos = new AtomicLong();
        private final AtomicLong frameQueueWaitNanos = new AtomicLong();
        private final AtomicLong queueWaitSamples = new AtomicLong();
        private final AtomicLong maxQueueWaitNanos = new AtomicLong();
        private final AtomicLong maxEncodeNanos = new AtomicLong();
        private final AtomicLong encodedFrames = new AtomicLong();
        private final AtomicLong coalescedFrames = new AtomicLong();

        private long averageSnapshotMicros() {
            long samples = frameSnapshotSamples.get();
            return samples == 0 ? 0 : frameSnapshotNanos.get() / samples / 1_000L;
        }

        private long averageEncodeMicros() {
            long samples = frameEncodeSamples.get();
            return samples == 0 ? 0 : frameEncodeNanos.get() / samples / 1_000L;
        }

        private long averageQueueWaitMicros() {
            long samples = queueWaitSamples.get();
            return samples == 0 ? 0 : frameQueueWaitNanos.get() / samples / 1_000L;
        }
    }
}
