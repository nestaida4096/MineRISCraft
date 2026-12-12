package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.memory.UnsafeMemory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Manual JNI smoke test; run through :common:testNativeDbtJni. */
public final class NativeRv64DbtSmoke {
    private static final long RAM_BASE = 0x80000000L;

    private NativeRv64DbtSmoke() {
    }

    public static void main(String[] args) throws Exception {
        ByteBuffer ram = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN);
        ram.putInt(0, 0x02a00093); // addi x1, x0, 42
        ram.putInt(4, 0x00108113); // addi x2, x1, 1
        ram.putInt(8, 0x00110193); // addi x3, x2, 1
        ram.putInt(12, 0x0000006f); // jal x0, 0

        try (NativeRv64Dbt dbt = new NativeRv64Dbt(ram, RAM_BASE)) {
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
        }

        runSednaPhysicalMemorySmoke();

        System.out.println("NativeRv64Dbt JNI smoke test: PASS");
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
