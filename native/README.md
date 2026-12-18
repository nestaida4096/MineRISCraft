# RV64 native DBT prototype

This backend is integrated through MineRISCraft's Sedna CPU adapter while
remaining a conservative execution subset. Sedna remains the architectural
reference and automatic fallback for unsupported modes, instructions, devices,
and Native initialization failures.

## Requirements and build

- CMake 3.20+
- C++20 compiler
- LLVM 18+ development package with ORC JIT and native target components

~~~bash
cmake -S native -B native/build -DLLVM_DIR="$(llvm-config-18 --cmakedir)" -DCMAKE_BUILD_TYPE=Release
cmake --build native/build --parallel
ctest --test-dir native/build --output-on-failure
~~~

The equivalent opt-in Gradle task is:

~~~bash
gradle :common:testNativeDbt -PllvmDir="$(llvm-config-18 --cmakedir)"
~~~

### Build-and-test and test-only modes

Use the repository runner to build all Native DBT targets and then run the complete CTest suite:

~~~powershell
powershell -ExecutionPolicy Bypass -File tools/run-native-dbt-tests.ps1
~~~

To run tests only, without invoking CMake build:

~~~powershell
powershell -ExecutionPolicy Bypass -File tools/run-native-dbt-tests.ps1 -TestOnly
~~~

The equivalent Linux commands are:

~~~bash
bash tools/run-native-dbt-tests.sh
bash tools/run-native-dbt-tests.sh --test-only
~~~

Test-only mode requires an already configured build directory and all selected
test executables to exist. The runner checks CTest's test inventory before
execution and fails early when a test executable is missing. It does not run
CMake configure or build. Both modes write a timestamped log in the build
directory. Select a subset with PowerShell -TestRegex or Bash --regex.

The manual GitHub Actions workflow also offers build-and-test and test-only
modes. The CI test-only mode requires an exact CMake build cache previously
verified by a successful build-and-test run for the same source and toolchain.

### Cold ORC/JIT startup stress test

The cold-compilation test is included in the normal CTest suite. To run only
that test after building once:

~~~powershell
powershell -ExecutionPolicy Bypass -File tools/run-native-dbt-tests.ps1 -TestOnly -TestRegex '^rv64-dbt-jit-cold-regions
## Windows x64 build

Use a Visual Studio 2022 x64 developer environment, CMake 3.20+, Java 21, and the LLVM 18 Windows development package. With LLVM installed in its default location:

~~~powershell
$llvmDir = "$env:ProgramFiles\LLVM\lib\cmake\llvm"
cmake -S native -B native/build -A x64 -DCMAKE_BUILD_TYPE=Release "-DLLVM_DIR=$llvmDir"
cmake --build native/build --config Release --parallel
ctest --test-dir native/build -C Release --output-on-failure

# The sibling Sedna checkout must be on feature/mineriscraft-cpu-factory-2.1.0.
.\gradlew.bat :common:testNativeDbtJni :common:testNativeSednaCpu "-PllvmDir=$llvmDir" -PsednaDir=..\sedna

# Identical interpreter and Native workloads; compare statisticsMedianMips.
.\gradlew.bat :common:benchmarkVmParity -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7
.\gradlew.bat :common:benchmarkVmParityNative "-PllvmDir=$llvmDir" -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7 -PnativeBatch=16384
~~~

On Windows/MSVC, CMake defaults to the dynamic MSVC runtime
(`/MD`, with the Debug variant for Debug builds), matching the prebuilt
conda-forge LLVM 22.1.8 package used by the normal Windows build. The configure
log prints the selected runtime.

An opt-in static-CRT experiment is available with
`-DMINERISCRAFT_USE_STATIC_CRT=ON`. This changes all Native DBT targets to
`/MT`; it must only be used with LLVM libraries rebuilt using the same
`/MT` runtime. Do not combine it with the prebuilt conda-forge LLVM package.
See [WINDOWS_STATIC_CRT_EXPERIMENT.md](WINDOWS_STATIC_CRT_EXPERIMENT.md) for
the pinned LLVM source build and validation procedure.

The DBT's process-wide RAM synchronization registry is initialized lazily on
first use rather than during DLL loading. This avoids running C++ STL/CRT
global constructors in the Windows DLL loader path, which is especially
important when the JVM has already loaded its own MSVC runtime DLLs.

Visual Studio multi-configuration builds place the JNI and C ABI DLLs in
`native/build/Release`. For a self-contained Windows x64 release, build the
native DLLs and create the dependency-closed runtime directory:

~~~powershell
.\tools\stage-native-runtime.ps1 -ReleaseDirectory native/build/Release -LlvmBin "$env:CONDA_PREFIX/Library/bin" -OutputDirectory native-dbt-windows-x64
.\gradlew.bat :fabric:remapJar :neoforge:remapJar "-PnativeRuntimeDir=native-dbt-windows-x64" -PsednaDir=..\sedna
~~~

The staging script walks the JNI DLL's PE import dependencies, excludes
Windows API-set and System32 libraries, and resolves non-system DLLs only from
the Native Release output, the explicitly supplied LLVM bin directory, the
matching Visual C++ x64 runtime directory, or an importing DLL's own directory.
It does not search the process PATH. The manifest records AMD64 architecture,
dependency-first load order, dependency source labels, and SHA-256 hashes. Gradle verifies
those hashes and embeds the runtime under
`META-INF/native/windows-x86_64/` in both release JARs.

At runtime, `NativeRuntimeLoader` extracts the verified native libraries to
the instance's `config/mineriscraft/native/<platform>/` cache and loads each
by absolute path, with dependencies loaded before the JNI bridge. A missing
or invalid bundled runtime causes the existing Sedna Interpreter fallback
rather than preventing Minecraft from starting.

