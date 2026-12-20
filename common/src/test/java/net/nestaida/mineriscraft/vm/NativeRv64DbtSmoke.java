package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.memory.UnsafeMemory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Manual JNI smoke test; run through :common:testNativeDbtJni. */
public final class NativeRv64DbtSmoke {
    private static final long RAM_BASE = 0x80000000L;

    private NativeRv64DbtSmoke() {
    }

    public static void main(String[] args) throws Exception {
        verifyGuestRangeValidation();

        ByteBuffer backing = ByteBuffer.allocateDirect(4104).order(ByteOrder.LITTLE_ENDIAN);
        backing.position(8);
        backing.limit(4104);
        ByteBuffer ram = backing.slice().order(ByteOrder.LITTLE_ENDIAN);
        ram.putInt(0, 0x02a00093); // addi x1, x0, 42
        ram.putInt(4, 0x00108113); // addi x2, x1, 1
        ram.putInt(8, 0x00110193); // addi x3, x2, 1
        ram.putInt(12, 0x0000006f); // jal x0, 0

        try (NativeRv64Dbt dbt = new NativeRv64Dbt(ram, RAM_BASE)) {
            verifyHostPointerRangeValidation(dbt);
            dbt.setProgramCounter(RAM_BASE);
            require(dbt.run(2) == 2, "first batch retired count");
            require(dbt.register(1) == 42, "x1 after first batch");
            require(dbt.register(2) == 43, "x2 after first batch");
            require(dbt.programCounter() == RAM_BASE + 8, "PC after first batch");

            require(dbt.run(1) == 1, "second batch retired count");
            require(dbt.register(3) == 44, "x3 before code rewrite");

            ram.putInt(8, 0x00700193); // addi x3, x0, 7
            dbt.invalidateCodeRange(RAM_BASE + 8, 4);
            dbt.setProgramCounter(RAM_BASE + 8);
            require(dbt.run(1) == 1, "rewritten instruction retired count");
            require(dbt.register(3) == 7, "external code write was observed");
            require(dbt.cachedBlockCount() > 0, "translated blocks are cached");
            final long cachedBeforeReservationOnly = dbt.cachedBlockCount();
            dbt.invalidateCodeRange(0, 0);
            require(dbt.cachedBlockCount() == cachedBeforeReservationOnly,
                    "reservation-only invalidation must preserve translated code");
        }

        runSednaPhysicalMemorySmoke();

        System.out.println("NativeRv64Dbt JNI smoke test: PASS");
    }

    private static void verifyGuestRangeValidation() {
        expectIllegalArgument(() -> new NativeRv64Dbt(ByteBuffer.allocateDirect(16),
                Long.MAX_VALUE - 7), "signed-positive guest range overflow");
        expectIllegalArgument(() -> new NativeRv64Dbt(ByteBuffer.allocateDirect(16),
                -8L), "unsigned guest range overflow");
        expectIllegalArgument(() -> new NativeRv64Dbt(ByteBuffer.allocate(16),
                RAM_BASE), "heap buffer rejected");
        expectIllegalArgument(() -> new NativeRv64Dbt(ByteBuffer.allocateDirect(16).asReadOnlyBuffer(),
                RAM_BASE), "read-only direct buffer rejected");
        expectIllegalArgument(() -> new NativeRv64Dbt(ByteBuffer.allocateDirect(0),
                RAM_BASE), "empty direct buffer rejected");
    }

    private static void expectIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(label);
    }

    private static void verifyHostPointerRangeValidation(NativeRv64Dbt dbt) throws Exception {
        final Field handleField = NativeRv64Dbt.class.getDeclaredField("handle");
        handleField.setAccessible(true);
        final long handle = handleField.getLong(dbt);
        final Method runAddress = NativeRv64Dbt.class.getDeclaredMethod("nativeRunAddress",
                long.class, long[].class, long.class, long.class, long.class, long.class,
                boolean.class, Object.class);
        runAddress.setAccessible(true);
        final Method runBuffer = NativeRv64Dbt.class.getDeclaredMethod("nativeRun",
                long.class, long[].class, ByteBuffer.class, long.class, long.class,
                boolean.class, Object.class);
        runBuffer.setAccessible(true);
        expectInvocationIllegalArgument(() -> runBuffer.invoke(null, handle, new long[46],
                ByteBuffer.allocateDirect(16), Long.MAX_VALUE - 7, 0L, false, null),
                "JNI ByteBuffer signed guest range overflow");
        expectInvocationIllegalArgument(() -> runAddress.invoke(null, handle, new long[46],
                0x1000L, 16L, Long.MAX_VALUE - 7, 0L, false, null),
                "JNI native-address signed guest range overflow");

        // Unsigned host address UINTPTR_MAX-3 plus eight bytes must be rejected
        // before the bridge attempts to dereference the supplied pointer.
        expectInvocationIllegalArgument(() -> runAddress.invoke(null, handle, new long[46],
                -4L, 8L, RAM_BASE, 0L, false, null),
                "JNI host pointer range overflow");
    }

    private static void expectInvocationIllegalArgument(ThrowingAction action, String label)
            throws Exception {
        try {
            action.run();
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof IllegalArgumentException) {
                return;
            }
            throw error;
        }
        throw new AssertionError(label);
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void runSednaPhysicalMemorySmoke() throws Exception {
        try (PhysicalMemory ram = UnsafeMemory.create(4096)) {
            require(ram.getHostAddress() != 0, "Sedna RAM exposes a native address");

            ByteBuffer code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x02a00093); // addi x1, x0, 42
            code.putInt(0x00108113); // addi x2, x1, 1
            code.putInt(0x00110193); // addi x3, x2, 1
            code.putInt(0x0000006f); // jal x0, 0
            code.flip();
            ram.store(0, code);

            try (NativeRv64Dbt dbt = new NativeRv64Dbt(ram, RAM_BASE)) {
                dbt.setProgramCounter(RAM_BASE);
                require(dbt.run(2) == 2, "Sedna RAM first batch retired count");
                require(dbt.register(2) == 43, "native DBT reads Sedna RAM directly");

                ByteBuffer rewrite = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
                rewrite.putInt(0x00700193).flip(); // addi x3, x0, 7
                ram.store(8, rewrite);
                dbt.invalidateCodeRange(RAM_BASE + 8, 4);
                dbt.setProgramCounter(RAM_BASE + 8);
                require(dbt.run(1) == 1, "Sedna RAM rewritten instruction retired count");
                require(dbt.register(3) == 7, "native DBT observes writes to Sedna RAM");
            }
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
