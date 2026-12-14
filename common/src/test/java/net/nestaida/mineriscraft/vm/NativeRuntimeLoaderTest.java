package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Platform and manifest contract tests that do not require native binaries. */
final class NativeRuntimeLoaderTest {
    @Test
    void detectsSupportedWindowsAndLinuxX64Platforms() throws Exception {
        final String originalOs = System.getProperty("os.name");
        final String originalArch = System.getProperty("os.arch");
        try {
            System.setProperty("os.name", "Windows 11");
            System.setProperty("os.arch", "amd64");
            assertEquals("windows-x86_64", detectPlatform());

            System.setProperty("os.name", "Linux");
            System.setProperty("os.arch", "x86_64");
            assertEquals("linux-x86_64", detectPlatform());

            System.setProperty("os.arch", "aarch64");
            assertEquals("linux-aarch64", detectPlatform());
        } finally {
            restoreProperty("os.name", originalOs);
            restoreProperty("os.arch", originalArch);
        }
    }

    @Test
    void acceptsBothSupportedManifestFormatsAndVersionedElfLibraries() throws Exception {
        validateManifest("windows-x86_64", new String[] {
                "vcruntime140.dll",
                "mineriscraft_rv64_dbt.dll",
                "mineriscraft_rv64_dbt_jni.dll"
        });
        validateManifest("linux-x86_64", new String[] {
                "libstdc++.so.6",
                "libLLVM.so.22.1",
                "libmineriscraft_rv64_dbt.so",
                "libmineriscraft_rv64_dbt_jni.so"
        });
    }

    @Test
    void rejectsCrossPlatformLibrariesAndDuplicateEntries() throws Exception {
        final Properties windowsWithElf = manifest("windows-x86_64",
                "libstdc++.so.6;mineriscraft_rv64_dbt.dll;mineriscraft_rv64_dbt_jni.dll");
        assertThrows(InvocationTargetException.class,
                () -> invokeValidateManifest(windowsWithElf, "windows-x86_64"));

        final Properties linuxWithDll = manifest("linux-x86_64",
                "mineriscraft_rv64_dbt.dll;libmineriscraft_rv64_dbt.so;libmineriscraft_rv64_dbt_jni.so");
        assertThrows(InvocationTargetException.class,
                () -> invokeValidateManifest(linuxWithDll, "linux-x86_64"));

        final Properties duplicate = manifest("linux-x86_64",
                "libstdc++.so.6;libstdc++.so.6;libmineriscraft_rv64_dbt.so;libmineriscraft_rv64_dbt_jni.so");
        assertThrows(InvocationTargetException.class,
                () -> invokeValidateManifest(duplicate, "linux-x86_64"));
    }

    private static String detectPlatform() throws Exception {
        final Method method = NativeRuntimeLoader.class.getDeclaredMethod("detectPlatform");
        method.setAccessible(true);
        return (String) method.invoke(null);
    }

    private static void validateManifest(String platform, String[] libraries) throws Exception {
        final Properties manifest = manifest(platform, String.join(";", libraries));
        invokeValidateManifest(manifest, platform);
    }

    private static Properties manifest(String platform, String libraries) {
        final Properties manifest = new Properties();
        manifest.setProperty("status", "READY");
        manifest.setProperty("platform", platform);
        manifest.setProperty("machine", "AMD64");
        manifest.setProperty("libraries", libraries);
        for (String library : libraries.split(";")) {
            manifest.setProperty("source." + library, "TestRuntime");
        }
        return manifest;
    }

    private static void invokeValidateManifest(Properties manifest, String platform)
            throws Exception {
        final Method method = NativeRuntimeLoader.class.getDeclaredMethod(
                "validateManifest", Properties.class, String.class);
        method.setAccessible(true);
        method.invoke(null, manifest, platform);
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
