package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VmExecutionWorkerTest {
    @Test
    void guestIoSamplingIsNotScheduledBeforeAnySamplingBoundary() {
        assertFalse(VmExecutionWorker.isGuestIoSampleDue(
                99L, 100L, 200L, 300L));
    }

    @Test
    void guestIoSamplingIsScheduledWhenAnySamplingBoundaryIsReached() {
        assertTrue(VmExecutionWorker.isGuestIoSampleDue(
                100L, 100L, 200L, 300L));
        assertTrue(VmExecutionWorker.isGuestIoSampleDue(
                200L, 100L, 200L, 300L));
        assertTrue(VmExecutionWorker.isGuestIoSampleDue(
                300L, 100L, 200L, 300L));
    }

    @Test
    void overdueSamplingBoundaryRemainsEligible() {
        assertTrue(VmExecutionWorker.isGuestIoSampleDue(
                1_000L, 100L, 200L, 300L));
    }
}
