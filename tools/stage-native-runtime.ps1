[CmdletBinding()]
param(
    [string]$ReleaseDirectory = "native/build/Release",
    [string]$LlvmBin = $(if ($env:LLVM_PREFIX) { Join-Path $env:LLVM_PREFIX "Library\bin" } else { "" }),
    [string]$OutputDirectory = "native-dbt-windows-x64"
)
$ErrorActionPreference = "Stop"
if (Test-Path $OutputDirectory) {
    Remove-Item $OutputDirectory -Recurse -Force
}
$release = Resolve-Path $ReleaseDirectory -ErrorAction SilentlyContinue
if (!$release) {
    Write-Warning "Native Release directory is missing: $ReleaseDirectory"
    New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
    "status=NOT_BUILT" | Set-Content (Join-Path $OutputDirectory "native-runtime.properties") -Encoding ascii
    exit 0
}
$release = $release.Path
$jni = Join-Path $release "mineriscraft_rv64_dbt_jni.dll"
if (!(Test-Path $jni)) {
    Write-Warning "JNI DLL is missing: $jni"
    New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
    "status=NOT_BUILT" | Set-Content (Join-Path $OutputDirectory "native-runtime.properties") -Encoding ascii
    exit 0
}
$programFilesX86 = [Environment]::GetFolderPath([Environment+SpecialFolder]::ProgramFilesX86)
$vswhere = Join-Path $programFilesX86 "Microsoft Visual Studio\Installer\vswhere.exe"
if (!(Test-Path $vswhere)) { throw "vswhere.exe is required to locate dumpbin.exe." }
$vsInstall = & $vswhere -latest -products "*" -property installationPath
if (!$vsInstall -or !(Test-Path $vsInstall)) { throw "Visual Studio installation was not found." }
$dumpbin = Get-ChildItem (Join-Path $vsInstall "VC\Tools\MSVC") -Filter dumpbin.exe -File -Recurse |
    Where-Object { $_.FullName -match "\\Hostx64\\x64\\dumpbin\.exe$" } |
    Sort-Object FullName -Descending | Select-Object -First 1
