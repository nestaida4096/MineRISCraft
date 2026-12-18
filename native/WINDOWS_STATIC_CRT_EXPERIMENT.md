# Windows static CRT experiment

This is an opt-in experiment for the Windows Native DBT runtime. It is not the
default build configuration and must not be used to produce a release until
the native tests and an actual PrismLauncher run pass.

## Why this experiment rebuilds LLVM

The current conda-forge LLVM 22.1.8 package used by the normal Windows build
was compiled for the dynamic MSVC runtime (/MD). Changing only
MineRISCraft's compiler flags to /MT would mix CRT models and is not a valid
test.

This experiment instead builds LLVM 22.1.8 from its pinned upstream source
revision using /MT, then builds every MineRISCraft Native DBT DLL using the
same static CRT. The JNI and C ABI boundary passes only opaque handles,
primitive fields, and caller-owned buffers; C++ objects and allocations must
remain owned by the DLL that created them.

The goal is to remove the Native DBT DLLs' direct dependency on
MSVCP140.dll. This tests whether the Java process's already-loaded dynamic
MSVC C++ runtime is involved in the observed initialization crash. It does
not, by itself, establish the cause of that crash.

## Prerequisites

- Windows x64.
- Visual Studio 2022 x64 developer environment with cl.exe, nmake.exe,
  dumpbin.exe, and CMake available on PATH.
- Git.
- The existing mineriscraft-llvm22 conda environment, used only so the
  MineRISCraft CMake configure step can satisfy its required ZLIB package
  discovery. The LLVM build itself explicitly disables zlib and zstd support;
  the prebuilt compression libraries are not linked into LLVM.
- Java 21 and the matching Sedna checkout for the JNI and integration tests.

Open an x64 Visual Studio Developer PowerShell. Confirm that the tools resolve:

~~~powershell
Get-Command cl, nmake, dumpbin, cmake, git
$env:VCToolsVersion
~~~

## Build LLVM 22.1.8 with /MT

Set the dependency prefix to the Library directory of the conda environment
that contains zlib. Adjust the path if the environment is installed elsewhere.

~~~powershell
$dependencyPrefix = "$env:CONDA_PREFIX\envs\mineriscraft-llvm22\Library"
.\native\tools\build-llvm-static-crt.ps1 -DependencyPrefix $dependencyPrefix -Jobs 4
~~~

The script checks out the official llvmorg-22.1.8 tag, verifies its commit
SHA, configures an x86-64 LLVM build with
CMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded, enables both LLVM exception
handling and RTTI (LLVM requires RTTI when exception handling is enabled),
disables optional zlib/zstd support to avoid importing prebuilt /MD
compression libraries, and builds LLVM from source.
Build output stays under native/build/llvm-static-crt-22.1.8/, which is
ignored by Git.

Do not point LLVM_DIR at the old conda-forge LLVM package for the next step.

## Build MineRISCraft with the matching /MT LLVM

Set DIA_SDK_LIB_DIR to the Visual Studio DIA SDK lib/amd64 directory.
The repository's Windows CMake configuration still requires this path.

~~~powershell
$env:DIA_SDK_LIB_DIR = "$env:ProgramFiles\Microsoft Visual Studio\2022\Community\DIA SDK\lib\amd64"
$dependencyPrefix = (Resolve-Path $dependencyPrefix).Path
$llvmDir = (Resolve-Path "native\build\llvm-static-crt-22.1.8\build\lib\cmake\llvm").Path
$nativeBuild = "native\build\native-static-crt"

cmake -S native -B $nativeBuild -G "NMake Makefiles" -DCMAKE_BUILD_TYPE=Release -DMINERISCRAFT_USE_STATIC_CRT=ON "-DLLVM_DIR=$llvmDir" "-DCMAKE_PREFIX_PATH=$dependencyPrefix" "-DZLIB_INCLUDE_DIR=$dependencyPrefix\include" "-DZLIB_LIBRARY=$dependencyPrefix\lib\zlib.lib" "-DDIA_SDK_LIB_DIR=$env:DIA_SDK_LIB_DIR"

cmake --build $nativeBuild --parallel 4
ctest --test-dir $nativeBuild --output-on-failure

.\native\tools\verify-windows-static-crt.ps1 -BuildDirectory $nativeBuild
~~~

The verification script checks that both mineriscraft_rv64_dbt.dll and
mineriscraft_rv64_dbt_jni.dll have no direct MSVCP140*.dll imports.
If the CMake link step reports RuntimeLibrary mismatch (LNK2038), stop:
that indicates at least one linked static dependency was not built with the
same CRT. Do not work around it with /NODEFAULTLIB or by suppressing the
mismatch.

## Package and runtime validation

The static-CRT build places the C ABI and JNI DLLs under the custom NMake
build directory. Stage only the DLL dependency closure resolved from that
directory; do not add the old conda LLVM bin directory. With /MT, the expected
closure contains the Native DBT C ABI DLL and JNI DLL, with no direct MSVC
C++ runtime import.

~~~powershell
$nativeBuild = "native/build/native-static-crt"
$nativeRuntimeDir = "native-dbt-runtimes/windows-x86_64-static-crt"

.\tools\stage-native-runtime.ps1 -ReleaseDirectory $nativeBuild -LlvmBin "" -OutputDirectory $nativeRuntimeDir
Get-Content "$nativeRuntimeDir/native-runtime.properties"
Get-ChildItem $nativeRuntimeDir
~~~

The manifest should report READY for windows-x86_64, AMD64, and list
mineriscraft_rv64_dbt.dll before mineriscraft_rv64_dbt_jni.dll.

The Gradle JNI/Sedna integration tasks depend on buildNativeDbt, whose normal
configuration is not the custom /MT build. Exclude that task so the test run
uses the already-built and staged static-CRT DLLs rather than silently
reconfiguring the default /MD build.

~~~powershell
.\gradlew.bat :common:testNativeDbtJni :common:testNativeSednaCpu -x :common:buildNativeDbt "-PnativeRuntimeDir=$nativeRuntimeDir" "-PsednaDir=..\sedna"
~~~

Then build the Fabric and NeoForge JARs with the staged runtime resources:

~~~powershell
.\gradlew.bat :fabric:remapJar :neoforge:remapJar "-PnativeRuntimeDir=$nativeRuntimeDir" "-PsednaDir=..\sedna"
~~~

Finally, test those JARs in the existing PrismLauncher instance with no
manual java.library.path or PATH additions. Confirm that Native DBT is
selected, the VM runs normally, and no java.exe crash dump or matching
Application Error event is produced. Also compare the same interpreter and
Native benchmark workloads; performance is secondary to reliable loading.

## Interpretation

- If both DLLs no longer import MSVCP140*.dll, native tests pass, and the
  PrismLauncher crash disappears, the static-CRT isolation is a promising
  mitigation. It is not proof that a specific MSVC runtime version was the
  sole cause.
- If imports are absent but the crash remains, the C++ runtime collision is
  not a sufficient explanation; preserve the dump and revert to interpreter
  mode while investigating another loader-initialization dependency.
- If linking fails with a runtime mismatch, identify and rebuild the
  mismatched static dependency. Do not force the link.
- If CTest/JNI passes but the PrismLauncher run fails, CI-style success is
  not enough to ship the DLLs.

The normal /MD build remains unchanged unless
MINERISCRAFT_USE_STATIC_CRT=ON is explicitly supplied.
