#!/usr/bin/env python3
"""Fail-fast consistency checks for the MineRISCraft cross-platform Native DBT CI pipeline."""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read(relative: str) -> str:
    path = ROOT / relative
    if not path.is_file():
        raise ValueError(f"required CI input is missing: {relative}")
    return path.read_text(encoding="utf-8")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def main() -> int:
    try:
        workflow = read(".github/workflows/native-dbt-cross-platform.yml")
        # A colon followed by a space is unsafe in an unquoted, single-line YAML run scalar.
        for line_number, line in enumerate(workflow.splitlines(), 1):
            match = re.match(r"^\s+run:\s+(.+)$", line)
            if match and match.group(1) != "|" and ": " in match.group(1):
                raise ValueError(f"quote or use a block scalar for run: at workflow line {line_number}")
        properties = read("gradle.properties")
        common_build = read("common/build.gradle")
        cmake = read("native/CMakeLists.txt")
        native_source = read("native/src/rv64_dbt.cpp")
        native_readme = read("native/README.md")
        powershell_test_runner = read("tools/run-native-dbt-tests.ps1")
        shell_test_runner = read("tools/run-native-dbt-tests.sh")

        property_map = {}
        for line in properties.splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                property_map[key.strip()] = value.strip()
        require(property_map.get("org.gradle.caching") == "true",
                "Gradle task-output caching is disabled in gradle.properties.")

        gradle_blocks = re.split(r"(?=^      - name: )", workflow, flags=re.MULTILINE)
        setup_gradle_blocks = [block for block in gradle_blocks
                               if "uses: gradle/actions/setup-gradle@" in block]
        require(len(setup_gradle_blocks) >= 3,
                "Expected Gradle cache setup in native, package, and packaged-smoke jobs.")
        for index, block in enumerate(setup_gradle_blocks, 1):
            require("cache-read-only: false" in block,
                    f"Gradle cache setup block {index} is read-only; feature-branch cache writes are required.")

        require("run_mode:" in workflow and
                "default: build-and-test" in workflow and
                "- build-and-test" in workflow and "- test-only" in workflow,
                "Manual Native DBT workflow must expose build-and-test and test-only modes.")
        require("NATIVE_BUILD_CACHE_HIT" in workflow and
                "inputs.run_mode == 'test-only'" in workflow and
                "Run build-and-test once for the current Native DBT sources and toolchain" in workflow,
                "test-only mode must require an exact previously verified native CMake cache.")
        require("if: inputs.run_mode != 'test-only'" in workflow,
                "Non-test stages must be skipped in test-only mode.")

        for label in ("Configure Native DBT (Windows)", "Configure Native DBT (Linux)",
                      "Build Native DBT (Windows)", "Build Native DBT (Linux)"):
            start = workflow.index("- name: " + label)
            end = workflow.find("- name: ", start + 8)
            block = workflow[start:end if end >= 0 else len(workflow)]
            require("inputs.run_mode != 'test-only'" in block,
                    f"{label} must not run in test-only mode.")

        require("-TestOnly" in powershell_test_runner and
                "cmake --build" in powershell_test_runner and
                "ctest" in powershell_test_runner,
                "PowerShell runner must support build-and-test and test-only modes.")
        require("--test-only" in shell_test_runner and
                "cmake --build" in shell_test_runner and
                "ctest" in shell_test_runner,
                "Shell runner must support build-and-test and test-only modes.")

        cache_at = workflow.find("id: native-build-cache")
        configure_at = workflow.find("- name: Configure Native DBT (Windows)")
        require(cache_at >= 0 and configure_at > cache_at,
                "Native CMake cache must be restored before CMake configure/build.")
        for token in ("path: native/build", "native/CMakeLists.txt",
                      "native/include/**", "native/src/**", "native/tests/**",
                      "native/tools/**", "llvm22.1.8"):
            require(token in workflow[cache_at:configure_at],
                    f"Native CMake cache key is missing input: {token}")

        require("actions/cache/restore@v4" in workflow and "actions/cache/save@v4" in workflow,
                "Native CMake cache must restore early and save immediately after successful CTest.")
        save_at = workflow.index("Save verified native CMake build cache")
        require(workflow.index("Run CTest (Linux)") < save_at and
                workflow.index("Run CTest (Windows)") < save_at,
                "Native CMake cache must be saved only after the platform's CTest step.")
        for configure_step in ("Configure Native DBT (Windows)", "Configure Native DBT (Linux)"):
            block_start = workflow.index("- name: " + configure_step)
            block_end = workflow.find("- name: ", block_start + 8)
            if block_end < 0:
                block_end = len(workflow)
            block = workflow[block_start:block_end]
            require("steps.native-build-cache.outputs.cache-hit != 'true'" in block,
                    f"{configure_step} must be skipped on an exact native cache hit.")
        require("Build Native DBT (Windows)" in workflow and
                "Build Native DBT (Linux)" in workflow,
                "Windows/Linux native build steps must be split from CTest.")
        require(workflow.count("steps.native-build-cache.outputs.cache-hit != 'true'") >= 5,
                "Exact cache hits must skip configure, compile, tuning, and cache save.")
        require("steps.native-build-cache.outputs.cache-hit != 'true'" in workflow,
                "JIT tuning sweep is not gated on an exact native build cache hit.")
        require("nativeDbtBuildAlreadyPrepared" in common_build and
                common_build.count("onlyIf { !nativeDbtBuildAlreadyPrepared }") == 2,
                "Gradle Native DBT configure/build tasks must be skipped after workflow CMake validation.")
        require(workflow.count("-PnativeDbtBuildAlreadyPrepared=true") >= 4,
                "JNI/differential and native parity benchmark Gradle commands must reuse the prepared native build.")
        require("steps.native-build-cache.outputs.cache-hit == 'true'" in workflow,
                "Cached tuning sweep skip record is missing.")

        for platform in ("windows-x86_64", "linux-x86_64"):
            require(f"path: build/native-dbt-runtimes/{platform}" in workflow,
                    f"Package download path is inconsistent for {platform}.")
            require(f"name: native-dbt-{platform}" in workflow,
                    f"Native artifact download name is missing for {platform}.")
        require("name: native-dbt-${{ matrix.platform }}" in workflow,
                "Native artifact upload name must match the matrix platform.")
        require("--runtime-root build/native-dbt-runtimes" in workflow,
                "Manifest validator and package runtime root differ.")
        require("-PnativeRuntimeDir=build/native-dbt-runtimes" in workflow,
                "Gradle and package runtime roots differ.")
        require("-PnativeRuntimePlatforms=windows-x86_64,linux-x86_64" in workflow,
                "Package build does not require both native runtime platforms.")
        require("nativeRuntimePlatforms" in common_build,
                "Gradle does not enforce the requested multi-platform runtime set.")
        require("tools/verify-native-runtime-jars.py --runtime-root build/native-dbt-runtimes --jar-dir release" in workflow,
                "Final JAR validator must use the CRLF-safe Python ZIP/hash verifier.")
        jar_verifier = read("tools/verify-native-runtime-jars.py")
        require("splitlines()" in jar_verifier and "zipfile.ZipFile" in jar_verifier
                and "hashlib.sha256" in jar_verifier,
                "Final JAR validator must normalize line endings and verify embedded library hashes.")

        for diagnostic in (
            "region-discovery-ms=", "ir-build-ms=", "ir-pre-opt-insts=",
            "ir-post-opt-insts=", "orc-object-bytes=", "orc-codegen-ms=",
            "codegen-ms=%.3f object-bytes=%llu",
        ):
            require(diagnostic in native_source,
                    f"Native DBT detailed JIT diagnostic is missing: {diagnostic}")
        require("native/build/Testing/Temporary/LastTest.log" in workflow
                and "MINE_RV64_DBT_TRACE_REGIONS=1" in native_readme
                and "MINE_RV64_DBT_TRACE_REGIONS=1" in cmake
                and "orc-lookup-ms" in native_readme,
                "Detailed JIT diagnostics or CTest log artifact documentation is missing.")

        require("cancel-in-progress: false" in workflow,
                "A newer push must not cancel an active run before its verified caches are saved.")
        require("needs: build-native" in workflow and
                "needs: package-multi-platform-jars" in workflow,
                "Native -> package -> smoke job dependency chain is incomplete.")
        require("gradle :fabric:remapJar :neoforge:remapJar" in workflow,
                "Fabric/NeoForge packaging task invocation is missing.")
        require("Build the local Sedna composite dependency for packaging" in workflow,
                "The package job must build the local Sedna JAR before Loom remapping.")

        for relative in (
            "tools/stage-native-runtime.ps1",
            "tools/stage-native-runtime.sh",
            "tools/run-native-dbt-tests.ps1",
            "tools/run-native-dbt-tests.sh",
            "tools/verify-native-runtime-manifests.py",
            "tools/verify-native-runtime-jars.py",
            "tools/compare-native-benchmarks.py",
        ):
            read(relative)

        for target in (
            "mineriscraft_rv64_dbt", "mineriscraft_rv64_dbt_c",
            "mineriscraft_rv64_dbt_jni", "rv64-dbt-benchmark",
            "rv64-dbt-tests", "rv64-dbt-c-api-tests",
            "rv64-dbt-jit-cold-regions",
        ):
            require(target in cmake, f"Native CMake target/test is missing: {target}")

        for relative in (
            "tools/verify-native-runtime-manifests.py",
            "tools/verify-native-runtime-jars.py",
            "tools/compare-native-benchmarks.py",
        ):
            compile(read(relative), relative, "exec")

        print("[PASS] Gradle cache is enabled and writable.")
        print("[PASS] Native CMake cache key covers all compilation inputs.")
        print("[PASS] Native tuning is skipped only for an exact build-cache hit.")
        print("[PASS] Native DBT has build-and-test and cached test-only modes.")
        print("[PASS] Windows/Linux runtime paths, manifests, and Gradle packaging inputs agree.")
        print("[PASS] Fabric/NeoForge package and final smoke job dependencies are present.")
        print("[PASS] Required helper scripts, CMake targets, and Python syntax are valid.")
        print("Native DBT CI preflight: PASS")
        return 0
    except (OSError, UnicodeError, ValueError) as error:
        print(f"[FAIL] Native DBT CI preflight: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
