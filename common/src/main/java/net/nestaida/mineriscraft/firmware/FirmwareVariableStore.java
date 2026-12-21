package net.nestaida.mineriscraft.firmware;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Atomic, bounded persistence for per-owner VM profile UEFI variable stores.
 *
 * <p>Each owner can assign a stable, named VM profile. The profile name is
 * validated as a single safe path component and is independent of runtime UUIDs.</p>
 */
public final class FirmwareVariableStore {
    private static final String FILE_NAME = "uefi-vars.fd.gz";
    private static final long MAX_COMPRESSED_BYTES = FirmwareFlashDevice.IMAGE_SIZE + 1024L * 1024L;

    private final Path root;

    public FirmwareVariableStore(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    public byte[] load(UUID ownerId, String profileName) throws IOException {
        Path file = profilePath(ownerId, profileName);
        Path ownerDirectory = root.resolve(ownerId.toString());
        Path profileDirectory = file.getParent();
        if (Files.isSymbolicLink(ownerDirectory) || Files.isSymbolicLink(profileDirectory)) {
            throw new IOException("UEFI variable-store profile paths cannot be symbolic links.");
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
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

    public synchronized void save(UUID ownerId, String profileName, byte[] image) throws IOException {
        Objects.requireNonNull(image, "image");
        if (image.length != FirmwareFlashDevice.IMAGE_SIZE) {
            throw new IOException("UEFI variable store must be exactly 32 MiB.");
        }

        Path destinationPath = profilePath(ownerId, profileName);
        Path ownerDirectory = root.resolve(ownerId.toString());
        Files.createDirectories(ownerDirectory);
        if (Files.isSymbolicLink(ownerDirectory)) {
            throw new IOException("UEFI variable-store owner directory cannot be a symbolic link.");
        }
        Path directory = destinationPath.getParent();
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("UEFI variable-store profile directory cannot be a symbolic link.");
        }

        Path destination = directory.resolve(FILE_NAME);
        Path temporary = directory.resolve(FILE_NAME + ".tmp");
        try {
            Files.deleteIfExists(temporary);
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

    private Path profilePath(UUID ownerId, String profileName) {
        Objects.requireNonNull(ownerId, "ownerId");
        if (profileName == null || !profileName.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) {
            throw new IllegalArgumentException(
                    "VM profile names must be 1-32 ASCII letters, digits, dots, underscores or hyphens.");
        }
        return root.resolve(ownerId.toString())
                .resolve(profileName.toLowerCase(Locale.ROOT)).resolve(FILE_NAME);
    }
}