When a supported runtime is embedded in the release JAR, Native DBT is selected
automatically on Windows x64 or Linux x86-64. The user does not need to set a
JVM argument or configure a native-library search path. Set
`-Dmineriscraft.nativeDbt=false` to force the Sedna Interpreter; setting it
to `true` explicitly requests Native DBT for development/testing.

The `java.library.path` setting is only used by local developer JNI tests.
The Gradle JNI test task explicitly enables the development loader fallback;
production mod JARs do not require a DLL search-path setting. If the bundled
runtime is absent or fails verification/loading, MineRISCraft logs the failure
and continues with Sedna.

## Linux x64 build

Use a Linux x86-64 host with CMake 3.20+, a C++20 compiler, Java 21,
LLVM 18+ development files, and zlib development files. The cross-platform
manual workflow uses Ubuntu 22.04 as its build baseline and LLVM 22.1.8 from
conda-forge:

```bash
export LLVM_DIR="$(llvm-config --cmakedir)"
cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release -DLLVM_DIR="$LLVM_DIR"
cmake --build native/build --parallel
ctest --test-dir native/build --output-on-failure

sudo apt-get install -y pax-utils patchelf
bash tools/stage-native-runtime.sh native/build native-dbt-runtimes/linux-x86_64
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes/linux-x86_64 -PsednaDir=../sedna
```

The Linux staging script resolves the ELF dependency tree, includes the
MineRISCraft C ABI and non-system LLVM/runtime shared libraries, verifies
x86-64 ELF files, records dependency-first order and SHA-256 hashes, and sets
an `$ORIGIN` runtime search path on staged ELF libraries. Distribution-provided
glibc and other system libraries are intentionally not bundled. The shipped
Linux runtime therefore requires a compatible glibc baseline; CI builds it
on Ubuntu 22.04 rather than assuming every Linux distribution has LLVM or the
same C runtime.

## One JAR for Windows and Linux

Build/stage each platform independently, then point Gradle at the parent
directory containing both platform subdirectories:

```text
native-dbt-runtimes/
  windows-x86_64/native-runtime.properties
  linux-x86_64/native-runtime.properties
```

```bash
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes -PsednaDir=../sedna
```

The resulting Fabric and NeoForge JARs contain both
`META-INF/native/windows-x86_64/` and `META-INF/native/linux-x86_64/`.
At runtime, the shared Java loader selects only the host's matching directory.
The workflow `.github/workflows/native-dbt-cross-platform.yml` builds,
tests, benchmarks, packages, and smoke-tests both host platforms. It can be
started manually with `workflow_dispatch` and also runs on pushes to
`experiment/windows-native-dbt-static-crt`.

## Benchmarks

~~~bash
native/build/rv64-dbt-benchmark 100000000 1000000000 250000
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --compressed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --mixed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --trace
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --region
native/build/rv64-dbt-benchmark 1000000 10000000 250000 --memory
native/build/rv64-dbt-benchmark 1000005 10000005 249990 --m
~~~

The --compressed workload repeatedly executes three RV64C C.ADDI instructions
and a compressed backward jump. Its final register state is checked against an
independent scalar reference, providing a direct compressed-instruction throughput
measurement alongside the 32-bit workloads.

The --m workload repeatedly executes all 13 RV64M multiply/divide/remainder
operations (including signed/unsigned high multiply and the W variants) in a
single loop. Its result registers are checked against an independent scalar
reference; the workload is intended to measure M-extension-heavy execution.

The --region workload has three guest blocks, a conditional diamond and a loop.
It is specifically intended to verify direct edges between cached blocks and
register-value merging at the loop header. It compares the final architectural
state against an independent scalar reference.

The --memory workload repeatedly executes ADDI, SD, and LD against a data word,
then validates both the architectural registers and the final little-endian RAM
value. It exercises width-specific memory lowering and the store reservation path.

Translation and warm-up are excluded from the measured interval. Native region
execution and retirement accounting are included. The linear --trace workload
is an optimizer stress case: LLVM can combine repeated additions, so its MIPS
result is not a measure of one host operation per guest instruction. Synthetic
MIPS results do not establish Linux or Minecraft workload performance.

## Translation and execution model

- Guest blocks are decoded and cached by guest PC.
- All cached blocks are emitted into one LLVM function as a control-flow graph.
- Known branch targets and fallthroughs are direct LLVM basic-block edges.
- Guest integer registers and the local PC/retired counters are represented by
  allocas that the selected LLVM optimization pipeline can promote to SSA values
  and PHI nodes across block boundaries and loops.
- Benchmark tuning is opt-in through `MINE_RV64_DBT_OPT_LEVEL=O1|O2`,
  `MINE_RV64_DBT_REGION_BLOCKS=1..256`, and
  `MINE_RV64_DBT_MAX_CACHED_REGIONS=1..1024`. Defaults remain O1, 16 blocks,
  and 16 cached regions. The benchmark prints active settings, region builds,
  and cache size; keep warmup, measurement, and batch arguments identical when comparing.
- Set `MINE_RV64_DBT_TIMING=1` to report native execution, region construction,
  LLVM optimization, ORC add/lookup, RAM-lock wait, invalidation, cache-hit/miss,
  and LRU-eviction metrics. `MINE_RV64_DBT_TIMING_INTERVAL` controls the report
  interval in native run calls (default 1).
- CpuState is committed only at region exits: instruction budget, host stop
  request, or a transfer to an untranslated guest PC.
- A guard runs before every guest instruction. A budget may end inside a
  translation block without executing past the requested count.
- Host stop requests are polled with acquire atomic loads at guest instruction
  boundaries. Use request_stop and clear_stop; do not write the flag from
  another thread directly.
- Rebuilding a region uses an ORC resource tracker and releases the previous
  region's JIT resources rather than retaining every dispatcher generation.

