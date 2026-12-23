package net.nestaida.mineriscraft.vm;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Opt-in timing summaries for diagnosing long Native DBT lock holds and stop latency.
 *
 * <p>Enable with {@code -Dmineriscraft.nativeDbt.lockDiagnostics=true}. The default
 * execution path performs no clock reads and emits no diagnostics.</p>
 */
final class NativeDbtLockDiagnostics {
    private static final boolean ENABLED =
            Boolean.getBoolean("mineriscraft.nativeDbt.lockDiagnostics");
    private static final ConcurrentHashMap<String, Metric> METRICS = new ConcurrentHashMap<>();
    private static final AtomicBoolean SUMMARY_PRINTED = new AtomicBoolean();

    static {
        if (ENABLED) {
            Runtime.getRuntime().addShutdownHook(new Thread(
                    NativeDbtLockDiagnostics::printSummaryNow,
                    "MineRISCraft-Native-DBT-lock-diagnostics"));
        }
    }

    private NativeDbtLockDiagnostics() {
    }

    static boolean enabled() {
        return ENABLED;
    }

    static long startTimer() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    static void recordSednaVmMonitorWait(long elapsedNanos) {
        record("sedna-vm.executeInstructions.monitor-wait", elapsedNanos);
    }

    static void recordSednaVmMonitorHold(long elapsedNanos) {
        record("sedna-vm.executeInstructions.monitor-hold", elapsedNanos);
    }

    static void recordNativeHook(long elapsedNanos) {
        record("native-rv64-dbt.tryStepNative.hook-duration", elapsedNanos);
    }

    static void recordNativeRun(long elapsedNanos) {
        record("native-rv64-dbt.run-jni-duration", elapsedNanos);
    }

    static void recordNativeRunAddress(long elapsedNanos) {
        record("native-rv64-dbt.nativeRunAddress-jni-duration", elapsedNanos);
    }

    static void recordStopRequestLatency(long elapsedNanos) {
        record("native-rv64-dbt.stop-request-to-jni-return", elapsedNanos);
    }

    private static void record(String name, long elapsedNanos) {
        if (!ENABLED || elapsedNanos < 0) {
            return;
        }
        METRICS.computeIfAbsent(name, ignored -> new Metric()).record(elapsedNanos);
    }

    static Map<String, Long> totalNanosSnapshot() {
        Map<String, Long> result = new TreeMap<>();
        METRICS.forEach((name, metric) -> result.put(name, metric.totalNanos.sum()));
        return result;
    }

    static Map<String, Long> samplesSnapshot() {
        Map<String, Long> result = new TreeMap<>();
        METRICS.forEach((name, metric) -> result.put(name, metric.samples.sum()));
        return result;
    }

    static void printSummaryNow() {
        if (!ENABLED || !SUMMARY_PRINTED.compareAndSet(false, true)) {
            return;
        }
        Map<String, Metric> snapshot = new TreeMap<>(METRICS);
        System.err.printf(java.util.Locale.ROOT,
                "[mineriscraft-dbt-lock] summary enabled=true metrics=%d%n", snapshot.size());
        for (Map.Entry<String, Metric> entry : snapshot.entrySet()) {
            Metric metric = entry.getValue();
            System.err.printf(java.util.Locale.ROOT,
                    "[mineriscraft-dbt-lock] metric=%s samples=%d total-ms=%.3f "
                            + "max-ms=%.3f over-1s=%d over-5s=%d over-10s=%d%n",
                    entry.getKey(), metric.samples.sum(), metric.totalNanos.sum() / 1.0e6,
                    metric.maximumNanos.get() / 1.0e6, metric.over1s.sum(),
                    metric.over5s.sum(), metric.over10s.sum());
        }
        System.err.flush();
    }

    private static final class Metric {
        private final LongAdder samples = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();
        private final LongAdder over1s = new LongAdder();
        private final LongAdder over5s = new LongAdder();
        private final LongAdder over10s = new LongAdder();
        private final AtomicLong maximumNanos = new AtomicLong();

        private void record(long elapsedNanos) {
            samples.increment();
            totalNanos.add(elapsedNanos);
            updateMaximum(maximumNanos, elapsedNanos);
            if (elapsedNanos >= 1_000_000_000L) over1s.increment();
            if (elapsedNanos >= 5_000_000_000L) over5s.increment();
            if (elapsedNanos >= 10_000_000_000L) over10s.increment();
        }

        private static void updateMaximum(AtomicLong maximum, long value) {
            long observed = maximum.get();
            while (value > observed && !maximum.compareAndSet(observed, value)) {
                observed = maximum.get();
            }
        }
    }
}
