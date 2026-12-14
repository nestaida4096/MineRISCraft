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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Extracts and loads the platform Native DBT runtime embedded in the mod JAR.
 *
 * <p>The Java/JNI API is shared by all supported hosts. Only the native artifact
 * names and the resource directory vary by operating system. The manifest lists
 * native dependencies in dependency-first order. Windows loads each dependency
 * by absolute path; Linux loads the JNI bridge by absolute path and uses the
 * staged ELF $ORIGIN runpath for its dependency closure.</p>
 */
final class NativeRuntimeLoader {
    private static final String RESOURCE_BASE = "/META-INF/native/";
    private static volatile boolean loaded;

    private NativeRuntimeLoader() {
    }

    static boolean isBundledRuntimeAvailable() {
        final String platform = detectPlatform();
        if (!isSupportedPlatform(platform)) {
            return false;
        }
        final String resourceRoot = RESOURCE_BASE + platform + "/";
        try (InputStream input = NativeRuntimeLoader.class.getResourceAsStream(
                resourceRoot + "native-runtime.properties")) {
            if (input == null) {
                return false;
            }
            final Properties manifest = new Properties();
            manifest.load(input);
            final List<String> libraries = validateManifest(manifest, platform);
            for (String library : libraries) {
                if (!manifest.getProperty("sha256." + library, "").matches("[0-9a-fA-F]{64}")
                        || NativeRuntimeLoader.class.getResource(resourceRoot + library) == null) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException | LinkageError error) {
            return false;
        }
    }

    static synchronized void load() {
        if (loaded) {
            return;
        }

        final String platform = detectPlatform();
        if (!isSupportedPlatform(platform)) {
            throw new UnsatisfiedLinkError(
                    "No bundled Native DBT runtime is available for " + platform + ".");
        }

        final String resourceRoot = RESOURCE_BASE + platform + "/";
        final byte[] manifestBytes;
        try (InputStream input = NativeRuntimeLoader.class.getResourceAsStream(
                resourceRoot + "native-runtime.properties")) {
            if (input == null) {
                final String developmentDirectory =
                        System.getProperty("mineriscraft.nativeDbt.developmentRuntimeDir", "");
                if (!developmentDirectory.isBlank()) {
                    loadDevelopmentRuntime(Path.of(developmentDirectory), platform);
                    loaded = true;
                    return;
                }
                throw new UnsatisfiedLinkError(
                        "The mod JAR does not contain its " + platform + " Native DBT runtime. "
                                + "Use a multi-platform runtime-enabled release; Sedna Interpreter remains available.");
            }
            manifestBytes = input.readAllBytes();
        } catch (IOException error) {
            throw linkError("Could not read the bundled Native DBT manifest for " + platform + ".", error);
        }

        final Properties manifest = new Properties();
        try {
            manifest.load(new ByteArrayInputStream(manifestBytes));
        } catch (IOException error) {
            throw linkError("Could not parse the bundled Native DBT manifest for " + platform + ".", error);
        }

        final List<String> libraries = validateManifest(manifest, platform);
        try {
            final Path runtimeDirectory = runtimeDirectory(manifestBytes, platform);
            Files.createDirectories(runtimeDirectory);
            for (String library : libraries) {
                extractVerifiedResource(resourceRoot, library, manifest, runtimeDirectory);
            }
            loadNativeLibraries(runtimeDirectory, libraries, platform);
            loaded = true;
        } catch (IOException | NoSuchAlgorithmException error) {
            throw linkError("Could not extract the bundled " + platform + " Native DBT runtime.", error);
        }
    }

    /**
     * Loads a staged development runtime through the same manifest and absolute-path
     * loading contract as the packaged runtime. This deliberately avoids PATH and
     * java.library.path so smoke tests exercise the real runtime loader.
     */
    private static void loadDevelopmentRuntime(Path directory, String platform) {
        final Path normalizedDirectory = directory.toAbsolutePath().normalize();
        final Path manifestPath = normalizedDirectory.resolve("native-runtime.properties");
        final Properties manifest = new Properties();
        try (InputStream input = Files.newInputStream(manifestPath)) {
            manifest.load(input);
            final List<String> libraries = validateManifest(manifest, platform);
            for (String library : libraries) {
                final Path file = normalizedDirectory.resolve(library).normalize();
                if (!file.getParent().equals(normalizedDirectory) || !Files.isRegularFile(file)) {
                    throw new IOException("Missing or invalid development native library: " + library);
                }
                final String expectedHash = manifest.getProperty("sha256." + library, "");
                if (!expectedHash.matches("[0-9a-fA-F]{64}")
                        || !expectedHash.equalsIgnoreCase(sha256(file))) {
                    throw new IOException("SHA-256 mismatch for development native library " + library);
                }
            }
            loadNativeLibraries(normalizedDirectory, libraries, platform);
        } catch (IOException | NoSuchAlgorithmException error) {
            throw linkError("Could not load the staged development Native DBT runtime for "
                    + platform + ".", error);
        }
    }

    private static void loadNativeLibraries(
            Path runtimeDirectory, List<String> libraries, String platform) {
        if ("windows-x86_64".equals(platform)) {
            // Windows relies on explicit absolute-path loading in dependency-first order.
            for (String library : libraries) {
                System.load(runtimeDirectory.resolve(library).toAbsolutePath().toString());
            }
            return;
        }

        // On Linux, every staged ELF has DT_RUNPATH=$ORIGIN. Loading only the JNI
        // bridge lets the ELF loader resolve the full dependency closure from the
        // extracted directory without preloading common SONAMEs into the JVM process.
        System.load(runtimeDirectory.resolve(jniLibraryName(platform)).toAbsolutePath().toString());
    }

    private static String detectPlatform() {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        final boolean x86_64 = "amd64".equals(arch) || "x86_64".equals(arch)
                || "x64".equals(arch);
        if (x86_64 && os.startsWith("windows")) {
            return "windows-x86_64";
        }
        if (x86_64 && os.startsWith("linux")) {
            return "linux-x86_64";
        }
        final String normalizedOs = os.replaceAll("[^a-z0-9]+", "-");
        final String normalizedArch = arch.replaceAll("[^a-z0-9_]+", "-");
        return normalizedOs + "-" + normalizedArch;
    }

    private static boolean isSupportedPlatform(String platform) {
        return "windows-x86_64".equals(platform) || "linux-x86_64".equals(platform);
    }

    private static String jniLibraryName(String platform) {
        return "windows-x86_64".equals(platform)
                ? "mineriscraft_rv64_dbt_jni.dll"
                : "libmineriscraft_rv64_dbt_jni.so";
    }

    private static String cApiLibraryName(String platform) {
        return "windows-x86_64".equals(platform)
                ? "mineriscraft_rv64_dbt.dll"
                : "libmineriscraft_rv64_dbt.so";
    }

    private static List<String> validateManifest(Properties manifest, String platform) {
        if (!"READY".equals(manifest.getProperty("status"))
                || !platform.equals(manifest.getProperty("platform"))
                || !"AMD64".equals(manifest.getProperty("machine"))) {
            throw new UnsatisfiedLinkError(
                    "The bundled Native DBT runtime manifest is not ready for " + platform + ".");
        }

        final List<String> libraries = parseLibraries(
                manifest.getProperty("libraries"), platform);
        final String jniLibrary = jniLibraryName(platform);
        final String cApiLibrary = cApiLibraryName(platform);
        if (libraries.isEmpty()
                || !jniLibrary.equals(libraries.get(libraries.size() - 1))
                || !libraries.contains(cApiLibrary)
                || new HashSet<>(libraries).size() != libraries.size()) {
            throw new UnsatisfiedLinkError(
                    "The " + platform + " Native DBT manifest has an invalid library list or load order.");
        }
        for (String library : libraries) {
            if (manifest.getProperty("source." + library, "").isBlank()) {
                throw new UnsatisfiedLinkError(
                        "The Native DBT manifest has no dependency source for " + library + ".");
            }
        }
        return libraries;
    }

    private static List<String> parseLibraries(String value, String platform) {
        final List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        final String suffixPattern = "windows-x86_64".equals(platform)
                ? "\\.dll" : "\\.so(?:\\.[0-9]+)*";
        final String pattern = "[A-Za-z0-9_.+-]+" + suffixPattern;
        for (String name : value.split(";")) {
            final String trimmed = name.trim();
            if (!trimmed.matches(pattern)) {
                throw new UnsatisfiedLinkError(
                        "Invalid native library name in Native DBT manifest: " + trimmed);
            }
            result.add(trimmed);
        }
        return result;
    }

    private static Path runtimeDirectory(byte[] manifestBytes, String platform)
            throws NoSuchAlgorithmException {
        final String manifestHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(manifestBytes));
        return Path.of(System.getProperty("user.dir", "."))
                .toAbsolutePath()
                .normalize()
                .resolve("config")
                .resolve("mineriscraft")
                .resolve("native")
                .resolve(platform)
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
                throw new IOException("Missing bundled native library resource: " + library);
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
            throw new IOException("SHA-256 mismatch for bundled native library " + library);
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
