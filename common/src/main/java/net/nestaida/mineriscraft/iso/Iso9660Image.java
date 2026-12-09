package net.nestaida.mineriscraft.iso;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Bounded, read-only ISO-9660 block image with El Torito catalog inspection.
 *
 * <p>The image is deliberately exposed as 2048-byte sectors. Firmware can
 * inspect the original catalog and load the EFI boot image itself; this class
 * does not pretend that the boot image is a standalone disk.</p>
 */
public final class Iso9660Image implements AutoCloseable {
    public static final int SECTOR_SIZE = 2048;
    private static final int PRIMARY_VOLUME_DESCRIPTOR_SECTOR = 16;
    private static final int MAX_VOLUME_DESCRIPTORS = 64;
    private static final byte[] CD001 = {'C', 'D', '0', '0', '1'};
    private static final byte[] EL_TORITO_ID = "EL TORITO SPECIFICATION".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final int EFI_PLATFORM_ID = 0xEF;

    private final Path path;
    private final FileChannel channel;
    private final long byteSize;
    private final long sectorCount;
    private final Optional<ElToritoBootEntry> efiBootEntry;

    private Iso9660Image(Path path, FileChannel channel, long byteSize,
                         long sectorCount, Optional<ElToritoBootEntry> efiBootEntry) {
        this.path = path;
        this.channel = channel;
        this.byteSize = byteSize;
        this.sectorCount = sectorCount;
        this.efiBootEntry = efiBootEntry;
    }

    /**
     * Opens an administrator-selected image, refusing non-regular files,
     * oversized images, and malformed ISO-9660 / El Torito metadata.
     */
    public static Iso9660Image open(Path path, long maxBytes) throws IOException {
        if (path == null || maxBytes < SECTOR_SIZE * 18L) {
            throw new IllegalArgumentException("A path and a positive ISO size limit are required.");
        }
        if (!Files.isRegularFile(path)) {
            throw new IOException("ISO path is not a regular file.");
        }

        long size = Files.size(path);
        if (size < SECTOR_SIZE * 18L || size > maxBytes || size % SECTOR_SIZE != 0) {
            throw new IOException("ISO size is invalid, exceeds the configured limit, or is not sector-aligned.");
        }

        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        boolean success = false;
        try {
            long volumeSectors = validatePrimaryVolumeDescriptor(channel, size);
            Optional<ElToritoBootEntry> efiEntry = findEfiBootEntry(channel, volumeSectors);
            Iso9660Image image = new Iso9660Image(path.toAbsolutePath().normalize(),
                    channel, size, volumeSectors, efiEntry);
            success = true;
            return image;
        } finally {
            if (!success) {
                channel.close();
            }
        }
    }

    private static long validatePrimaryVolumeDescriptor(FileChannel channel, long fileSize) throws IOException {
        ByteBuffer descriptor = ByteBuffer.allocate(SECTOR_SIZE);
        boolean foundPrimary = false;
        long declaredSectors = -1;

        for (int index = 0; index < MAX_VOLUME_DESCRIPTORS; index++) {
            long sector = PRIMARY_VOLUME_DESCRIPTOR_SECTOR + index;
            if (sector * SECTOR_SIZE >= fileSize) {
                break;
            }
            readFully(channel, descriptor, sector * SECTOR_SIZE);
            int type = Byte.toUnsignedInt(descriptor.get(0));
            if (!hasCd001(descriptor)) {
                throw new IOException("Invalid ISO-9660 volume descriptor identifier.");
            }
            if (type == 1) {
                if (descriptor.get(6) != 1) {
                    throw new IOException("Unsupported ISO-9660 primary descriptor version.");
                }
                long little = Integer.toUnsignedLong(descriptor.order(ByteOrder.LITTLE_ENDIAN).getInt(80));
                long big = Integer.toUnsignedLong(descriptor.order(ByteOrder.BIG_ENDIAN).getInt(84));
                int blockLittle = Short.toUnsignedInt(descriptor.order(ByteOrder.LITTLE_ENDIAN).getShort(128));
                int blockBig = Short.toUnsignedInt(descriptor.order(ByteOrder.BIG_ENDIAN).getShort(130));
                if (little != big || blockLittle != SECTOR_SIZE || blockBig != SECTOR_SIZE) {
                    throw new IOException("Inconsistent ISO-9660 volume geometry.");
                }
                declaredSectors = little;
                foundPrimary = true;
            }
            if (type == 255) {
                break;
            }
        }

        long actualSectors = fileSize / SECTOR_SIZE;
        if (!foundPrimary || declaredSectors < 18 || declaredSectors > actualSectors) {
            throw new IOException("ISO-9660 primary volume descriptor is missing or has invalid geometry.");
        }
        return declaredSectors;
    }

