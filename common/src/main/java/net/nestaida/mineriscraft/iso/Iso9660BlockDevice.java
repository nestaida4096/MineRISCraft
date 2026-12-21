package net.nestaida.mineriscraft.iso;

import li.cil.sedna.api.device.BlockDevice;
import net.nestaida.mineriscraft.vm.VmTickBudget;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Read-only 512-byte-sector VirtIO backing store over an ISO-9660 image.
 * ISO-9660 sectors are 2048 bytes, so reads are translated through a small
 * per-stream sector cache. The shared tick budget is charged before each
 * host image-sector read.
 */
public final class Iso9660BlockDevice implements BlockDevice {
    public static final int VIRTIO_SECTOR_SIZE = 512;
    private static final int ISO_SECTOR_SIZE = Iso9660Image.SECTOR_SIZE;

    private final Iso9660Image image;
    private final VmTickBudget budget;
    private final long capacityBytes;
    private volatile boolean closed;

    public Iso9660BlockDevice(Iso9660Image image, VmTickBudget budget) {
        this.image = Objects.requireNonNull(image, "image");
        this.budget = Objects.requireNonNull(budget, "budget");
        try {
            capacityBytes = Math.multiplyExact(image.sectorCount(), (long) ISO_SECTOR_SIZE);
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("ISO image capacity is too large.", exception);
        }
    }

    @Override
    public boolean isReadonly() {
        return true;
    }

    @Override
    public long getCapacity() {
        ensureOpen();
        return capacityBytes;
    }

    @Override
    public InputStream getInputStream(long offset) {
        ensureOpen();
        if (offset < 0 || offset > capacityBytes) {
            throw new IllegalArgumentException("ISO read offset is outside the image.");
        }
        return new IsoInputStream(offset);
    }

    @Override
    public OutputStream getOutputStream(long offset) {
        throw new UnsupportedOperationException("ISO images are read-only.");
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        image.close();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("ISO block device is closed.");
        }
    }

    private final class IsoInputStream extends InputStream {
        private final byte[] sector = new byte[ISO_SECTOR_SIZE];
        private long position;
        private long cachedLba = -1;

        private IsoInputStream(long position) {
            this.position = position;
        }

        @Override
        public int read() throws IOException {
            ensureOpen();
            if (position >= capacityBytes) return -1;
            long lba = position / ISO_SECTOR_SIZE;
            if (cachedLba != lba) loadSector(lba);
            int value = sector[(int) (position % ISO_SECTOR_SIZE)] & 0xff;
            position++;
            return value;
        }

        @Override
        public int read(byte[] destination, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, destination.length);
            ensureOpen();
            if (length == 0) {
                return 0;
            }
            if (position >= capacityBytes) {
                return -1;
            }

            int total = 0;
            while (length > 0 && position < capacityBytes) {
                long lba = position / ISO_SECTOR_SIZE;
                if (cachedLba != lba) {
                    loadSector(lba);
                }

                int sectorOffset = (int) (position % ISO_SECTOR_SIZE);
                int count = Math.min(length, ISO_SECTOR_SIZE - sectorOffset);
                count = (int) Math.min(count, capacityBytes - position);
                System.arraycopy(sector, sectorOffset, destination, offset, count);
                position += count;
                offset += count;
                length -= count;
                total += count;
            }
            return total;
        }

        private void loadSector(long lba) throws IOException {
            if (!budget.tryConsumeDiskBytes(ISO_SECTOR_SIZE)) {
                throw new IOException("Guest disk I/O budget for this server tick is exhausted.");
            }
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(sector);
            int bytesRead = image.readBlocks(lba, 1, buffer);
            if (bytesRead != ISO_SECTOR_SIZE) {
                throw new IOException("Short read while accessing ISO image sector " + lba + ".");
            }
            cachedLba = lba;
        }
    }
}
