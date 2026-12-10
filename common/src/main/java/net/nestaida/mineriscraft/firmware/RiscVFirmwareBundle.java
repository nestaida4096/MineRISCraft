package net.nestaida.mineriscraft.firmware;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

/** Validated OpenSBI + EDK2 image set for the RISC-V virt boot flow. */
public final class RiscVFirmwareBundle {
    public static final String OPENSBI_FILE = "fw_jump.bin";
    public static final String EDK2_CODE_FILE = "RISCV_VIRT_CODE.fd";
    public static final String EDK2_VARS_FILE = "RISCV_VIRT_VARS.fd";
    private static final long MAX_OPENSBI_BYTES = 16L * 1024 * 1024;
    private static final String RESOURCE_ROOT = "/assets/mineriscraft/firmware/";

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

    /**
     * Returns the embedded firmware when this development/runtime classpath
     * contains the generated resources. A missing bundle is allowed for
     * source-only development runs; a partially present bundle is an error.
     */
    public static java.util.Optional<RiscVFirmwareBundle> loadEmbeddedIfPresent() throws IOException {
        try (InputStream input = RiscVFirmwareBundle.class.getResourceAsStream(
                RESOURCE_ROOT + OPENSBI_FILE + ".gz")) {
            if (input == null) {
                return java.util.Optional.empty();
            }
        }
        return java.util.Optional.of(loadEmbedded());
    }

    /**
     * Loads compressed firmware resources embedded in the mod JAR.
     * Every call returns an independent writable UEFI variable-store template.
     */
    public static RiscVFirmwareBundle loadEmbedded() throws IOException {
        byte[] opensbi = readEmbeddedGzip(OPENSBI_FILE + ".gz", 4096, (int) MAX_OPENSBI_BYTES);
        byte[] code = readEmbeddedGzip(EDK2_CODE_FILE + ".gz",
                FirmwareFlashDevice.IMAGE_SIZE, FirmwareFlashDevice.IMAGE_SIZE);
        byte[] variables = readEmbeddedGzip(EDK2_VARS_FILE + ".gz",
                FirmwareFlashDevice.IMAGE_SIZE, FirmwareFlashDevice.IMAGE_SIZE);
        return new RiscVFirmwareBundle(opensbi, code, variables);
    }

    private static byte[] readEmbeddedGzip(String name, int minimum, int maximum) throws IOException {
        String resource = RESOURCE_ROOT + name;
        try (InputStream raw = RiscVFirmwareBundle.class.getResourceAsStream(resource)) {
            if (raw == null) {
                throw new IOException("Embedded firmware resource is missing: " + resource
                        + ". Run tools/build-riscv-firmware.sh to package it.");
            }
            try (GZIPInputStream gzip = new GZIPInputStream(raw);
                 ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 1024 * 1024))) {
                byte[] buffer = new byte[8192];
                int total = 0;
                int count;
                while ((count = gzip.read(buffer)) != -1) {
                    if (count > maximum - total) {
                        throw new IOException("Embedded firmware resource exceeds its size limit: " + name);
                    }
                    output.write(buffer, 0, count);
                    total += count;
                }
                if (total < minimum || total > maximum) {
                    throw new IOException("Embedded firmware resource has invalid expanded size: "
                            + name + " (" + total + " bytes).");
                }
                return output.toByteArray();
            }
        }
    }

    private static void requireFlashImage(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) != FirmwareFlashDevice.IMAGE_SIZE) {
            throw new IOException(path.getFileName()
                    + " must exist and be exactly 32 MiB for the RISC-V virt flash map.");
        }
    }

    /** Creates a bundle with a validated persistent UEFI variable-store image. */
    public RiscVFirmwareBundle withVariables(byte[] variableImage) {
        Objects.requireNonNull(variableImage, "variableImage");
        if (variableImage.length != FirmwareFlashDevice.IMAGE_SIZE) {
            throw new IllegalArgumentException("UEFI variable store must be exactly 32 MiB.");
        }
        return new RiscVFirmwareBundle(opensbi.clone(), edk2Code.clone(), variableImage.clone());
    }

    public byte[] opensbiImage() {
        return opensbi.clone();
    }

    public ByteBuffer edk2CodeImageBuffer() {
        return ByteBuffer.wrap(edk2Code).asReadOnlyBuffer();
    }

    public ByteBuffer edk2VariablesImageBuffer() {
        return ByteBuffer.wrap(edk2Variables).duplicate();
    }
}