CPU guest stores now leave the generated region at the exact instruction boundary. After the JIT function returns, the engine checks the written physical RAM range against cached instruction bytes and invalidates overlapping blocks before translating again. Data-only stores preserve the current region. This handles self-modifying code performed by translated CPU stores; external host writes, firmware loads, debugger writes, and DMA/device writes still require invalidate_range(address, size) or invalidate_all() from the memory-bus/JNI adapter.

## Current ISA and platform boundaries

Implemented translation subset: FENCE (host sequentially consistent safe point) and FENCE.I (safe point that invalidates all cached translations), RV64I integer register/immediate ALU
operations (including SLT/SLTU and immediate variants), 32-bit word operations
(ADDIW, SLLIW, SRLIW, SRAIW, ADDW, SUBW, SLLW, SRLW, SRAW), RV64M multiply/
divide/remainder operations (MUL, MULH, MULHSU, MULHU, DIV/DIVU, REM/REMU
and the W variants), LUI, AUIPC, JAL, JALR, conditional branches (BEQ, BNE,
BLT, BGE, BLTU, BGEU), and integer loads/stores (LB, LH, LW, LD, LBU, LHU,
LWU, SB, SH, SW, SD). Data accesses are little-endian and currently restricted to the
configured contiguous RAM window; MMIO and page translation are not supported.
Out-of-range loads/stores return precise load/store access-fault exits. Atomic operations require natural alignment and return precise store/AMO alignment or access faults. RV64A word/doubleword LR/SC and AMOs are implemented through serialized host safe points. RV64C integer compressed instructions are decompressed to canonical RV64I operations, with mixed 16/32-bit fetch, IALIGN=16, original-length PC/link accounting, and precise compressed illegal-instruction/EBREAK metadata. Floating-point compressed encodings remain unsupported because F/D are not implemented. CSR, privileged instructions, MMU, architectural
interrupt/trap entry, and device access are not yet implemented.
Illegal encodings, instruction access faults and instruction address
misalignment also produce precise exception exits; privilege/MMU trap entry
remains a platform responsibility.

A host stop request provides a precise instruction-boundary exit so the VM
scheduler can arbitrate an interrupt or stop. It is not itself architectural
RISC-V interrupt delivery. Privileged trap state and exception delegation must
be implemented by the platform integration before this engine can boot Linux.

## IR and machine-code inspection

