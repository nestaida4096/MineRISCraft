package net.nestaida.mineriscraft.firmware;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Atomic, bounded persistence for per-owner VM profile UEFI variable stores.
 *
 * <p>The profile slot is stable across server restarts. With the default
 * one-VM-per-owner policy, slot zero is that owner's VM profile.</p>
 */
public final class FirmwareVariableStore {
    private static final String FILE_NAME = "uefi-vars.fd.gz";
    private static final long MAX_COMPRESSED_BYTES = FirmwareFlashDevice.IMAGE_SIZE + 1024L * 1024L;

    private final Path root;

    public FirmwareVariableStore(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    public byte[] load(UUID ownerId, int profileSlot) throws IOException {
        Path file = profilePath(ownerId, profileSlot);
        if (!Files.exists(file)) {
            return null;
        }
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            throw new IOException("UEFI variable-store path is not a regular file.");
        }
        long compressedSize = Files.size(file);
        if (compressedSize < 20 || compressedSize > MAX_COMPRESSED_BYTES) {
            throw new IOException("Persisted UEFI variable-store archive has an invalid size.");
        }

        try (InputStream raw = Files.newInputStream(file);
             GZIPInputStream gzip = new GZIPInputStream(raw);
             ByteArrayOutputStream output = new ByteArrayOutputStream(FirmwareFlashDevice.IMAGE_SIZE)) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = gzip.read(buffer)) != -1) {
                if (count > FirmwareFlashDevice.IMAGE_SIZE - total) {
                    throw new IOException("Persisted UEFI variable store expands beyond 32 MiB.");
                }
                output.write(buffer, 0, count);
                total += count;
            }
            if (total != FirmwareFlashDevice.IMAGE_SIZE) {
                throw new IOException("Persisted UEFI variable store is not exactly 32 MiB.");
            }
            return output.toByteArray();
        }
    }

    public void save(UUID ownerId, int profileSlot, byte[] image) throws IOException {
        Objects.requireNonNull(image, "image");
        if (image.length != FirmwareFlashDevice.IMAGE_SIZE) {
            throw new IOException("UEFI variable store must be exactly 32 MiB.");
        }

        Path directory = profilePath(ownerId, profileSlot).getParent();
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("UEFI variable-store profile directory cannot be a symbolic link.");
        }

        Path destination = directory.resolve(FILE_NAME);
        Path temporary = directory.resolve(FILE_NAME + ".tmp");
        try {
            try (OutputStream raw = Files.newOutputStream(temporary);
                 GZIPOutputStream gzip = new GZIPOutputStream(raw)) {
                gzip.write(image);
            }
            try {
                Files.move(temporary, destination,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Path profilePath(UUID ownerId, int profileSlot) {
        Objects.requireNonNull(ownerId, "ownerId");
        if (profileSlot < 0 || profileSlot > 1) {
            throw new IllegalArgumentException("UEFI variable-store profile slot must be 0 or 1.");
        }
        return root.resolve(ownerId.toString()).resolve("slot-" + profileSlot).resolve(FILE_NAME);
    }
}
