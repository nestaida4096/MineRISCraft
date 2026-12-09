package net.nestaida.mineriscraft.iso;

import net.nestaida.mineriscraft.vm.VmTickBudget;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Read-only ISO block-device facade that charges the shared per-tick disk
 * budget before performing host file I/O.
 */
public final class BudgetedIsoBlockDevice {
    private final Iso9660Image image;
    private final VmTickBudget budget;

    public BudgetedIsoBlockDevice(Iso9660Image image, VmTickBudget budget) {
        this.image = Objects.requireNonNull(image, "image");
        this.budget = Objects.requireNonNull(budget, "budget");
    }

    public int readBlocks(long firstLba, int blockCount, ByteBuffer destination) throws IOException {
        if (blockCount < 0) {
            throw new IllegalArgumentException("Block count must not be negative.");
        }
        if (firstLba < 0 || firstLba > image.sectorCount()
                || blockCount > image.sectorCount() - firstLba) {
            throw new IllegalArgumentException("ISO block range is outside the image.");
        }
        long bytes = (long) blockCount * Iso9660Image.SECTOR_SIZE;
        if (bytes > destination.remaining()) {
            throw new IllegalArgumentException("Destination buffer is too small.");
        }
        if (!budget.tryConsumeDiskBytes(bytes)) {
            throw new IOException("Guest disk I/O budget for this server tick is exhausted.");
        }
        try {
            return image.readBlocks(firstLba, blockCount, destination);
        } catch (IOException | RuntimeException exception) {
            // Keep the reservation: failed reads still consumed host-side work.
            throw exception;
        }
    }

    public long sectorCount() {
        return image.sectorCount();
    }

    public boolean isReadOnly() {
        return true;
    }
}