    private static Optional<ElToritoBootEntry> findEfiBootEntry(FileChannel channel,
                                                                 long volumeSectors) throws IOException {
        ByteBuffer descriptor = ByteBuffer.allocate(SECTOR_SIZE);
        long catalogLba = -1;
        for (int index = 0; index < MAX_VOLUME_DESCRIPTORS; index++) {
            long sector = PRIMARY_VOLUME_DESCRIPTOR_SECTOR + index;
            if (sector >= volumeSectors) {
                break;
            }
            readFully(channel, descriptor, sector * SECTOR_SIZE);
            int type = Byte.toUnsignedInt(descriptor.get(0));
            if (type == 0 && hasCd001(descriptor)
                    && matchesAscii(descriptor, 7, EL_TORITO_ID)) {
                catalogLba = Integer.toUnsignedLong(
                        descriptor.order(ByteOrder.LITTLE_ENDIAN).getInt(71));
                break;
            }
            if (type == 255) {
                break;
            }
        }
        if (catalogLba < 0) {
            return Optional.empty();
        }
        if (catalogLba >= volumeSectors) {
            throw new IOException("El Torito catalog is outside the ISO volume.");
        }

        ByteBuffer catalog = ByteBuffer.allocate(SECTOR_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        readFully(channel, catalog, catalogLba * SECTOR_SIZE);
        validateCatalog(catalog);

        int validationPlatform = Byte.toUnsignedInt(catalog.get(1));
        ElToritoBootEntry initial = parseBootEntry(catalog, 32, validationPlatform);
        if (initial != null && initial.platformId() == EFI_PLATFORM_ID && initial.bootable()) {
            validateBootImage(initial, volumeSectors);
            return Optional.of(initial);
        }

        int offset = 64;
        while (offset + 32 <= SECTOR_SIZE) {
            int indicator = Byte.toUnsignedInt(catalog.get(offset));
            if (indicator == 0) {
                break;
            }
            if (indicator != 0x90 && indicator != 0x91) {
                throw new IOException("Invalid El Torito section header.");
            }
            int platform = Byte.toUnsignedInt(catalog.get(offset + 1));
            int entries = Short.toUnsignedInt(catalog.getShort(offset + 2));
            offset += 32;
            for (int i = 0; i < entries; i++, offset += 32) {
                if (offset + 32 > SECTOR_SIZE) {
                    throw new IOException("El Torito catalog section exceeds one catalog sector.");
                }
                ElToritoBootEntry entry = parseBootEntry(catalog, offset, platform);
                if (entry != null && platform == EFI_PLATFORM_ID && entry.bootable()) {
                    validateBootImage(entry, volumeSectors);
                    return Optional.of(entry);
                }
            }
            if (indicator == 0x91) {
                break;
            }
        }
        return Optional.empty();
    }

    private static void validateCatalog(ByteBuffer catalog) throws IOException {
        if (Byte.toUnsignedInt(catalog.get(0)) != 1
                || Byte.toUnsignedInt(catalog.get(30)) != 0x55
                || Byte.toUnsignedInt(catalog.get(31)) != 0xAA) {
            throw new IOException("Invalid El Torito validation entry.");
        }
        int sum = 0;
        for (int offset = 0; offset < 32; offset += 2) {
            sum = (sum + Short.toUnsignedInt(catalog.order(ByteOrder.LITTLE_ENDIAN).getShort(offset))) & 0xFFFF;
        }
        if (sum != 0) {
            throw new IOException("El Torito validation entry checksum mismatch.");
        }
    }

    private static ElToritoBootEntry parseBootEntry(ByteBuffer catalog, int offset, int platform) {
        int indicator = Byte.toUnsignedInt(catalog.get(offset));
        if (indicator != 0x88 && indicator != 0x00) {
            return null;
        }
        return new ElToritoBootEntry(platform, indicator == 0x88,
                Byte.toUnsignedInt(catalog.get(offset + 1)),
                Short.toUnsignedInt(catalog.order(ByteOrder.LITTLE_ENDIAN).getShort(offset + 2)),
                Byte.toUnsignedInt(catalog.get(offset + 4)),
                Short.toUnsignedInt(catalog.order(ByteOrder.LITTLE_ENDIAN).getShort(offset + 6)),
                Integer.toUnsignedLong(catalog.order(ByteOrder.LITTLE_ENDIAN).getInt(offset + 8)));
    }

    private static void validateBootImage(ElToritoBootEntry entry, long volumeSectors) throws IOException {
        long bootSectors = Math.max(1L, (entry.loadSectorCount() + 3L) / 4L);
        if (entry.imageLba() >= volumeSectors || bootSectors > volumeSectors - entry.imageLba()) {
            throw new IOException("El Torito EFI boot image is outside the ISO volume.");
        }
    }

    private static boolean hasCd001(ByteBuffer buffer) {
        for (int i = 0; i < CD001.length; i++) {
            if (buffer.get(1 + i) != CD001[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAscii(ByteBuffer buffer, int offset, byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            if (buffer.get(offset + i) != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        buffer.clear();
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, position + buffer.position());
            if (read < 0) {
                throw new IOException("Unexpected end of ISO image.");
            }
            if (read == 0) {
                Thread.yield();
            }
        }
        buffer.flip();
    }

    public Path path() {
        return path;
    }

    public long byteSize() {
        return byteSize;
    }

    public long sectorCount() {
        return sectorCount;
    }

    public Optional<ElToritoBootEntry> efiBootEntry() {
        return efiBootEntry;
    }

    /**
     * Reads whole ISO sectors into the supplied buffer. The image is read-only.
     * The caller must separately enforce its per-tick byte budget.
     */
    public synchronized int readBlocks(long firstLba, int blockCount, ByteBuffer destination) throws IOException {
        if (blockCount < 0 || firstLba < 0 || firstLba > sectorCount
                || blockCount > sectorCount - firstLba) {
            throw new IllegalArgumentException("ISO block range is outside the image.");
        }
        long byteCount = (long) blockCount * SECTOR_SIZE;
        if (byteCount > destination.remaining()) {
            throw new IllegalArgumentException("Destination buffer is too small.");
        }
        int start = destination.position();
        ByteBuffer target = destination.slice();
        target.limit((int) byteCount);
        long position = firstLba * SECTOR_SIZE;
        while (target.hasRemaining()) {
            int read = channel.read(target, position);
            if (read < 0) {
                throw new IOException("Unexpected end of ISO image while reading blocks.");
            }
            if (read == 0) {
                Thread.yield();
            }
            position += read;
        }
        destination.position(start + (int) byteCount);
        return (int) byteCount;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    public record ElToritoBootEntry(int platformId, boolean bootable, int mediaType,
                                    int loadSegment, int systemType, int loadSectorCount,
                                    long imageLba) {
    }
}
