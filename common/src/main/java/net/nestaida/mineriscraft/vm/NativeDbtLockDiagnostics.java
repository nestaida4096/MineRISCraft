package net.nestaida.mineriscraft.vm;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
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

    static {
        if (ENABLED) {
            Runtime.getRuntime().addShutdownHook(new Thread(
                    NativeDbtLockDiagnostics::printSummary,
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

    static void recordSednaVmMonitorHold(long elapsedNanos) {
        record("sedna-vm.executeInstructions.monitor-hold", elapsedNanos);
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

    private static void printSummary() {
        for (Map.Entry<String, Metric> entry : new TreeMap<>(METRICS).entrySet()) {
            Metric metric = entry.getValue();
            System.err.printf(java.util.Locale.ROOT,
                    "[mineriscraft-dbt-lock] metric=%s samples=%d total-ms=%.3f "
                            + "max-ms=%.3f over-1s=%d over-5s=%d over-10s=%d%n",
                    entry.getKey(), metric.samples.sum(), metric.totalNanos.sum() / 1.0e6,
                    metric.maximumNanos.get() / 1.0e6, metric.over1s.sum(),
                    metric.over5s.sum(), metric.over10s.sum());
        }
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
