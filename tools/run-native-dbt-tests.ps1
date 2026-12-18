[CmdletBinding()]
param(
    [switch]$TestOnly,
    [string]$BuildDirectory = "native/build",
    [string]$Configuration = "Release",
    [string]$TestRegex = ".*"
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
if ([System.IO.Path]::IsPathRooted($BuildDirectory)) {
    $buildRoot = [System.IO.Path]::GetFullPath($BuildDirectory)
} else {
    $buildRoot = [System.IO.Path]::GetFullPath((Join-Path $repoRoot $BuildDirectory))
}

if (!(Test-Path $buildRoot -PathType Container)) {
    throw "Native build directory does not exist: $buildRoot"
}
foreach ($required in @("CMakeCache.txt", "CTestTestfile.cmake")) {
    if (!(Test-Path (Join-Path $buildRoot $required) -PathType Leaf)) {
        throw "$required is missing under $buildRoot. Configure native/ with the project's LLVM and JNI settings first."
    }
}

$cmake = (Get-Command cmake -ErrorAction Stop).Source
$ctest = (Get-Command ctest -ErrorAction Stop).Source
$logPath = Join-Path $buildRoot ("native-tests-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log")
$mode = "build-and-test"
if ($TestOnly) { $mode = "test-only" }

@(
    "MODE=$mode"
    "BUILD_DIRECTORY=$buildRoot"
    "CONFIGURATION=$Configuration"
    "TEST_REGEX=$TestRegex"
    "CMAKE=$cmake"
    "CTEST=$ctest"
) | Set-Content -Path $logPath -Encoding utf8

if (!$TestOnly) {
    "===== BUILD_ALL_TARGETS =====" | Tee-Object -FilePath $logPath -Append
    & $cmake --build $buildRoot --config $Configuration --parallel 2>&1 |
        Tee-Object -FilePath $logPath -Append
    $buildCode = $LASTEXITCODE
    "BUILD_ALL_TARGETS_EXIT=$buildCode" | Tee-Object -FilePath $logPath -Append
    if ($buildCode -ne 0) {
        Write-Host "BUILD FAILED. No clean/reset/cache deletion was performed."
        Write-Host "LOG=$logPath"
        exit $buildCode
    }
} else {
    Write-Host "TEST-ONLY: cmake --build will not be called."
}

# Detect absent test executables before CTest starts.
$listOutput = & $ctest --test-dir $buildRoot -C $Configuration -N -R $TestRegex 2>&1
$listCode = $LASTEXITCODE
$listText = $listOutput | Out-String
$listOutput | Tee-Object -FilePath $logPath -Append
if ($listCode -ne 0 -or $listText -match "Could not find executable" -or
        $listText -match "Total Tests:\s*0" -or $listText -match "No tests were found") {
    "TEST_INVENTORY_EXIT=$listCode" | Add-Content -Path $logPath
    Write-Host "TEST INVENTORY FAILED: missing test binaries, stale CMake files, or an empty TestRegex."
    Write-Host "For test-only mode, build the targets once without -TestOnly."
    Write-Host "LOG=$logPath"
    exit 2
}

"===== RUN_CTEST =====" | Tee-Object -FilePath $logPath -Append
& $ctest --test-dir $buildRoot -C $Configuration --output-on-failure --verbose -R $TestRegex 2>&1 |
    Tee-Object -FilePath $logPath -Append
$testCode = $LASTEXITCODE
"RUN_CTEST_EXIT=$testCode" | Tee-Object -FilePath $logPath -Append

if ($testCode -ne 0) {
    $lastTestLog = Join-Path $buildRoot "Testing/Temporary/LastTest.log"
    if (Test-Path $lastTestLog -PathType Leaf) {
        "===== LAST TEST LOG (TAIL 160) =====" |
            Tee-Object -FilePath $logPath -Append
        Get-Content $lastTestLog -Tail 160 |
            Tee-Object -FilePath $logPath -Append
    }
    Write-Host "TESTS FAILED. LOG=$logPath"
    exit $testCode
}

Write-Host "NATIVE DBT TESTS: PASS"
Write-Host "MODE=$mode"
Write-Host "LOG=$logPath"
exit 0
