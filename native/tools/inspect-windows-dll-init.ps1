[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string] $DllPath,
    [Parameter(Mandatory = $true)]
    [string] $DumpbinPath,
    [string] $MapPath,
    [string] $OutputDirectory = ".\native-loader-diagnostics"
)

$ErrorActionPreference = "Stop"
$dll = (Resolve-Path -LiteralPath $DllPath).Path
$dumpbin = (Resolve-Path -LiteralPath $DumpbinPath).Path
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$out = (Resolve-Path -LiteralPath $OutputDirectory).Path
$base = [IO.Path]::GetFileNameWithoutExtension($dll)

function Invoke-DumpbinCapture {
    param([string[]] $Arguments, [string] $Destination)
    & $dumpbin @Arguments 2>&1 | Out-File -LiteralPath $Destination -Encoding utf8
    if ($LASTEXITCODE -ne 0) {
        throw "dumpbin failed ($LASTEXITCODE): $($Arguments -join ' ')"
    }
}

Invoke-DumpbinCapture @("/headers", $dll) (Join-Path $out "$base.headers.txt")
Invoke-DumpbinCapture @("/imports", $dll) (Join-Path $out "$base.imports.txt")
Invoke-DumpbinCapture @("/all", $dll) (Join-Path $out "$base.all.txt")

$patterns = @(
    '\.CRT(\$[A-Z0-9_]+)?',
    'DllMain',
    'DllMainCRTStartup',
    '_CRT_INIT',
    '_GLOBAL__sub_I_',
    'dynamic initializer',
    '\?\?__E',
    '\?\?__F',
    '\?\?__C',
    'MSVCP140\.dll',
    'VCRUNTIME140(_1)?\.dll'
)

$allPath = Join-Path $out "$base.all.txt"
Select-String -Path $allPath -Pattern $patterns -Context 2,2 |
    Out-File -LiteralPath (Join-Path $out "$base.initialization-candidates.txt") -Encoding utf8

if ($MapPath) {
    $map = (Resolve-Path -LiteralPath $MapPath).Path
    Copy-Item -LiteralPath $map -Destination (Join-Path $out "$base.linker.map") -Force
    Select-String -Path $map -Pattern $patterns -Context 1,1 |
        Out-File -LiteralPath (Join-Path $out "$base.map-initialization-candidates.txt") -Encoding utf8
}

@"
DLL: $dll
DUMPBIN: $dumpbin
Map supplied: $([bool]$MapPath)

Files:
- $base.headers.txt       PE sections, including .CRT section names
- $base.imports.txt       Direct and delay-load imports
- $base.all.txt           Complete dumpbin /all output
- $base.initialization-candidates.txt
$(if ($MapPath) { "- $base.linker.map; $base.map-initialization-candidates.txt" })

Interpretation notes:
- .CRT$XCU entries are C++ dynamic initializer contributions, but their
  presence alone does not prove they caused a loader failure.
- The map file associates linked symbols with object/archive members.
- /VERBOSE:LIB output is emitted during the CMake build and must be saved
  from that build separately if archive-member selection is needed.
- This script does not identify which same-basename CRT module satisfied
  each individual import thunk. Use a debugger or PE import-address-table
  inspection for that question.
"@ | Set-Content -LiteralPath (Join-Path $out "README.txt") -Encoding utf8

Write-Host "Diagnostics written to: $out"
