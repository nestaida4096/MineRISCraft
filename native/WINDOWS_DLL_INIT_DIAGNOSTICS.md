# Windows Native DBT DLL initialization diagnostics

This guide is for investigating a Windows DLL that fails during
`LoadLibrary` with `DLL initialization routine failed`. It does not change
the runtime loading strategy or select a different CRT.

## 1. Produce a linker map

Configure the native build with the opt-in diagnostics switch:

```powershell
cmake -S native -B native/build -A x64 -DCMAKE_BUILD_TYPE=Release `
  -DMINERISCRAFT_NATIVE_LINK_DIAGNOSTICS=ON `
  "-DLLVM_DIR=$env:LLVM_DIR" `
  "-DCMAKE_PREFIX_PATH=$env:LLVM_PREFIX/Library" `
  "-DDIA_SDK_LIB_DIR=$env:DIA_SDK_LIB_DIR"

cmake --build native/build --config Release --parallel 2>&1 |
  Tee-Object -FilePath native-link-diagnostics.log
```

The switch adds `/MAP`, `/MAPINFO:EXPORTS`, and `/VERBOSE:LIB` to the
link of `mineriscraft_rv64_dbt.dll`. The linker map is normally emitted beside
the DLL as `mineriscraft_rv64_dbt.map`. Preserve the build log: the
`/VERBOSE:LIB` records identify archive members selected by LINK.

The option is OFF by default and does not affect ordinary builds.

## 2. Inspect the built core DLL

Run the inspection script from the repository root:

```powershell
.
ative\tools\inspect-windows-dll-init.ps1 `
  -DllPath .\native\build\Release\mineriscraft_rv64_dbt.dll `
  -DumpbinPath "C:\path\to\Visual Studio\VC\Tools\MSVC\<version>\bin\Hostx64\x64\dumpbin.exe" `
  -MapPath .\native\build\Release\mineriscraft_rv64_dbt.map `
  -OutputDirectory .\native-loader-diagnostics
```

Review these outputs in order:

1. `*.headers.txt`: confirm whether the image contains `.CRT` sections,
   including ordered subsections such as `.CRT$XCU`.
2. `*.imports.txt`: record direct and delay-load CRT imports.
3. `*.initialization-candidates.txt`: inspect constructor/initializer-related
   names found in the PE dump.
4. `*.linker.map` and `*.map-initialization-candidates.txt`: associate
   initializer symbols and addresses with object files where the linker map
   exposes that information.
5. `native-link-diagnostics.log`: use `/VERBOSE:LIB` output to identify
   selected LLVM and CRT-related archive members.

A `.CRT$XCU` entry is evidence of a registered dynamic initializer, not proof
that it caused the crash. Correlate its symbol/address with the map and the
loader trace before changing code.

## 3. Capture Windows loader diagnostics

Loader snaps are enabled per executable image and affect subsequent launches.
Use an elevated Developer PowerShell or Command Prompt with the Windows
Debugging Tools installed:

```powershell
gflags.exe /i java.exe +sls
```

Fully exit PrismLauncher and all its Java processes, then launch the instance
again under WinDbg (or capture the debugger output with an appropriate
Debugging Tools workflow). Save the loader output from process start through
the failed DLL initialization. It should show dependency resolution and the
module whose initialization fails.

After collecting the trace, disable loader snaps:

```powershell
gflags.exe /i java.exe -sls
```

Do not leave loader snaps enabled for normal gameplay; the extra loader
logging can be very verbose and can affect startup timing.

## 4. What these diagnostics can and cannot establish

- The linker map and `/VERBOSE:LIB` can attribute linked code to object files
  and static-library members.
- PE section/import output can show CRT imports and initializer-related
  metadata/symbols that survive linking.
- Loader snaps can narrow down which dependency or DLL initialization stage
  fails.
- The process module list alone does not prove which same-named CRT module
  satisfied a particular import thunk.
- This script does not inspect a live process IAT and does not identify the
  exact CRT module bound to each import. If that remains the key uncertainty,
  capture a debugger dump at the failing load and inspect the relevant IAT
  entries/module bases.

Do not switch between `/MD` and `/MT`, replace the Java runtime's CRT files,
or modify the loader's DLL search policy based only on the presence of
multiple CRT versions in the process. First establish the failing initializer
and the actual import binding.
