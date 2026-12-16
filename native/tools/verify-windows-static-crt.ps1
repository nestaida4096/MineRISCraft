[CmdletBinding()]
param(
    [string]$BuildDirectory = (Join-Path $PSScriptRoot "..\build\native-static-crt")
)

$ErrorActionPreference = "Stop"

$resolvedBuildDirectory = (Resolve-Path $BuildDirectory).Path
$dumpbinCommand = Get-Command dumpbin -ErrorAction SilentlyContinue
if (!$dumpbinCommand) {
    throw "dumpbin is not on PATH. Open an x64 Visual Studio Developer PowerShell first."
}

$targets = @(
    "mineriscraft_rv64_dbt.dll",
    "mineriscraft_rv64_dbt_jni.dll"
)

foreach ($name in $targets) {
    $path = Join-Path $resolvedBuildDirectory $name
    if (!(Test-Path $path)) {
        throw "Expected native DLL was not found: '$path'."
    }

    $dependencies = & $dumpbinCommand.Source /DEPENDENTS $path
    if ($LASTEXITCODE -ne 0) {
        throw "dumpbin failed for '$path' with exit code $LASTEXITCODE."
    }

    $dependencies | ForEach-Object { Write-Host $_ }

    $msvcpImports = $dependencies | Select-String -Pattern 'MSVCP140(?:_[0-9]+)?\.dll'
    if ($msvcpImports) {
        throw "$name still imports the dynamic MSVC C++ runtime: $($msvcpImports -join ', ')"
    }

    Write-Host "PASS: $name has no direct MSVCP140 runtime import."
}
