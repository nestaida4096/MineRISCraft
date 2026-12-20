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
    private final LoadMetrics loadMetrics;

    private RiscVFirmwareBundle(byte[] opensbi, byte[] edk2Code, byte[] edk2Variables) {
        this(opensbi, edk2Code, edk2Variables, new LoadMetrics(
                "UNKNOWN", 0L, 0L, 0L,
                opensbi.length, edk2Code.length, edk2Variables.length));
    }

    private RiscVFirmwareBundle(
            byte[] opensbi, byte[] edk2Code, byte[] edk2Variables, LoadMetrics loadMetrics) {
        this.opensbi = opensbi;
        this.edk2Code = edk2Code;
        this.edk2Variables = edk2Variables;
        this.loadMetrics = Objects.requireNonNull(loadMetrics, "loadMetrics");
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

        long started = System.nanoTime();
        byte[] opensbi = Files.readAllBytes(opensbiPath);
        long opensbiNanos = System.nanoTime() - started;
        started = System.nanoTime();
        byte[] code = Files.readAllBytes(codePath);
        long codeNanos = System.nanoTime() - started;
        started = System.nanoTime();
        byte[] variables = Files.readAllBytes(variablesPath);
        long variablesNanos = System.nanoTime() - started;
        LoadMetrics metrics = new LoadMetrics("FILESYSTEM",
                opensbiNanos, codeNanos, variablesNanos,
                opensbi.length, code.length, variables.length);
        return new RiscVFirmwareBundle(opensbi, code, variables, metrics);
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
        long started = System.nanoTime();
        byte[] opensbi = readEmbeddedGzip(OPENSBI_FILE + ".gz", 4096, (int) MAX_OPENSBI_BYTES);
        long opensbiNanos = System.nanoTime() - started;
        started = System.nanoTime();
        byte[] code = readEmbeddedGzip(EDK2_CODE_FILE + ".gz",
                FirmwareFlashDevice.IMAGE_SIZE, FirmwareFlashDevice.IMAGE_SIZE);
        long codeNanos = System.nanoTime() - started;
        started = System.nanoTime();
        byte[] variables = readEmbeddedGzip(EDK2_VARS_FILE + ".gz",
                FirmwareFlashDevice.IMAGE_SIZE, FirmwareFlashDevice.IMAGE_SIZE);
        long variablesNanos = System.nanoTime() - started;
        LoadMetrics metrics = new LoadMetrics("EMBEDDED_GZIP",
                opensbiNanos, codeNanos, variablesNanos,
                opensbi.length, code.length, variables.length);
        return new RiscVFirmwareBundle(opensbi, code, variables, metrics);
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
        return new RiscVFirmwareBundle(opensbi.clone(), edk2Code.clone(), variableImage.clone(),
                new LoadMetrics(loadMetrics.source(),
                        loadMetrics.opensbiLoadNanos(), loadMetrics.edk2CodeLoadNanos(),
                        loadMetrics.edk2VariablesLoadNanos(),
                        opensbi.length, edk2Code.length, variableImage.length));
    }

    public LoadMetrics loadMetrics() {
        return loadMetrics;
    }

    public byte[] opensbiImage() {
        return opensbi.clone();
    }

    /** Timings for each image load; embedded timings include GZIP decompression. */
    public record LoadMetrics(String source,
                              long opensbiLoadNanos,
                              long edk2CodeLoadNanos,
                              long edk2VariablesLoadNanos,
                              long opensbiBytes,
                              long edk2CodeBytes,
                              long edk2VariablesBytes) {
        public long totalLoadNanos() {
            return opensbiLoadNanos + edk2CodeLoadNanos + edk2VariablesLoadNanos;
        }

        public long totalBytes() {
            return opensbiBytes + edk2CodeBytes + edk2VariablesBytes;
        }
    }

    public ByteBuffer edk2CodeImageBuffer() {
        return ByteBuffer.wrap(edk2Code).asReadOnlyBuffer();
    }

    public ByteBuffer edk2VariablesImageBuffer() {
        return ByteBuffer.wrap(edk2Variables).duplicate();
    }
}