if (!$dumpbin) { throw "x64 dumpbin.exe was not found in Visual Studio." }
$system32 = Join-Path $env:SystemRoot "System32"
# Resolve dependencies only from explicit build/runtime locations; never use PATH.
$searchDirectories = @($release)
$sourceLabels = @{}
$sourceLabels[[IO.Path]::GetFullPath($release)] = "NativeRelease"
if ($LlvmBin -and (Test-Path $LlvmBin)) {
    $llvmDirectory = (Resolve-Path $LlvmBin).Path
    $searchDirectories += $llvmDirectory
    $sourceLabels[[IO.Path]::GetFullPath($llvmDirectory)] = "LLVM"
}
$vcRedistRoot = Join-Path $vsInstall "VC\Redist\MSVC"
if (Test-Path $vcRedistRoot) {
    $vcRuntime = Get-ChildItem $vcRedistRoot -Filter "VCRUNTIME140.dll" -File -Recurse |
        Where-Object { $_.FullName -match '\\x64\\Microsoft\\VC[0-9]+\\CRT\\VCRUNTIME140\.dll
$visited = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$ordered = [System.Collections.Generic.List[string]]::new()
$resolvedByName = @{}
function Resolve-ImportedDll([string]$Name, [string]$ImporterDirectory) {
    if ($Name -match '^(?i:api-ms-win-|ext-ms-win-)') { return $null }
    $directories = @($ImporterDirectory) + $searchDirectories
    foreach ($directory in ($directories | Select-Object -Unique)) {
        $candidate = Join-Path $directory $Name
        if (Test-Path $candidate -PathType Leaf) {
            $full = (Resolve-Path $candidate).Path
            if ($full.StartsWith($system32, [StringComparison]::OrdinalIgnoreCase)) { return $null }
            $sourceDirectory = [IO.Path]::GetFullPath((Split-Path $full -Parent))
            $sourceByName[$Name] = if ($sourceLabels.ContainsKey($sourceDirectory)) { $sourceLabels[$sourceDirectory] } else { "ImporterDirectory" }
            return $full
        }
    }
    $systemCandidate = Join-Path $system32 $Name
    if (Test-Path $systemCandidate) { return $null }
    throw "Unresolved non-system dependency '$Name'. Importer directory: $ImporterDirectory"
}
function Visit-Dll([string]$Path) {
    $fullPath = (Resolve-Path $Path).Path
    $key = $fullPath.ToLowerInvariant()
    if ($visited.Contains($key)) { return }
    [void]$visited.Add($key)
    $headers = & $dumpbin.FullName /HEADERS $fullPath 2>&1
    if ($LASTEXITCODE -ne 0) { throw "dumpbin /HEADERS failed for $fullPath : $($headers -join ' | ')" }
    if (!(($headers | ForEach-Object { "$_" }) -match '^\s*8664 machine \(x64\)')) {
        throw "Non-AMD64 PE image in Native runtime closure: $fullPath"
    }
    $output = & $dumpbin.FullName /DEPENDENTS $fullPath 2>&1
    if ($LASTEXITCODE -ne 0) { throw "dumpbin /DEPENDENTS failed for $fullPath : $($output -join ' | ')" }
    $dependencies = @($output | ForEach-Object {
        if ("$_" -match '^\s+([A-Za-z0-9_.+-]+\.dll)\s*$') { $Matches[1] }
    } | Select-Object -Unique)
    foreach ($dependency in $dependencies) {
        $resolved = Resolve-ImportedDll $dependency (Split-Path $fullPath -Parent)
        if ($resolved) {
            $name = [IO.Path]::GetFileName($resolved)
            if ($resolvedByName.ContainsKey($name) -and
                (Get-FileHash $resolvedByName[$name] -Algorithm SHA256).Hash -ne
                (Get-FileHash $resolved -Algorithm SHA256).Hash) {
                throw "Conflicting DLLs with the same basename '$name': $($resolvedByName[$name]) and $resolved"
            }
            $resolvedByName[$name] = $resolved
            Visit-Dll $resolved
        }
    }
    if (!$resolvedByName.ContainsKey([IO.Path]::GetFileName($fullPath))) {
        $resolvedByName[[IO.Path]::GetFileName($fullPath)] = $fullPath
    }
    $ordered.Add($fullPath)
}
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
Visit-Dll $jni
$stage = (Resolve-Path $OutputDirectory).Path
$libraryNames = [System.Collections.Generic.List[string]]::new()
$hashes = [System.Collections.Generic.List[string]]::new()
foreach ($path in $ordered) {
    $name = [IO.Path]::GetFileName($path)
    $destination = Join-Path $stage $name
    Copy-Item $path $destination -Force
    $hash = (Get-FileHash $destination -Algorithm SHA256).Hash.ToLowerInvariant()
    $libraryNames.Add($name)
    $hashes.Add("sha256.$name=$hash")
    if (!$sourceByName.ContainsKey($name)) { $sourceByName[$name] = "NativeRelease" }
    $hashes.Add("source.$name=$($sourceByName[$name])")
    Write-Host ("Runtime dependency: {0} ({1} bytes)" -f $name, (Get-Item $destination).Length)
}
$manifest = @(
    "status=READY"
    "platform=windows-x86_64"
    "machine=AMD64"
    "libraries=$($libraryNames -join ';')"
) + $hashes
$manifest | Set-Content (Join-Path $stage "native-runtime.properties") -Encoding ascii
Write-Host "Native runtime dependency closure: $($libraryNames.Count) DLL(s)"
Write-Host "Load order is dependency-first; JNI is last."
Write-Host "Dependency search roots: $($searchDirectories -join '; ')"
 } |
        Sort-Object FullName -Descending | Select-Object -First 1
    if ($vcRuntime) {
        $vcRuntimeDirectory = $vcRuntime.DirectoryName
        $searchDirectories += $vcRuntimeDirectory
        $sourceLabels[[IO.Path]::GetFullPath($vcRuntimeDirectory)] = "VisualCppRuntime"
    }
}
$searchDirectories = @($searchDirectories | ForEach-Object { [IO.Path]::GetFullPath($_) } | Select-Object -Unique)
$sourceByName = @{}
$visited = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
$ordered = [System.Collections.Generic.List[string]]::new()
$resolvedByName = @{}
function Resolve-ImportedDll([string]$Name, [string]$ImporterDirectory) {
    if ($Name -match '^(?i:api-ms-win-|ext-ms-win-)') { return $null }
    $directories = @($ImporterDirectory) + $searchDirectories
    foreach ($directory in ($directories | Select-Object -Unique)) {
        $candidate = Join-Path $directory $Name
        if (Test-Path $candidate -PathType Leaf) {
            $full = (Resolve-Path $candidate).Path
            if ($full.StartsWith($system32, [StringComparison]::OrdinalIgnoreCase)) { return $null }
            return $full
        }
    }
    $systemCandidate = Join-Path $system32 $Name
    if (Test-Path $systemCandidate) { return $null }
    throw "Unresolved non-system dependency '$Name'. Importer directory: $ImporterDirectory"
}
function Visit-Dll([string]$Path) {
    $fullPath = (Resolve-Path $Path).Path
    $key = $fullPath.ToLowerInvariant()
    if ($visited.Contains($key)) { return }
    [void]$visited.Add($key)
    $output = & $dumpbin.FullName /DEPENDENTS $fullPath 2>&1
    if ($LASTEXITCODE -ne 0) { throw "dumpbin /DEPENDENTS failed for $fullPath : $($output -join ' | ')" }
    $dependencies = @($output | ForEach-Object {
        if ("$_" -match '^\s+([A-Za-z0-9_.+-]+\.dll)\s*$') { $Matches[1] }
    } | Select-Object -Unique)
    foreach ($dependency in $dependencies) {
        $resolved = Resolve-ImportedDll $dependency (Split-Path $fullPath -Parent)
        if ($resolved) {
            $name = [IO.Path]::GetFileName($resolved)
            if ($resolvedByName.ContainsKey($name) -and
                (Get-FileHash $resolvedByName[$name] -Algorithm SHA256).Hash -ne
                (Get-FileHash $resolved -Algorithm SHA256).Hash) {
                throw "Conflicting DLLs with the same basename '$name': $($resolvedByName[$name]) and $resolved"
            }
            $resolvedByName[$name] = $resolved
            Visit-Dll $resolved
        }
    }
    if (!$resolvedByName.ContainsKey([IO.Path]::GetFileName($fullPath))) {
        $resolvedByName[[IO.Path]::GetFileName($fullPath)] = $fullPath
    }
    $ordered.Add($fullPath)
}
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
Visit-Dll $jni
$stage = (Resolve-Path $OutputDirectory).Path
$libraryNames = [System.Collections.Generic.List[string]]::new()
$hashes = [System.Collections.Generic.List[string]]::new()
foreach ($path in $ordered) {
    $name = [IO.Path]::GetFileName($path)
    $destination = Join-Path $stage $name
    Copy-Item $path $destination -Force
    $hash = (Get-FileHash $destination -Algorithm SHA256).Hash.ToLowerInvariant()
    $libraryNames.Add($name)
    $hashes.Add("sha256.$name=$hash")
    Write-Host ("Runtime dependency: {0} ({1} bytes)" -f $name, (Get-Item $destination).Length)
}
$manifest = @(
    "status=READY"
    "platform=windows-x86_64"
    "libraries=$($libraryNames -join ';')"
) + $hashes
$manifest | Set-Content (Join-Path $stage "native-runtime.properties") -Encoding ascii
Write-Host "Native runtime dependency closure: $($libraryNames.Count) DLL(s)"
Write-Host "Load order is dependency-first; JNI is last."
