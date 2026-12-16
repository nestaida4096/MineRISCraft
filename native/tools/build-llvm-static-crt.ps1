[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$DependencyPrefix,

    [ValidateRange(1, 64)]
    [int]$Jobs = 4
)

$ErrorActionPreference = "Stop"

$tag = "llvmorg-22.1.8"
$expectedCommit = "ca7933e47d3a3451d81e72ac174dcb5aa28b59d1"
$dependencyRoot = (Resolve-Path $DependencyPrefix).Path

foreach ($tool in @("git", "cmake", "cl", "nmake")) {
    if (!(Get-Command $tool -ErrorAction SilentlyContinue)) {
        throw "'$tool' is not on PATH. Open an x64 Visual Studio Developer PowerShell first."
    }
}

$workRoot = Join-Path $PSScriptRoot "..\build\llvm-static-crt-22.1.8"
$sourceDirectory = Join-Path $workRoot "llvm-project"
$buildDirectory = Join-Path $workRoot "build"
New-Item -ItemType Directory -Force -Path $workRoot | Out-Null

if (!(Test-Path (Join-Path $sourceDirectory ".git"))) {
    if (Test-Path $sourceDirectory) {
        throw "Source path exists but is not a Git checkout: '$sourceDirectory'. Remove it or choose another location."
    }

    Write-Host "Cloning official LLVM source tag $tag..."
    & git clone --depth 1 --filter=blob:none --sparse --branch $tag https://github.com/llvm/llvm-project.git $sourceDirectory
    if ($LASTEXITCODE -ne 0) {
        throw "git clone failed with exit code $LASTEXITCODE."
    }

    & git -C $sourceDirectory sparse-checkout set llvm cmake
    if ($LASTEXITCODE -ne 0) {
        throw "git sparse-checkout failed with exit code $LASTEXITCODE."
    }
}

$actualCommit = (& git -C $sourceDirectory rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) {
    throw "Could not read the LLVM source revision."
}
if ($actualCommit -ne $expectedCommit) {
    throw "Expected LLVM $tag at $expectedCommit, but source checkout is $actualCommit."
}
if (!(Test-Path (Join-Path $sourceDirectory "llvm\CMakeLists.txt"))) {
    throw "LLVM CMake source is missing from '$sourceDirectory'."
}

Write-Host "LLVM source: $actualCommit"
Write-Host "MSVC toolset: $env:VCToolsVersion"
Write-Host "CRT mode: /MT (CMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded)"
Write-Host "Dependency prefix (CMake package discovery only; not linked into LLVM): $dependencyRoot"
Write-Host "Build directory: $buildDirectory"

$configureArguments = @(
    "-S", (Join-Path $sourceDirectory "llvm"),
    "-B", $buildDirectory,
    "-G", "NMake Makefiles",
    "-DCMAKE_BUILD_TYPE=Release",
    "-DCMAKE_MSVC_RUNTIME_LIBRARY:STRING=MultiThreaded",
    "-DCMAKE_POLICY_DEFAULT_CMP0091=NEW",
    "-DLLVM_TARGETS_TO_BUILD=X86",
    "-DLLVM_BUILD_LLVM_DYLIB=OFF",
    "-DBUILD_SHARED_LIBS=OFF",
    "-DLLVM_INCLUDE_TESTS=OFF",
    "-DLLVM_BUILD_TESTS=OFF",
    "-DLLVM_INCLUDE_EXAMPLES=OFF",
    "-DLLVM_BUILD_EXAMPLES=OFF",
    "-DLLVM_INCLUDE_BENCHMARKS=OFF",
    "-DLLVM_BUILD_BENCHMARKS=OFF",
    "-DLLVM_BUILD_TOOLS=OFF",
    "-DLLVM_BUILD_UTILS=OFF",
    "-DLLVM_INCLUDE_RUNTIMES=OFF",
    "-DLLVM_BUILD_RUNTIMES=OFF",
    "-DLLVM_BUILD_RUNTIME=OFF",
    "-DLLVM_ENABLE_ASSERTIONS=OFF",
    "-DLLVM_ENABLE_EH=ON",
    "-DLLVM_ENABLE_RTTI=ON",
    "-DLLVM_ENABLE_DIA_SDK=OFF",
    "-DLLVM_ENABLE_ZLIB=OFF",
    "-DLLVM_ENABLE_ZSTD=OFF",
    "-DLLVM_ENABLE_LIBXML2=OFF",
    "-DLLVM_ENABLE_TERMINFO=OFF",
    "-DLLVM_ENABLE_LIBEDIT=OFF",
    "-DLLVM_ENABLE_LIBPFM=OFF",
    "-DCMAKE_PREFIX_PATH=$dependencyRoot"
)

