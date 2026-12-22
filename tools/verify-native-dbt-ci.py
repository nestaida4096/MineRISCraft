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
        native_core = read("native/src/rv64_dbt.cpp")
        native_c_api = read("native/src/rv64_dbt_c.cpp")
        java_native_dbt = read("common/src/main/java/net/nestaida/mineriscraft/vm/NativeRv64Dbt.java")
        java_sedna_vm = read("common/src/main/java/net/nestaida/mineriscraft/vm/SednaVm.java")
        java_lock_diagnostics = read("common/src/main/java/net/nestaida/mineriscraft/vm/NativeDbtLockDiagnostics.java")
        java_native_cpu = read("common/src/main/java/net/nestaida/mineriscraft/vm/NativeR5Cpu.java")
        java_vm_worker = read("common/src/main/java/net/nestaida/mineriscraft/vm/VmExecutionWorker.java")
        java_runtime_manager = read("common/src/main/java/net/nestaida/mineriscraft/vm/VmRuntimeManager.java")
        java_lock_smoke = read("common/src/test/java/net/nestaida/mineriscraft/vm/NativeDbtLockDiagnosticsSmoke.java")
        native_lock_smoke = read("native/tests/rv64_dbt_lock_diagnostics.cpp")
        powershell_test_runner = read("tools/run-native-dbt-tests.ps1")
        shell_test_runner = read("tools/run-native-dbt-tests.sh")

        property_map = {}
        for line in properties.splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                property_map[key.strip()] = value.strip()
        require("perf/phase1-fallback-timing" in workflow,
                "Cross-platform Native DBT workflow must pin the Sedna fallback-timing hook branch.")
        require("onInterpreterFallbackCompleted" in java_native_cpu and
                "fallbackInterpreterNanosByReason" in java_native_cpu,
                "NativeR5Cpu must record actual interpreter fallback time by reason.")
        require("nativeFallbackReasonDelta" in java_vm_worker and
                "nativeFallbackInterpreterMsDelta" in java_vm_worker and
                "nativeFallbackInterpreterMsTotal" in java_vm_worker and
                "nativeFallbackInterpreterSamplesDelta" in java_vm_worker and
                "nativeFallbackInterpreterSamplesTotal" in java_vm_worker and
                "formatNanosAsMillis(fallbackInterpreterNanosNow)" in java_vm_worker and
                "fallbackInterpreterSamplesNow" in java_vm_worker and
                "nativeDbtTimingMsDelta" in java_vm_worker and
                "frameEncodeWindowMs" in java_vm_worker,
                "Progress output must include fallback window deltas and cumulative totals, JNI, and framebuffer timing.")
        require("fallbackInterpreterNanosByReason" in java_lock_smoke and
                "fallbackInterpreterSamplesByReason" in java_lock_smoke and
                "interpreterFallbackCount()" in java_lock_smoke and
                "setProgramCounter(0L)" in java_lock_smoke and
                "below mapped guest RAM" in java_lock_smoke,
                "Java lock diagnostics smoke must force a below-RAM fetch fallback and assert cumulative timing and samples.")
        require("recordNativeHook" in java_lock_diagnostics and
                "totalNanosSnapshot" in java_lock_diagnostics and
                "summary enabled=true" in java_lock_diagnostics and
                "printSummaryNow" in java_runtime_manager,
                "Native DBT lock diagnostics must be sampled per window and flushed deterministically.")
        require("metric=native-rv64-dbt.run-jni-duration" in workflow and
                "Native DBT JNI run timing is missing" in workflow,
                "Firmware Native benchmark must fail when JNI timing is not captured.")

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

        require("clean_build:" in workflow and
                "inputs.clean_build" in workflow and
                "Remove native build directory for clean build" in workflow,
                "Manual workflow must support a true cache-bypassing clean native build.")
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
            "rv64-dbt-jit-cold-regions", "rv64-dbt-lock-diagnostics",
            "rv64-dbt-tiered-lifecycle-tests",
        ):
            require(target in cmake, f"Native CMake target/test is missing: {target}")

        require("ram-lock-hold-ms" in native_core
                and "ram-lock-wait-max-ms" in native_core
                and "ram_hold_over_10s" in native_core,
                "Native shared-RAM mutex wait/hold and long-duration metrics are incomplete.")
        require("ir-build-ms" in native_core
                and "ir-basic-blocks" in native_core
                and "ir-instructions" in native_core
                and "orc-object-bytes" in native_core
                and "orc_objects" in native_core,
                "Cold JIT diagnostics must report IR size and emitted ORC object size.")

        require("code_epoch" in native_core
                and "ram_lock_timing.pause()" in native_core
                and "ram_lock_timing.resume()" in native_core
                and "observed_code_epoch" in native_core
                and "shared-code-epoch-changed" in native_core
                and "jit-code-epoch-changed" in native_core,
                "JIT codegen must release the shared-RAM mutex and reject code invalidated during compilation.")
        require("c-api.run_mutex" in native_c_api
                and "hold-max-ms" in native_c_api
                and "wait-over-10s" in native_c_api,
                "C API run_mutex wait/hold and long-duration metrics are incomplete.")
        require("recordNativeRunAddress" in java_native_dbt
                and "recordStopRequestLatency" in java_native_dbt
                and "recordSednaVmMonitorHold" in java_sedna_vm,
                "Java JNI execution, stop latency, or SednaVm monitor-hold instrumentation is missing.")
        require("over-10s" in java_lock_diagnostics
                and "stop-request-to-jni-return" in java_lock_diagnostics
                and "requestStop" in java_lock_smoke
                and "Long.MAX_VALUE" in java_lock_smoke,
                "Java lock diagnostics summary or asynchronous stop smoke is incomplete.")
        require("run_mutex" in native_lock_smoke
                and "shared RAM execution mutex contention" in native_lock_smoke
                and "contention exercised" in native_lock_smoke
                and "instruction_budget" in native_lock_smoke
                and "verify_cross_handle_code_invalidation" in native_lock_smoke
                and "mcrv64_dbt_invalidate_range" in native_lock_smoke,
                "Native lock contention test does not exercise the C API run mutex and shared RAM mutex.")
        require('tasks.register("testNativeDbtLockDiagnostics"' in common_build
                and "mineriscraft.nativeDbt.lockDiagnostics=true" in common_build,
                "Gradle Java lock diagnostics task or opt-in property is missing.")
        require(workflow.count(":common:testNativeDbtLockDiagnostics") >= 2,
                "Cross-platform Windows/Linux jobs must run the Java lock diagnostics smoke.")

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
