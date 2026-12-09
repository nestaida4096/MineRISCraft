package net.nestaida.mineriscraft.firmware;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Validated OpenSBI + EDK2 image set for the RISC-V virt boot flow.
 */
public final class RiscVFirmwareBundle {
    public static final String OPENSBI_FILE = "fw_jump.bin";
    public static final String EDK2_CODE_FILE = "RISCV_VIRT_CODE.fd";
    public static final String EDK2_VARS_FILE = "RISCV_VIRT_VARS.fd";
    private static final long MAX_OPENSBI_BYTES = 16L * 1024 * 1024;

    private final byte[] opensbi;
    private final byte[] edk2Code;
    private final byte[] edk2Variables;

    private RiscVFirmwareBundle(byte[] opensbi, byte[] edk2Code, byte[] edk2Variables) {
        this.opensbi = opensbi;
        this.edk2Code = edk2Code;
        this.edk2Variables = edk2Variables;
    }

    public static RiscVFirmwareBundle load(Path firmwareDirectory) throws IOException {
        Objects.requireNonNull(firmwareDirectory, "firmwareDirectory");
        if (!Files.isDirectory(firmwareDirectory)) {
            throw new IOException("Firmware path must be an administrator-managed directory.");
        }

        Path opensbiPath = firmwareDirectory.resolve(OPENSBI_FILE);
        Path codePath = firmwareDirectory.resolve(EDK2_CODE_FILE);
        Path variablesPath = firmwareDirectory.resolve(EDK2_VARS_FILE);

        long opensbiSize = Files.size(opensbiPath);
        if (!Files.isRegularFile(opensbiPath) || opensbiSize < 4096
                || opensbiSize > MAX_OPENSBI_BYTES) {
            throw new IOException("OpenSBI fw_jump image is missing or has an invalid size.");
        }
        requireFlashImage(codePath);
        requireFlashImage(variablesPath);

        return new RiscVFirmwareBundle(
                Files.readAllBytes(opensbiPath),
                Files.readAllBytes(codePath),
                Files.readAllBytes(variablesPath));
    }

    private static void requireFlashImage(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) != FirmwareFlashDevice.IMAGE_SIZE) {
            throw new IOException(path.getFileName()
                    + " must exist and be exactly 32 MiB for the RISC-V virt flash map.");
        }
    }

    public byte[] opensbiImage() {
        return opensbi.clone();
    }

    public ByteBuffer edk2CodeImageBuffer() {
        return ByteBuffer.wrap(edk2Code).asReadOnlyBuffer();
    }

    public ByteBuffer edk2VariablesImageBuffer() {
        return ByteBuffer.wrap(edk2Variables);
    }
}
