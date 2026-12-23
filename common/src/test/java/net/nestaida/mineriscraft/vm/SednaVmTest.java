package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.Sizes;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SednaVmTest {
    @Test
    void createsSednaPlatformAndExecutesInstructionBatch() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            // addi x1, x0, 42 (0x02A00093), little-endian in guest RAM.
            vm.writePhysicalMemory(SednaVm.RAM_BASE,
                    new byte[]{(byte) 0x93, 0x00, (byte) 0xA0, 0x02});
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            long before = vm.instructionsRetired();
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(1);
            assertTrue(result.instructionsRetired() >= 1);
            assertEquals(before + result.instructionsRetired(), vm.instructionsRetired());
            assertEquals(42, vm.generalRegisters()[1]);
        }
    }


    @Test
    void recordsBoundedExecutionBatchMetricsAndProgramCounterTransitions() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.writePhysicalMemory(SednaVm.RAM_BASE,
                    new byte[]{(byte) 0x93, 0x00, (byte) 0xA0, 0x02});
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            long before = vm.instructionsRetired();
            vm.executeInstructions(1);

            SednaVm.ExecutionMetrics metrics = vm.executionMetrics();
            assertEquals(1, metrics.batches());
            assertTrue(metrics.totalNanos() > 0);
            assertTrue(metrics.boardStepNanos() > 0);
            assertTrue(metrics.boardStepNanos() <= metrics.totalNanos());
            assertTrue(metrics.lastBatchNanos() > 0);
            assertTrue(metrics.maxBatchNanos() >= metrics.lastBatchNanos());
            assertTrue(metrics.lastBatchRetired() >= 1);
            assertEquals(metrics.lastBatchRetired(), vm.instructionsRetired() - before);
            assertEquals(SednaVm.RAM_BASE, metrics.lastBatchStartPc());
            assertNotEquals(Long.MIN_VALUE, metrics.lastBatchEndPc());
        }
    }

    @Test
    void sednaBootTrampolinePassesDtbAndJumpsToFirmwareEntry() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            assertEquals(0x1000L, vm.programCounter());
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(4);
            assertTrue(result.instructionsRetired() >= 4);
            assertEquals(SednaVm.RAM_BASE, vm.programCounter());
            assertEquals(SednaVm.RAM_BASE, vm.generalRegisters()[5]);
            assertNotEquals(0L, vm.generalRegisters()[11]); // a1 receives the generated DTB address.
        }
    }

    @Test
    void mapsRamUartClintAndPlicAndConnectsSerialInputOutput() throws Exception {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.RAM_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.UART_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.VIRTIO_KEYBOARD_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.FRAMEBUFFER_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.AUDIO_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(0x02000000L)); // CLINT
            assertNotNull(vm.memoryMap().getMemoryRange(0x0C000000L)); // PLIC

            assertTrue(vm.writeSerialInput(new byte[]{'i'}));
            assertEquals((long) 'i', vm.memoryMap().load(SednaVm.UART_BASE, Sizes.SIZE_8_LOG2));

            vm.memoryMap().store(SednaVm.UART_BASE, 'o', Sizes.SIZE_8_LOG2);
            assertArrayEquals(new byte[]{'o'}, vm.readSerialOutput(16));
        }
    }

    @Test
    void serialOutputDoesNotWaitForTheVmExecutionMonitor() throws Exception {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.memoryMap().store(SednaVm.UART_BASE, 'x', Sizes.SIZE_8_LOG2);
            var executor = Executors.newSingleThreadExecutor();
            try {
                synchronized (vm) {
                    var inputWrite = executor.submit(() -> vm.writeSerialInput(new byte[]{'i'}));
                    assertTrue(inputWrite.get(5, TimeUnit.SECONDS));
                    assertEquals((long) 'i', vm.memoryMap().load(SednaVm.UART_BASE, Sizes.SIZE_8_LOG2));

                    var timedRead = executor.submit(() -> vm.readSerialOutputTimed(16));
                    assertArrayEquals(new byte[]{'x'},
                            timedRead.get(5, TimeUnit.SECONDS).bytes());

                    vm.memoryMap().store(SednaVm.UART_BASE, 'y', Sizes.SIZE_8_LOG2);
                    var ordinaryRead = executor.submit(() -> vm.readSerialOutput(16));
                    assertArrayEquals(new byte[]{'y'}, ordinaryRead.get(5, TimeUnit.SECONDS));
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void rejectsRamLargerThanConfiguredLimit() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 16, 16, 100, 4096, 4096);
        assertThrows(IllegalArgumentException.class, () -> new SednaVm(17, limits));
    }
    @Test
    void preservesVmLifetimeRetiredInstructionsAcrossGuestSystemReset() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            // addi x3, x0, 1; jal x0, +4; sw x2, 0(x1) writes SYSCON_RESET.
            // The JAL ends the interpreter trace so the reset store runs on the next step.
            vm.writePhysicalMemory(SednaVm.RAM_BASE, new byte[] {
                    (byte) 0x93, 0x01, 0x10, 0x00,
                    0x6f, 0x00, 0x40, 0x00,
                    0x23, (byte) 0xA0, 0x20, 0x00
            });
            vm.setGeneralRegister(1, 0x01000000L);
            vm.setGeneralRegister(2, 0x1000L);
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            // DebugInterface.step() retires exactly one instruction. Execute the
            // addi and trace-ending JAL this way, then exercise the reset store through
            // MineRISCraft's normal Board/VM execution path.
            vm.debugInterface().step();
            vm.debugInterface().step();
            long retiredBeforeReset = vm.instructionsRetired();
            assertTrue(retiredBeforeReset > 0L);
            assertEquals(0L, vm.guestSystemResetCount());
            assertEquals(SednaVm.RAM_BASE + 8, vm.programCounter(),
                    "the addi/JAL setup must leave the reset store as the next instruction");

            vm.executeInstructions(1);

            assertEquals(1L, vm.guestSystemResetCount());
            assertEquals(retiredBeforeReset + 1L, vm.instructionsRetired(),
                    "VM-lifetime accounting must include the store instruction that requests reset");
            assertTrue(vm.instructionsRetiredPerHart()[0] >= retiredBeforeReset);
            assertEquals(0L, vm.debugInterface().getGeneralRegisters()[1],
                    "guest reset must still restore architectural registers");
        }
    }

    @Test
    void distributesAggregateExecutionBudgetAcrossConfiguredHarts() {
        VmResourceLimits limits = new VmResourceLimits(
                1, 1, 64, 64, 100, 4096, 4096, 2, 2);
        try (SednaVm vm = new SednaVm(16, limits, 2)) {
            byte[] program = new byte[] {
                    (byte) 0x93, 0x00, (byte) 0xA0, 0x02, // addi x1,x0,42
                    (byte) 0x13, 0x01, 0x50, 0x01        // addi x2,x0,21
            };
            vm.writePhysicalMemory(SednaVm.RAM_BASE, program);
            vm.debugInterface(0).setProgramCounter(SednaVm.RAM_BASE);
            vm.debugInterface(1).setProgramCounter(SednaVm.RAM_BASE);

            var result = vm.executeInstructions(4);
            long[] retiredPerHart = vm.instructionsRetiredPerHart();
            assertEquals(2, retiredPerHart.length);
            assertEquals(retiredPerHart[0] + retiredPerHart[1], result.instructionsRetired(),
                    "aggregate retired count must equal the sum across configured harts");
            assertTrue(retiredPerHart[0] > 0 && retiredPerHart[1] > 0,
                    "the shared cycle budget must advance both harts");
            assertEquals(42, vm.generalRegisters(0)[1]);
            assertEquals(42, vm.generalRegisters(1)[1]);
            assertEquals(2, vm.vcpuCount());
        }
    }


    @Test
    void audioDrainAndFramebufferSnapshotDoNotWaitForVmExecutionMonitor() throws Exception {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.memoryMap().store(
                    SednaVm.AUDIO_BASE + GuestPcmAudioDevice.BASE_SIZE,
                    0x44332211L, 2);
            vm.memoryMap().store(SednaVm.FRAMEBUFFER_BASE, 0x88776655L, 2);

            var executor = Executors.newFixedThreadPool(2);
            try {
                synchronized (vm) {
                    var audioRead = executor.submit(() -> vm.drainAudio(4));
                    var frameRead = executor.submit(vm::captureFramebuffer);

                    assertArrayEquals(new byte[] {0x11, 0x22, 0x33, 0x44},
                            audioRead.get(5, TimeUnit.SECONDS));
                    byte[] frame = frameRead.get(5, TimeUnit.SECONDS);
                    assertEquals(GuestFramebufferDevice.LENGTH, frame.length);
                    assertArrayEquals(new byte[] {(byte) 0x55, 0x66, 0x77, (byte) 0x88},
                            java.util.Arrays.copyOf(frame, 4));
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }



    @Test
    void pauseAndResumeExecutionControlsInstructionBatches() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.writePhysicalMemory(SednaVm.RAM_BASE,
                    new byte[]{(byte) 0x93, 0x00, (byte) 0xA0, 0x02});
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            vm.pauseExecution();
            assertTrue(vm.isExecutionPaused());
            long pausedPc = vm.programCounter();
            var paused = vm.executeInstructions(1);
            assertEquals(0L, paused.instructionsRetired());
            assertEquals(pausedPc, vm.programCounter());

            vm.resumeExecution();
            assertFalse(vm.isExecutionPaused());
            var resumed = vm.executeInstructions(1);
            assertTrue(resumed.instructionsRetired() > 0L);
            assertEquals(42L, vm.generalRegisters()[1]);
        }
    }

    @Test
    void resetExecutionRestoresBootStateAndKeepsMappedDevices() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.pauseExecution();
            vm.executeInstructions(1);
            assertTrue(vm.isExecutionPaused());

            vm.resetExecution();

            assertEquals(1L, vm.executionResetCount());
            assertFalse(vm.isExecutionPaused());
            assertEquals(0x1000L, vm.programCounter());
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.RAM_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.UART_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.FRAMEBUFFER_BASE));
            assertNotNull(vm.memoryMap().getMemoryRange(SednaVm.AUDIO_BASE));
        }
    }

    @Test
    void closeIsIdempotentAndStopsFurtherExecution() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        SednaVm vm = new SednaVm(16, limits);
        vm.close();
        vm.close();

        assertTrue(vm.isHalted());
        var stopped = vm.executeInstructions(1);
        assertTrue(stopped.halted());
        assertEquals(0L, stopped.instructionsRetired());
    }

    @Test
    void concurrentIoPollingSurvivesResetAndClose() throws Exception {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        SednaVm vm = new SednaVm(16, limits);
        var executor = Executors.newSingleThreadExecutor();
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            vm.memoryMap().store(
                    SednaVm.AUDIO_BASE + GuestPcmAudioDevice.BASE_SIZE,
                    0x44332211L, 2);
            var poller = executor.submit(() -> {
                long polls = 0L;
                while (!stop.get()) {
                    vm.drainAudio(4096);
                    byte[] frame = vm.captureFramebuffer();
                    assertTrue(frame.length == 0 || frame.length == GuestFramebufferDevice.LENGTH);
                    polls++;
                }
                return polls;
            });

            for (int i = 0; i < 20; i++) {
                vm.resetExecution();
                assertEquals(0x1000L, vm.programCounter());
            }
            vm.close();
            stop.set(true);
            assertTrue(poller.get(10, TimeUnit.SECONDS) > 0L);
            assertTrue(vm.isHalted());
            assertEquals(0, vm.drainAudio(4096).length);
            assertEquals(0, vm.captureFramebuffer().length);
        } finally {
            stop.set(true);
            vm.close();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

}
