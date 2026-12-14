package net.nestaida.mineriscraft.vm;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Extracts and loads the platform Native DBT runtime embedded in the mod JAR.
 *
 * <p>The manifest lists DLLs in dependency-first order. This deliberately loads
 * each dependency by absolute path before loading the JNI bridge, so Windows does
 * not have to discover sibling DLLs through PATH or java.library.path.</p>
 */
final class NativeRuntimeLoader {
    private static final String WINDOWS_RESOURCE_ROOT =
            "/META-INF/native/windows-x86_64/";
    private static final String JNI_LIBRARY = "mineriscraft_rv64_dbt_jni.dll";
    private static volatile boolean loaded;

    private NativeRuntimeLoader() {
    }

    static boolean isBundledRuntimeAvailable() {
        final String platform = detectPlatform();
        if (!"windows-x86_64".equals(platform)) {
            return false;
        }
        return NativeRuntimeLoader.class.getResource(
                WINDOWS_RESOURCE_ROOT + "native-runtime.properties") != null;
    }

    static synchronized void load() {
        if (loaded) {
            return;
        }

        final String platform = detectPlatform();
        if (!"windows-x86_64".equals(platform)) {
            throw new UnsatisfiedLinkError(
                    "No bundled Native DBT runtime is available for " + platform + ".");
        }

        final String resourceRoot = WINDOWS_RESOURCE_ROOT;
        final byte[] manifestBytes;
        try (InputStream input = NativeRuntimeLoader.class.getResourceAsStream(
                resourceRoot + "native-runtime.properties")) {
            if (input == null) {
                if (Boolean.getBoolean("mineriscraft.nativeDbt.developmentLoadLibrary")) {
                    System.loadLibrary("mineriscraft_rv64_dbt_jni");
                    loaded = true;
                    return;
                }
                throw new UnsatisfiedLinkError(
                        "The mod JAR does not contain its Windows Native DBT runtime. "
                                + "Use a runtime-enabled release; Sedna Interpreter remains available.");
            }
            manifestBytes = input.readAllBytes();
        } catch (IOException error) {
            throw linkError("Could not read the bundled Native DBT manifest.", error);
        }

        final Properties manifest = new Properties();
        try {
            manifest.load(new ByteArrayInputStream(manifestBytes));
        } catch (IOException error) {
            throw linkError("Could not parse the bundled Native DBT manifest.", error);
        }

        if (!"READY".equals(manifest.getProperty("status"))
                || !"windows-x86_64".equals(manifest.getProperty("platform"))) {
            throw new UnsatisfiedLinkError("The bundled Native DBT runtime manifest is not ready.");
        }

        final List<String> libraries = parseLibraries(manifest.getProperty("libraries"));
        if (libraries.isEmpty()
                || !JNI_LIBRARY.equals(libraries.get(libraries.size() - 1))
                || !libraries.contains("mineriscraft_rv64_dbt.dll")) {
            throw new UnsatisfiedLinkError(
                    "The bundled Native DBT manifest has an invalid DLL list or load order.");
        }

        try {
            final Path runtimeDirectory = runtimeDirectory(manifestBytes);
            Files.createDirectories(runtimeDirectory);
            for (String library : libraries) {
                extractVerifiedResource(resourceRoot, library, manifest, runtimeDirectory);
            }
            // Dependencies are loaded before their dependants; the JNI bridge is last.
            for (String library : libraries) {
                System.load(runtimeDirectory.resolve(library).toAbsolutePath().toString());
            }
            loaded = true;
        } catch (IOException | NoSuchAlgorithmException error) {
            throw linkError("Could not extract the bundled Native DBT runtime.", error);
        }
    }

    private static String detectPlatform() {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")
                && ("amd64".equals(arch) || "x86_64".equals(arch))) {
            return "windows-x86_64";
        }
        return os + "-" + arch;
    }

    private static List<String> parseLibraries(String value) {
        final List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        for (String name : value.split(";")) {
            final String trimmed = name.trim();
            if (!trimmed.matches("[A-Za-z0-9_.+-]+\\.dll")) {
                throw new UnsatisfiedLinkError(
                        "Invalid DLL name in Native DBT manifest: " + trimmed);
            }
            result.add(trimmed);
        }
        return result;
    }

    private static Path runtimeDirectory(byte[] manifestBytes)
            throws NoSuchAlgorithmException {
        final String manifestHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(manifestBytes));
        return Path.of(System.getProperty("user.dir", "."))
                .toAbsolutePath()
                .normalize()
                .resolve("config")
                .resolve("mineriscraft")
                .resolve("native")
                .resolve("windows-x86_64")
                .resolve(manifestHash.substring(0, 24));
    }

    private static void extractVerifiedResource(
            String resourceRoot,
            String library,
            Properties manifest,
            Path runtimeDirectory)
            throws IOException, NoSuchAlgorithmException {
        final String expectedHash = manifest.getProperty("sha256." + library, "");
        if (!expectedHash.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("Missing or invalid SHA-256 entry for " + library);
        }

        final Path destination = runtimeDirectory.resolve(library);
        if (Files.isRegularFile(destination)
                && expectedHash.equalsIgnoreCase(sha256(destination))) {
            return;
        }

        final Path temporary = runtimeDirectory.resolve(library + ".part");
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = NativeRuntimeLoader.class.getResourceAsStream(
                    resourceRoot + library);
             OutputStream output = Files.newOutputStream(temporary)) {
            if (input == null) {
                throw new IOException("Missing bundled DLL resource: " + library);
            }
            try (DigestInputStream checkedInput = new DigestInputStream(input, digest)) {
                checkedInput.transferTo(output);
            }
        } catch (IOException | RuntimeException error) {
            Files.deleteIfExists(temporary);
            throw error;
        }

        final String actualHash = HexFormat.of().formatHex(digest.digest());
        if (!actualHash.equalsIgnoreCase(expectedHash)) {
            Files.deleteIfExists(temporary);
            throw new IOException("SHA-256 mismatch for bundled DLL " + library);
        }

        try {
            Files.move(temporary, destination,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String sha256(Path path)
            throws IOException, NoSuchAlgorithmException {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path);
             DigestInputStream checkedInput = new DigestInputStream(input, digest)) {
            checkedInput.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static UnsatisfiedLinkError linkError(String message, Throwable cause) {
        final UnsatisfiedLinkError error = new UnsatisfiedLinkError(message);
        error.initCause(cause);
        return error;
    }
}
