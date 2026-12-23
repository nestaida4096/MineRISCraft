[CmdletBinding()]
param(
    [string]$Repository = "nestaida4096/MineRISCraft",
    [string]$Branch = "perf/native-register-sync-batching",
    [int]$TimeoutMinutes = 120,
    [int]$DiscoveryTimeoutSeconds = 180
)

$ErrorActionPreference = "Stop"
$startedAt = Get-Date
$runId = $null

function Write-Section([string]$Name) {
    Write-Host "`n========== $Name =========="
}

function Invoke-GhJson([string[]]$Arguments) {
    $raw = & gh @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "gh $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
    }
    return ($raw | ConvertFrom-Json)
}

try {
    Write-Section "START"
    Write-Host ("startedAt={0:yyyy-MM-dd HH:mm:ss zzz}" -f $startedAt)
    Write-Host "repository=$Repository"
    Write-Host "branch=$Branch"
    Write-Section "LOCAL STATE"
    git status --short --branch
    if ($LASTEXITCODE -ne 0) { throw "git status failed ($LASTEXITCODE)" }
    $localHead = (git rev-parse HEAD).Trim()
    if ($LASTEXITCODE -ne 0) { throw "git rev-parse failed ($LASTEXITCODE)" }
    Write-Host "localHead=$localHead"

    Write-Section "GITHUB CLI"
    & gh auth status
    if ($LASTEXITCODE -ne 0) { throw "GitHub CLI authentication is unavailable." }

    $remoteHead = (& gh api "repos/$Repository/commits/$Branch" --jq .sha).Trim()
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($remoteHead)) {
        throw "Could not resolve remote branch HEAD."
    }
    Write-Host "remoteHead=$remoteHead"
    if ($localHead -ne $remoteHead) {
        Write-Warning "Local HEAD differs from remote branch HEAD. Actions will validate remoteHead=$remoteHead."
    }

    Write-Section "DISPATCH"
    & gh workflow run native-dbt-cross-platform.yml --repo $Repository --ref $Branch `
        -f clean_build=false `
        -f run_mode=build-and-test `
        -f firmware_repeats=3 `
        -f tiered_jit=false `
        -f tiered_hot_threshold=1 `
        -f codegen_opt_level=O1
    if ($LASTEXITCODE -ne 0) { throw "Workflow dispatch failed ($LASTEXITCODE)." }

    $discoveryDeadline = (Get-Date).AddSeconds($DiscoveryTimeoutSeconds)
    while ((Get-Date) -lt $discoveryDeadline -and -not $runId) {
        $runs = Invoke-GhJson @(
            "run", "list", "--repo", $Repository,
            "--workflow", "native-dbt-cross-platform.yml",
            "--branch", $Branch, "--event", "workflow_dispatch",
            "--limit", "20", "--json", "databaseId,headSha,status,conclusion,url,createdAt"
        )
        $match = $runs | Where-Object { $_.headSha -eq $remoteHead } |
            Sort-Object createdAt -Descending | Select-Object -First 1
        if ($match) { $runId = [long]$match.databaseId; $runUrl = $match.url }
        else { Start-Sleep -Seconds 5 }
    }
    if (-not $runId) {
        throw "Dispatched workflow was not found for remote HEAD $remoteHead within $DiscoveryTimeoutSeconds seconds."
    }
    Write-Host "runId=$runId"
    Write-Host "runUrl=$runUrl"
    $logPath = Join-Path (Get-Location) "phase1-actions-$runId.log"

    Write-Section "WAIT"
    $deadline = (Get-Date).AddMinutes($TimeoutMinutes)
    do {
        $state = Invoke-GhJson @("run", "view", "$runId", "--repo", $Repository,
            "--json", "status,conclusion,headSha,url")
        Write-Host ("status={0} conclusion={1} checkedAt={2:yyyy-MM-dd HH:mm:ss zzz}" -f
            $state.status, $state.conclusion, (Get-Date))
        if ($state.status -eq "completed") { break }
        Start-Sleep -Seconds 10
    } while ((Get-Date) -lt $deadline)

    if ($state.status -ne "completed") {
        throw "Workflow did not complete within $TimeoutMinutes minutes. runId=$runId"
    }

    Write-Section "LOGS AND ARTIFACTS"
    & gh run view "$runId" --repo $Repository --log 2>&1 |
        Tee-Object -FilePath $logPath | Out-Null
    Write-Host "logPath=$logPath"
    $artifactDir = Join-Path (Get-Location) "phase1-artifacts-$runId"
    & gh run download "$runId" --repo $Repository --dir $artifactDir
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "Artifact download failed; workflow logs remain available."
    } else {
        Write-Host "artifactDir=$artifactDir"
    }

    Write-Section "RESULT"
    Write-Host "headSha=$($state.headSha)"
    Write-Host "conclusion=$($state.conclusion)"
    Write-Host "runUrl=$($state.url)"
    if ($state.conclusion -ne "success") {
        throw "Phase 1 validation failed. Inspect $logPath and $artifactDir."
    }
    exit 0
}
catch {
    Write-Section "FAILURE DIAGNOSTICS"
    Write-Host ("errorType={0}" -f $_.Exception.GetType().FullName)
    Write-Host ("errorMessage={0}" -f $_.Exception.Message)
    Write-Host ("runId={0}" -f $runId)
    if ($runId) {
        & gh run view "$runId" --repo $Repository --json status,conclusion,headSha,url 2>&1
        & gh run view "$runId" --repo $Repository --log-failed 2>&1 |
            Tee-Object -FilePath (Join-Path (Get-Location) "phase1-actions-failure-$runId.log") |
            Out-Host
    }
    exit 1
}
finally {
    $completedAt = Get-Date
    Write-Host ("completedAt={0:yyyy-MM-dd HH:mm:ss zzz}" -f $completedAt)
    Write-Host ("elapsedSeconds={0:N1}" -f ($completedAt - $startedAt).TotalSeconds)
}