& cmake @configureArguments
if ($LASTEXITCODE -ne 0) {
    throw "LLVM CMake configuration failed with exit code $LASTEXITCODE."
}

$cachePath = Join-Path $buildDirectory "CMakeCache.txt"
$cacheText = Get-Content -Raw $cachePath
if ($cacheText -notmatch '(?m)^CMAKE_MSVC_RUNTIME_LIBRARY:STRING=MultiThreaded\s*
Write-Host "Building LLVM static libraries. This builds from source and may take substantial disk space."
& cmake --build $buildDirectory --parallel $Jobs
if ($LASTEXITCODE -ne 0) {
    throw "LLVM build failed with exit code $LASTEXITCODE."
}

$llvmConfig = Join-Path $buildDirectory "lib\cmake\llvm\LLVMConfig.cmake"
if (!(Test-Path $llvmConfig)) {
    throw "LLVMConfig.cmake was not generated at '$llvmConfig'."
}

Write-Host ""
Write-Host "PASS: LLVM $tag configured and built with /MT."
Write-Host "Use this LLVM_DIR for MineRISCraft:"
Write-Host (Split-Path $llvmConfig -Parent)
) {
    throw "LLVM did not retain the expected static CRT setting in CMakeCache.txt."
}
if ($cacheText -notmatch '(?m)^LLVM_ENABLE_EH:BOOL=ON\s*
Write-Host "Building LLVM static libraries. This builds from source and may take substantial disk space."
& cmake --build $buildDirectory --parallel $Jobs
if ($LASTEXITCODE -ne 0) {
    throw "LLVM build failed with exit code $LASTEXITCODE."
}

$llvmConfig = Join-Path $buildDirectory "lib\cmake\llvm\LLVMConfig.cmake"
if (!(Test-Path $llvmConfig)) {
    throw "LLVMConfig.cmake was not generated at '$llvmConfig'."
}

Write-Host ""
Write-Host "PASS: LLVM $tag configured and built with /MT."
Write-Host "Use this LLVM_DIR for MineRISCraft:"
Write-Host (Split-Path $llvmConfig -Parent)
) {
    throw "LLVM exception handling is not enabled in CMakeCache.txt."
}
if ($cacheText -notmatch '(?m)^LLVM_ENABLE_RTTI:BOOL=ON\s*
Write-Host "Building LLVM static libraries. This builds from source and may take substantial disk space."
& cmake --build $buildDirectory --parallel $Jobs
if ($LASTEXITCODE -ne 0) {
    throw "LLVM build failed with exit code $LASTEXITCODE."
}

$llvmConfig = Join-Path $buildDirectory "lib\cmake\llvm\LLVMConfig.cmake"
if (!(Test-Path $llvmConfig)) {
    throw "LLVMConfig.cmake was not generated at '$llvmConfig'."
}

Write-Host ""
Write-Host "PASS: LLVM $tag configured and built with /MT."
Write-Host "Use this LLVM_DIR for MineRISCraft:"
Write-Host (Split-Path $llvmConfig -Parent)
) {
    throw "LLVM RTTI is not enabled in CMakeCache.txt."
}

Write-Host "Building LLVM static libraries. This builds from source and may take substantial disk space."
& cmake --build $buildDirectory --parallel $Jobs
if ($LASTEXITCODE -ne 0) {
    throw "LLVM build failed with exit code $LASTEXITCODE."
}

$llvmConfig = Join-Path $buildDirectory "lib\cmake\llvm\LLVMConfig.cmake"
if (!(Test-Path $llvmConfig)) {
    throw "LLVMConfig.cmake was not generated at '$llvmConfig'."
}

Write-Host ""
Write-Host "PASS: LLVM $tag configured and built with /MT."
Write-Host "Use this LLVM_DIR for MineRISCraft:"
Write-Host (Split-Path $llvmConfig -Parent)
