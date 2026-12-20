package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VmServerConfigTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void createsConservativeDefaultConfiguration() throws Exception {
        Path config = temporaryDirectory.resolve("server.properties");
        VmServerConfig loaded = VmServerConfig.loadOrCreate(config);

        assertTrue(Files.isRegularFile(config));
        assertTrue(loaded.enabled());
        assertTrue(loaded.requireOperator());
        assertEquals(1, loaded.limits().maxActiveVms());
        assertEquals(512, loaded.limits().maxGuestRamMiB());
        assertEquals(Long.MAX_VALUE, loaded.limits().maxInstructionsPerTick());
        assertFalse(Files.readString(config).contains("maxInstructionsPerTick"));
        assertEquals(2L * 1024 * 1024 * 1024, loaded.maxIsoBytes());
    }

    @Test
    void acceptsSafeAdministratorOverrides() throws Exception {
        Path config = temporaryDirectory.resolve("server.properties");
        Files.writeString(config, """
                enabled=true
                requireOperator=false
                maxActiveVms=2
                maxVmsPerOwner=1
                maxGuestRamMiB=256
                maxTotalGuestRamMiB=512
                maxInstructionsPerTick=300000
                maxDiskBytesPerTick=4194304
                maxNetworkBytesPerTick=524288
                maxIsoBytes=1073741824
                """);

        VmServerConfig loaded = VmServerConfig.loadOrCreate(config);
        assertFalse(loaded.requireOperator());
        assertEquals(Long.MAX_VALUE, loaded.limits().maxInstructionsPerTick());
        assertEquals(2, loaded.limits().maxActiveVms());
        assertEquals(256, loaded.limits().maxGuestRamMiB());
        assertEquals(4L * 1024 * 1024, loaded.limits().maxDiskBytesPerTick());
    }

    @Test
    void rejectsUnsafeOrMalformedSettings() throws Exception {
        Path config = temporaryDirectory.resolve("server.properties");
        Files.writeString(config, "maxActiveVms=99\n");
        assertThrows(IOException.class, () -> VmServerConfig.loadOrCreate(config));

        Files.writeString(config, "requireOperator=maybe\n");
        assertThrows(IOException.class, () -> VmServerConfig.loadOrCreate(config));
    }
    @Test
    void calculatesMipsUsingNanosecondInput() {
        assertEquals(100.0, VmExecutionWorker.calculateMips(50_000_000L, 500_000_000L), 0.0001);
        assertEquals(1.0, VmExecutionWorker.calculateMips(1_000_000L, 1_000_000_000L), 0.0001);
        assertEquals(0.0, VmExecutionWorker.calculateMips(0L, 1_000_000L));
        assertEquals(0.0, VmExecutionWorker.calculateMips(10L, 0L));
    }
    @Test
    void loadsAndSavesVcpuCapacityOverrides() throws Exception {
        Path config = temporaryDirectory.resolve("server.properties");
        Files.writeString(config, """
                maxGuestVcpus=3
                maxTotalGuestVcpus=8
                """);
        VmServerConfig loaded = VmServerConfig.loadOrCreate(config);
        assertEquals(3, loaded.limits().maxGuestVcpus());
        assertEquals(8, loaded.limits().maxTotalGuestVcpus());

        loaded.save(config);
        String saved = Files.readString(config);
        assertTrue(saved.contains("maxGuestVcpus=3"));
        assertTrue(saved.contains("maxTotalGuestVcpus=8"));
    }


}