~~~bash
mkdir -p native/build/jit-dump
MINE_RV64_DBT_DUMP_DIR="$PWD/native/build/jit-dump" native/build/rv64-dbt-benchmark 1000000 10000000 250000 --region
/usr/lib/llvm-18/bin/llvm-objdump -d --demangle --no-show-raw-insn native/build/jit-dump/*.o
~~~

The dump contains pre- and post-optimization region IR plus the ORC-generated
host object. For the region workload, inspect the optimized IR for PHI nodes
and the disassembly for direct branches between guest blocks. A region may
still spill values under host register pressure; SSA continuity does not mean
every guest register remains in a physical host register at all times.

## Minecraft integration preparation

See [INTEGRATION.md](INTEGRATION.md) for the C ABI/JNI boundary, memory
coherency contract, scheduler/interrupt handoff, native-library packaging, and
the staged Sedna fallback strategy. A supported Windows x64 or Linux x86-64 runtime bundled
in a release JAR is selected automatically on Windows x64 and Linux x86-64;
unsupported execution stays on Sedna.


## JNI adapter

CMake also builds `libmineriscraft_rv64_dbt_jni`, a JNI adapter over the C ABI.
The Java owner is `common/src/main/java/net/nestaida/mineriscraft/vm/NativeRv64Dbt.java`.
It accepts either a writable direct `ByteBuffer` or Sedna's
`PhysicalMemory` native allocation and retains the owning object for the
lifetime of the native handle. The caller must not mutate RAM concurrently
with `run()`; external writes require code-range or full invalidation. A stop
request may be issued from another thread. The owner must be closed only after
all execution has stopped.

The Java owner is integrated through the `NativeR5Cpu` adapter. When a
supported Windows x64 or Linux x86-64 runtime is bundled in the release JAR,
Native is selected automatically. Set `-Dmineriscraft.nativeDbt=false` before VM construction to
force the Sedna Interpreter. If extraction, hash verification, JNI loading, or
the Native execution contract fails, the adapter falls back to Sedna.

The current adapter intentionally accelerates only RV64 M-mode with MPRV
clear, using one contiguous RAM allocation beginning at `0x80000000`.
S-mode/U-mode, Sv39, MMIO, interrupts, traps, and unsupported instructions
remain under Sedna's architectural ownership. Consequently, a successful
Windows DLL/JNI build and an M-mode microbenchmark do not prove that a
S-mode UEFI Shell workload is accelerated. Confirm non-zero
`nativeRuns` and `nativeInstructionsRetired` in the benchmark/runtime
metrics before claiming Native execution.

~~~

On Linux:

~~~bash
bash tools/run-native-dbt-tests.sh --test-only --regex '^rv64-dbt-jit-cold-regions
## Windows x64 build

Use a Visual Studio 2022 x64 developer environment, CMake 3.20+, Java 21, and the LLVM 18 Windows development package. With LLVM installed in its default location:

~~~powershell
$llvmDir = "$env:ProgramFiles\LLVM\lib\cmake\llvm"
cmake -S native -B native/build -A x64 -DCMAKE_BUILD_TYPE=Release "-DLLVM_DIR=$llvmDir"
cmake --build native/build --config Release --parallel
ctest --test-dir native/build -C Release --output-on-failure

# The sibling Sedna checkout must be on feature/mineriscraft-cpu-factory-2.1.0.
.\gradlew.bat :common:testNativeDbtJni :common:testNativeSednaCpu "-PllvmDir=$llvmDir" -PsednaDir=..\sedna

# Identical interpreter and Native workloads; compare statisticsMedianMips.
.\gradlew.bat :common:benchmarkVmParity -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7
.\gradlew.bat :common:benchmarkVmParityNative "-PllvmDir=$llvmDir" -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7 -PnativeBatch=16384
~~~

On Windows/MSVC, CMake defaults to the dynamic MSVC runtime
(`/MD`, with the Debug variant for Debug builds), matching the prebuilt
conda-forge LLVM 22.1.8 package used by the normal Windows build. The configure
log prints the selected runtime.

An opt-in static-CRT experiment is available with
`-DMINERISCRAFT_USE_STATIC_CRT=ON`. This changes all Native DBT targets to
`/MT`; it must only be used with LLVM libraries rebuilt using the same
`/MT` runtime. Do not combine it with the prebuilt conda-forge LLVM package.
See [WINDOWS_STATIC_CRT_EXPERIMENT.md](WINDOWS_STATIC_CRT_EXPERIMENT.md) for
the pinned LLVM source build and validation procedure.

The DBT's process-wide RAM synchronization registry is initialized lazily on
first use rather than during DLL loading. This avoids running C++ STL/CRT
global constructors in the Windows DLL loader path, which is especially
important when the JVM has already loaded its own MSVC runtime DLLs.

Visual Studio multi-configuration builds place the JNI and C ABI DLLs in
`native/build/Release`. For a self-contained Windows x64 release, build the
native DLLs and create the dependency-closed runtime directory:

~~~powershell
.\tools\stage-native-runtime.ps1 -ReleaseDirectory native/build/Release -LlvmBin "$env:CONDA_PREFIX/Library/bin" -OutputDirectory native-dbt-windows-x64
.\gradlew.bat :fabric:remapJar :neoforge:remapJar "-PnativeRuntimeDir=native-dbt-windows-x64" -PsednaDir=..\sedna
~~~

The staging script walks the JNI DLL's PE import dependencies, excludes
Windows API-set and System32 libraries, and resolves non-system DLLs only from
the Native Release output, the explicitly supplied LLVM bin directory, the
matching Visual C++ x64 runtime directory, or an importing DLL's own directory.
It does not search the process PATH. The manifest records AMD64 architecture,
dependency-first load order, dependency source labels, and SHA-256 hashes. Gradle verifies
those hashes and embeds the runtime under
`META-INF/native/windows-x86_64/` in both release JARs.

At runtime, `NativeRuntimeLoader` extracts the verified native libraries to
the instance's `config/mineriscraft/native/<platform>/` cache and loads each
by absolute path, with dependencies loaded before the JNI bridge. A missing
or invalid bundled runtime causes the existing Sedna Interpreter fallback
rather than preventing Minecraft from starting.

When a supported runtime is embedded in the release JAR, Native DBT is selected
automatically on Windows x64 or Linux x86-64. The user does not need to set a
JVM argument or configure a native-library search path. Set
`-Dmineriscraft.nativeDbt=false` to force the Sedna Interpreter; setting it
to `true` explicitly requests Native DBT for development/testing.

The `java.library.path` setting is only used by local developer JNI tests.
The Gradle JNI test task explicitly enables the development loader fallback;
production mod JARs do not require a DLL search-path setting. If the bundled
runtime is absent or fails verification/loading, MineRISCraft logs the failure
and continues with Sedna.

## Linux x64 build

Use a Linux x86-64 host with CMake 3.20+, a C++20 compiler, Java 21,
LLVM 18+ development files, and zlib development files. The cross-platform
manual workflow uses Ubuntu 22.04 as its build baseline and LLVM 22.1.8 from
conda-forge:

```bash
export LLVM_DIR="$(llvm-config --cmakedir)"
cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release -DLLVM_DIR="$LLVM_DIR"
cmake --build native/build --parallel
ctest --test-dir native/build --output-on-failure

sudo apt-get install -y pax-utils patchelf
bash tools/stage-native-runtime.sh native/build native-dbt-runtimes/linux-x86_64
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes/linux-x86_64 -PsednaDir=../sedna
```

The Linux staging script resolves the ELF dependency tree, includes the
MineRISCraft C ABI and non-system LLVM/runtime shared libraries, verifies
x86-64 ELF files, records dependency-first order and SHA-256 hashes, and sets
an `$ORIGIN` runtime search path on staged ELF libraries. Distribution-provided
glibc and other system libraries are intentionally not bundled. The shipped
Linux runtime therefore requires a compatible glibc baseline; CI builds it
on Ubuntu 22.04 rather than assuming every Linux distribution has LLVM or the
same C runtime.

## One JAR for Windows and Linux

Build/stage each platform independently, then point Gradle at the parent
directory containing both platform subdirectories:

```text
native-dbt-runtimes/
  windows-x86_64/native-runtime.properties
  linux-x86_64/native-runtime.properties
```

```bash
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes -PsednaDir=../sedna
```

The resulting Fabric and NeoForge JARs contain both
`META-INF/native/windows-x86_64/` and `META-INF/native/linux-x86_64/`.
At runtime, the shared Java loader selects only the host's matching directory.
The workflow `.github/workflows/native-dbt-cross-platform.yml` builds,
tests, benchmarks, packages, and smoke-tests both host platforms. It can be
started manually with `workflow_dispatch` and also runs on pushes to
`experiment/windows-native-dbt-static-crt`.

## Benchmarks

~~~bash
native/build/rv64-dbt-benchmark 100000000 1000000000 250000
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --compressed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --mixed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --trace
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --region
native/build/rv64-dbt-benchmark 1000000 10000000 250000 --memory
native/build/rv64-dbt-benchmark 1000005 10000005 249990 --m
~~~

The --compressed workload repeatedly executes three RV64C C.ADDI instructions
and a compressed backward jump. Its final register state is checked against an
independent scalar reference, providing a direct compressed-instruction throughput
measurement alongside the 32-bit workloads.

The --m workload repeatedly executes all 13 RV64M multiply/divide/remainder
operations (including signed/unsigned high multiply and the W variants) in a
single loop. Its result registers are checked against an independent scalar
reference; the workload is intended to measure M-extension-heavy execution.

The --region workload has three guest blocks, a conditional diamond and a loop.
It is specifically intended to verify direct edges between cached blocks and
register-value merging at the loop header. It compares the final architectural
state against an independent scalar reference.

The --memory workload repeatedly executes ADDI, SD, and LD against a data word,
then validates both the architectural registers and the final little-endian RAM
value. It exercises width-specific memory lowering and the store reservation path.

Translation and warm-up are excluded from the measured interval. Native region
execution and retirement accounting are included. The linear --trace workload
is an optimizer stress case: LLVM can combine repeated additions, so its MIPS
result is not a measure of one host operation per guest instruction. Synthetic
MIPS results do not establish Linux or Minecraft workload performance.

## Translation and execution model

- Guest blocks are decoded and cached by guest PC.
- All cached blocks are emitted into one LLVM function as a control-flow graph.
- Known branch targets and fallthroughs are direct LLVM basic-block edges.
- Guest integer registers and the local PC/retired counters are represented by
  allocas that the selected LLVM optimization pipeline can promote to SSA values
  and PHI nodes across block boundaries and loops.
- Benchmark tuning is opt-in through `MINE_RV64_DBT_OPT_LEVEL=O1|O2`,
  `MINE_RV64_DBT_REGION_BLOCKS=1..256`, and
  `MINE_RV64_DBT_MAX_CACHED_REGIONS=1..1024`. Defaults remain O1, 16 blocks,
  and 16 cached regions. The benchmark prints active settings, region builds,
  and cache size; keep warmup, measurement, and batch arguments identical when comparing.
- Set `MINE_RV64_DBT_TIMING=1` to report native execution, region construction,
  LLVM optimization, ORC add/lookup, RAM-lock wait, invalidation, cache-hit/miss,
  and LRU-eviction metrics. `MINE_RV64_DBT_TIMING_INTERVAL` controls the report
  interval in native run calls (default 1).
- CpuState is committed only at region exits: instruction budget, host stop
  request, or a transfer to an untranslated guest PC.
- A guard runs before every guest instruction. A budget may end inside a
  translation block without executing past the requested count.
- Host stop requests are polled with acquire atomic loads at guest instruction
  boundaries. Use request_stop and clear_stop; do not write the flag from
  another thread directly.
- Rebuilding a region uses an ORC resource tracker and releases the previous
  region's JIT resources rather than retaining every dispatcher generation.

CPU guest stores now leave the generated region at the exact instruction boundary. After the JIT function returns, the engine checks the written physical RAM range against cached instruction bytes and invalidates overlapping blocks before translating again. Data-only stores preserve the current region. This handles self-modifying code performed by translated CPU stores; external host writes, firmware loads, debugger writes, and DMA/device writes still require invalidate_range(address, size) or invalidate_all() from the memory-bus/JNI adapter.

## Current ISA and platform boundaries

Implemented translation subset: FENCE (host sequentially consistent safe point) and FENCE.I (safe point that invalidates all cached translations), RV64I integer register/immediate ALU
operations (including SLT/SLTU and immediate variants), 32-bit word operations
(ADDIW, SLLIW, SRLIW, SRAIW, ADDW, SUBW, SLLW, SRLW, SRAW), RV64M multiply/
divide/remainder operations (MUL, MULH, MULHSU, MULHU, DIV/DIVU, REM/REMU
and the W variants), LUI, AUIPC, JAL, JALR, conditional branches (BEQ, BNE,
BLT, BGE, BLTU, BGEU), and integer loads/stores (LB, LH, LW, LD, LBU, LHU,
LWU, SB, SH, SW, SD). Data accesses are little-endian and currently restricted to the
configured contiguous RAM window; MMIO and page translation are not supported.
Out-of-range loads/stores return precise load/store access-fault exits. Atomic operations require natural alignment and return precise store/AMO alignment or access faults. RV64A word/doubleword LR/SC and AMOs are implemented through serialized host safe points. RV64C integer compressed instructions are decompressed to canonical RV64I operations, with mixed 16/32-bit fetch, IALIGN=16, original-length PC/link accounting, and precise compressed illegal-instruction/EBREAK metadata. Floating-point compressed encodings remain unsupported because F/D are not implemented. CSR, privileged instructions, MMU, architectural
interrupt/trap entry, and device access are not yet implemented.
Illegal encodings, instruction access faults and instruction address
misalignment also produce precise exception exits; privilege/MMU trap entry
remains a platform responsibility.

A host stop request provides a precise instruction-boundary exit so the VM
scheduler can arbitrate an interrupt or stop. It is not itself architectural
RISC-V interrupt delivery. Privileged trap state and exception delegation must
be implemented by the platform integration before this engine can boot Linux.

## IR and machine-code inspection

~~~bash
mkdir -p native/build/jit-dump
MINE_RV64_DBT_DUMP_DIR="$PWD/native/build/jit-dump" native/build/rv64-dbt-benchmark 1000000 10000000 250000 --region
/usr/lib/llvm-18/bin/llvm-objdump -d --demangle --no-show-raw-insn native/build/jit-dump/*.o
~~~

The dump contains pre- and post-optimization region IR plus the ORC-generated
host object. For the region workload, inspect the optimized IR for PHI nodes
and the disassembly for direct branches between guest blocks. A region may
still spill values under host register pressure; SSA continuity does not mean
every guest register remains in a physical host register at all times.

## Minecraft integration preparation

See [INTEGRATION.md](INTEGRATION.md) for the C ABI/JNI boundary, memory
coherency contract, scheduler/interrupt handoff, native-library packaging, and
the staged Sedna fallback strategy. A supported Windows x64 or Linux x86-64 runtime bundled
in a release JAR is selected automatically on Windows x64 and Linux x86-64;
unsupported execution stays on Sedna.


## JNI adapter

CMake also builds `libmineriscraft_rv64_dbt_jni`, a JNI adapter over the C ABI.
The Java owner is `common/src/main/java/net/nestaida/mineriscraft/vm/NativeRv64Dbt.java`.
It accepts either a writable direct `ByteBuffer` or Sedna's
`PhysicalMemory` native allocation and retains the owning object for the
lifetime of the native handle. The caller must not mutate RAM concurrently
with `run()`; external writes require code-range or full invalidation. A stop
request may be issued from another thread. The owner must be closed only after
all execution has stopped.

The Java owner is integrated through the `NativeR5Cpu` adapter. When a
supported Windows x64 or Linux x86-64 runtime is bundled in the release JAR,
Native is selected automatically. Set `-Dmineriscraft.nativeDbt=false` before VM construction to
force the Sedna Interpreter. If extraction, hash verification, JNI loading, or
the Native execution contract fails, the adapter falls back to Sedna.

The current adapter intentionally accelerates only RV64 M-mode with MPRV
clear, using one contiguous RAM allocation beginning at `0x80000000`.
S-mode/U-mode, Sv39, MMIO, interrupts, traps, and unsupported instructions
remain under Sedna's architectural ownership. Consequently, a successful
Windows DLL/JNI build and an M-mode microbenchmark do not prove that a
S-mode UEFI Shell workload is accelerated. Confirm non-zero
`nativeRuns` and `nativeInstructionsRetired` in the benchmark/runtime
metrics before claiming Native execution.

~~~

This test executes one synthetic RV64 program that forces 35 new ORC regions
to be materialized, with 16 basic blocks per region and a mixed 35-instruction
body per block (32 ALU instructions, one store, one load, and one jump). It
retires 19,600 guest instructions in one Rv64Dbt::run call, then sends 544
non-overlapping external code-invalidation notifications and resumes through
a cached region. CTest sets O1, 16 blocks per region, and a 128-region cache
to match the reported VM configuration. Verbose output includes region-build,
optimization, ORC lookup, code-generation, linking, finalization, and
invalidation timings. This reproduces the cold multi-region JIT workload
shape without Minecraft, Sedna, VM devices, or JNI; it is not an exact replay
of the guest firmware instruction stream.

## Windows x64 build

Use a Visual Studio 2022 x64 developer environment, CMake 3.20+, Java 21, and the LLVM 18 Windows development package. With LLVM installed in its default location:

~~~powershell
$llvmDir = "$env:ProgramFiles\LLVM\lib\cmake\llvm"
cmake -S native -B native/build -A x64 -DCMAKE_BUILD_TYPE=Release "-DLLVM_DIR=$llvmDir"
cmake --build native/build --config Release --parallel
ctest --test-dir native/build -C Release --output-on-failure

# The sibling Sedna checkout must be on feature/mineriscraft-cpu-factory-2.1.0.
.\gradlew.bat :common:testNativeDbtJni :common:testNativeSednaCpu "-PllvmDir=$llvmDir" -PsednaDir=..\sedna

# Identical interpreter and Native workloads; compare statisticsMedianMips.
.\gradlew.bat :common:benchmarkVmParity -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7
.\gradlew.bat :common:benchmarkVmParityNative "-PllvmDir=$llvmDir" -PbenchmarkPath=--mod-runtime -PbenchmarkWorkload=--integer -PbenchmarkWarmup=1000000 -PbenchmarkInstructions=10000000 -PbenchmarkBatch=250000 -PbenchmarkSamples=7 -PnativeBatch=16384
~~~

On Windows/MSVC, CMake defaults to the dynamic MSVC runtime
(`/MD`, with the Debug variant for Debug builds), matching the prebuilt
conda-forge LLVM 22.1.8 package used by the normal Windows build. The configure
log prints the selected runtime.

An opt-in static-CRT experiment is available with
`-DMINERISCRAFT_USE_STATIC_CRT=ON`. This changes all Native DBT targets to
`/MT`; it must only be used with LLVM libraries rebuilt using the same
`/MT` runtime. Do not combine it with the prebuilt conda-forge LLVM package.
See [WINDOWS_STATIC_CRT_EXPERIMENT.md](WINDOWS_STATIC_CRT_EXPERIMENT.md) for
the pinned LLVM source build and validation procedure.

The DBT's process-wide RAM synchronization registry is initialized lazily on
first use rather than during DLL loading. This avoids running C++ STL/CRT
global constructors in the Windows DLL loader path, which is especially
important when the JVM has already loaded its own MSVC runtime DLLs.

Visual Studio multi-configuration builds place the JNI and C ABI DLLs in
`native/build/Release`. For a self-contained Windows x64 release, build the
native DLLs and create the dependency-closed runtime directory:

~~~powershell
.\tools\stage-native-runtime.ps1 -ReleaseDirectory native/build/Release -LlvmBin "$env:CONDA_PREFIX/Library/bin" -OutputDirectory native-dbt-windows-x64
.\gradlew.bat :fabric:remapJar :neoforge:remapJar "-PnativeRuntimeDir=native-dbt-windows-x64" -PsednaDir=..\sedna
~~~

The staging script walks the JNI DLL's PE import dependencies, excludes
Windows API-set and System32 libraries, and resolves non-system DLLs only from
the Native Release output, the explicitly supplied LLVM bin directory, the
matching Visual C++ x64 runtime directory, or an importing DLL's own directory.
It does not search the process PATH. The manifest records AMD64 architecture,
dependency-first load order, dependency source labels, and SHA-256 hashes. Gradle verifies
those hashes and embeds the runtime under
`META-INF/native/windows-x86_64/` in both release JARs.

At runtime, `NativeRuntimeLoader` extracts the verified native libraries to
the instance's `config/mineriscraft/native/<platform>/` cache and loads each
by absolute path, with dependencies loaded before the JNI bridge. A missing
or invalid bundled runtime causes the existing Sedna Interpreter fallback
rather than preventing Minecraft from starting.

When a supported runtime is embedded in the release JAR, Native DBT is selected
automatically on Windows x64 or Linux x86-64. The user does not need to set a
JVM argument or configure a native-library search path. Set
`-Dmineriscraft.nativeDbt=false` to force the Sedna Interpreter; setting it
to `true` explicitly requests Native DBT for development/testing.

The `java.library.path` setting is only used by local developer JNI tests.
The Gradle JNI test task explicitly enables the development loader fallback;
production mod JARs do not require a DLL search-path setting. If the bundled
runtime is absent or fails verification/loading, MineRISCraft logs the failure
and continues with Sedna.

## Linux x64 build

Use a Linux x86-64 host with CMake 3.20+, a C++20 compiler, Java 21,
LLVM 18+ development files, and zlib development files. The cross-platform
manual workflow uses Ubuntu 22.04 as its build baseline and LLVM 22.1.8 from
conda-forge:

```bash
export LLVM_DIR="$(llvm-config --cmakedir)"
cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release -DLLVM_DIR="$LLVM_DIR"
cmake --build native/build --parallel
ctest --test-dir native/build --output-on-failure

sudo apt-get install -y pax-utils patchelf
bash tools/stage-native-runtime.sh native/build native-dbt-runtimes/linux-x86_64
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes/linux-x86_64 -PsednaDir=../sedna
```

The Linux staging script resolves the ELF dependency tree, includes the
MineRISCraft C ABI and non-system LLVM/runtime shared libraries, verifies
x86-64 ELF files, records dependency-first order and SHA-256 hashes, and sets
an `$ORIGIN` runtime search path on staged ELF libraries. Distribution-provided
glibc and other system libraries are intentionally not bundled. The shipped
Linux runtime therefore requires a compatible glibc baseline; CI builds it
on Ubuntu 22.04 rather than assuming every Linux distribution has LLVM or the
same C runtime.

## One JAR for Windows and Linux

Build/stage each platform independently, then point Gradle at the parent
directory containing both platform subdirectories:

```text
native-dbt-runtimes/
  windows-x86_64/native-runtime.properties
  linux-x86_64/native-runtime.properties
```

```bash
./gradlew :fabric:remapJar :neoforge:remapJar \
  -PnativeRuntimeDir=native-dbt-runtimes -PsednaDir=../sedna
```

The resulting Fabric and NeoForge JARs contain both
`META-INF/native/windows-x86_64/` and `META-INF/native/linux-x86_64/`.
At runtime, the shared Java loader selects only the host's matching directory.
The workflow `.github/workflows/native-dbt-cross-platform.yml` builds,
tests, benchmarks, packages, and smoke-tests both host platforms. It can be
started manually with `workflow_dispatch` and also runs on pushes to
`experiment/windows-native-dbt-static-crt`.

## Benchmarks

~~~bash
native/build/rv64-dbt-benchmark 100000000 1000000000 250000
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --compressed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --mixed
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --trace
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --region
native/build/rv64-dbt-benchmark 1000000 10000000 250000 --memory
native/build/rv64-dbt-benchmark 1000005 10000005 249990 --m
~~~

The --compressed workload repeatedly executes three RV64C C.ADDI instructions
and a compressed backward jump. Its final register state is checked against an
independent scalar reference, providing a direct compressed-instruction throughput
measurement alongside the 32-bit workloads.

The --m workload repeatedly executes all 13 RV64M multiply/divide/remainder
operations (including signed/unsigned high multiply and the W variants) in a
single loop. Its result registers are checked against an independent scalar
reference; the workload is intended to measure M-extension-heavy execution.

The --region workload has three guest blocks, a conditional diamond and a loop.
It is specifically intended to verify direct edges between cached blocks and
register-value merging at the loop header. It compares the final architectural
state against an independent scalar reference.

The --memory workload repeatedly executes ADDI, SD, and LD against a data word,
then validates both the architectural registers and the final little-endian RAM
value. It exercises width-specific memory lowering and the store reservation path.

Translation and warm-up are excluded from the measured interval. Native region
execution and retirement accounting are included. The linear --trace workload
is an optimizer stress case: LLVM can combine repeated additions, so its MIPS
result is not a measure of one host operation per guest instruction. Synthetic
MIPS results do not establish Linux or Minecraft workload performance.

## Translation and execution model

- Guest blocks are decoded and cached by guest PC.
- All cached blocks are emitted into one LLVM function as a control-flow graph.
- Known branch targets and fallthroughs are direct LLVM basic-block edges.
- Guest integer registers and the local PC/retired counters are represented by
  allocas that the selected LLVM optimization pipeline can promote to SSA values
  and PHI nodes across block boundaries and loops.
- Benchmark tuning is opt-in through `MINE_RV64_DBT_OPT_LEVEL=O1|O2`,
  `MINE_RV64_DBT_REGION_BLOCKS=1..256`, and
  `MINE_RV64_DBT_MAX_CACHED_REGIONS=1..1024`. Defaults remain O1, 16 blocks,
  and 16 cached regions. The benchmark prints active settings, region builds,
  and cache size; keep warmup, measurement, and batch arguments identical when comparing.
- Set `MINE_RV64_DBT_TIMING=1` to report native execution, region construction,
  LLVM optimization, ORC add/lookup, RAM-lock wait, invalidation, cache-hit/miss,
  and LRU-eviction metrics. `MINE_RV64_DBT_TIMING_INTERVAL` controls the report
  interval in native run calls (default 1).
- CpuState is committed only at region exits: instruction budget, host stop
  request, or a transfer to an untranslated guest PC.
- A guard runs before every guest instruction. A budget may end inside a
  translation block without executing past the requested count.
- Host stop requests are polled with acquire atomic loads at guest instruction
  boundaries. Use request_stop and clear_stop; do not write the flag from
  another thread directly.
- Rebuilding a region uses an ORC resource tracker and releases the previous
  region's JIT resources rather than retaining every dispatcher generation.

CPU guest stores now leave the generated region at the exact instruction boundary. After the JIT function returns, the engine checks the written physical RAM range against cached instruction bytes and invalidates overlapping blocks before translating again. Data-only stores preserve the current region. This handles self-modifying code performed by translated CPU stores; external host writes, firmware loads, debugger writes, and DMA/device writes still require invalidate_range(address, size) or invalidate_all() from the memory-bus/JNI adapter.

## Current ISA and platform boundaries

Implemented translation subset: FENCE (host sequentially consistent safe point) and FENCE.I (safe point that invalidates all cached translations), RV64I integer register/immediate ALU
operations (including SLT/SLTU and immediate variants), 32-bit word operations
(ADDIW, SLLIW, SRLIW, SRAIW, ADDW, SUBW, SLLW, SRLW, SRAW), RV64M multiply/
divide/remainder operations (MUL, MULH, MULHSU, MULHU, DIV/DIVU, REM/REMU
and the W variants), LUI, AUIPC, JAL, JALR, conditional branches (BEQ, BNE,
BLT, BGE, BLTU, BGEU), and integer loads/stores (LB, LH, LW, LD, LBU, LHU,
LWU, SB, SH, SW, SD). Data accesses are little-endian and currently restricted to the
configured contiguous RAM window; MMIO and page translation are not supported.
Out-of-range loads/stores return precise load/store access-fault exits. Atomic operations require natural alignment and return precise store/AMO alignment or access faults. RV64A word/doubleword LR/SC and AMOs are implemented through serialized host safe points. RV64C integer compressed instructions are decompressed to canonical RV64I operations, with mixed 16/32-bit fetch, IALIGN=16, original-length PC/link accounting, and precise compressed illegal-instruction/EBREAK metadata. Floating-point compressed encodings remain unsupported because F/D are not implemented. CSR, privileged instructions, MMU, architectural
interrupt/trap entry, and device access are not yet implemented.
Illegal encodings, instruction access faults and instruction address
misalignment also produce precise exception exits; privilege/MMU trap entry
remains a platform responsibility.

A host stop request provides a precise instruction-boundary exit so the VM
scheduler can arbitrate an interrupt or stop. It is not itself architectural
RISC-V interrupt delivery. Privileged trap state and exception delegation must
be implemented by the platform integration before this engine can boot Linux.

## IR and machine-code inspection

~~~bash
mkdir -p native/build/jit-dump
MINE_RV64_DBT_DUMP_DIR="$PWD/native/build/jit-dump" native/build/rv64-dbt-benchmark 1000000 10000000 250000 --region
/usr/lib/llvm-18/bin/llvm-objdump -d --demangle --no-show-raw-insn native/build/jit-dump/*.o
~~~

The dump contains pre- and post-optimization region IR plus the ORC-generated
host object. For the region workload, inspect the optimized IR for PHI nodes
and the disassembly for direct branches between guest blocks. A region may
still spill values under host register pressure; SSA continuity does not mean
every guest register remains in a physical host register at all times.

## Minecraft integration preparation

See [INTEGRATION.md](INTEGRATION.md) for the C ABI/JNI boundary, memory
coherency contract, scheduler/interrupt handoff, native-library packaging, and
the staged Sedna fallback strategy. A supported Windows x64 or Linux x86-64 runtime bundled
in a release JAR is selected automatically on Windows x64 and Linux x86-64;
unsupported execution stays on Sedna.


## JNI adapter

CMake also builds `libmineriscraft_rv64_dbt_jni`, a JNI adapter over the C ABI.
The Java owner is `common/src/main/java/net/nestaida/mineriscraft/vm/NativeRv64Dbt.java`.
It accepts either a writable direct `ByteBuffer` or Sedna's
`PhysicalMemory` native allocation and retains the owning object for the
lifetime of the native handle. The caller must not mutate RAM concurrently
with `run()`; external writes require code-range or full invalidation. A stop
request may be issued from another thread. The owner must be closed only after
all execution has stopped.

The Java owner is integrated through the `NativeR5Cpu` adapter. When a
supported Windows x64 or Linux x86-64 runtime is bundled in the release JAR,
Native is selected automatically. Set `-Dmineriscraft.nativeDbt=false` before VM construction to
force the Sedna Interpreter. If extraction, hash verification, JNI loading, or
the Native execution contract fails, the adapter falls back to Sedna.

The current adapter intentionally accelerates only RV64 M-mode with MPRV
clear, using one contiguous RAM allocation beginning at `0x80000000`.
S-mode/U-mode, Sv39, MMIO, interrupts, traps, and unsupported instructions
remain under Sedna's architectural ownership. Consequently, a successful
Windows DLL/JNI build and an M-mode microbenchmark do not prove that a
S-mode UEFI Shell workload is accelerated. Confirm non-zero
`nativeRuns` and `nativeInstructionsRetired` in the benchmark/runtime
metrics before claiming Native execution.
