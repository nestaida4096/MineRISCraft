param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]] $GradleArgs
)

$ErrorActionPreference = "Stop"
$version = "8.10.2"
$distributionRoot = Join-Path $env:USERPROFILE ".gradle\wrapper\dists\gradle-$version-bin\mineriscraft"
$gradleHome = Join-Path $distributionRoot "gradle-$version"
$gradleCommand = Join-Path $gradleHome "bin\gradle.bat"

if (-not (Test-Path $gradleCommand)) {
    New-Item -ItemType Directory -Force -Path $distributionRoot | Out-Null
    $archive = Join-Path $distributionRoot "gradle-$version-bin.zip"
    $downloadUrl = "https://services.gradle.org/distributions/gradle-$version-bin.zip"

    Write-Host "Downloading Gradle $version..."
    Invoke-WebRequest -Uri $downloadUrl -OutFile $archive
    Expand-Archive -LiteralPath $archive -DestinationPath $distributionRoot -Force
    Remove-Item -LiteralPath $archive -Force
}

if (-not (Test-Path $gradleCommand)) {
    throw "Gradle $version distribution was not installed correctly: $gradleCommand"
}

& $gradleCommand @GradleArgs
exit $LASTEXITCODE
