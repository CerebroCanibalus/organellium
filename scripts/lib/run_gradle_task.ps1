# run_gradle_task.ps1 - wrapper de gradlew con propagacion REAL del exit code.
# Uso: . ".\lib\run_gradle_task.ps1" -Task build [-ExtraArgs @("arg1","arg2")]
# Devuelve el mismo exit code que gradlew.

param(
    [Parameter(Mandatory=$true)][string]$Task,
    [string[]]$ExtraArgs = @()
)

$ErrorActionPreference = 'Continue'
$ScriptRoot = Split-Path -Parent $PSScriptRoot  # scripts/
$RepoRoot   = Split-Path -Parent $ScriptRoot    # raiz del repo
$LogPath    = Join-Path $RepoRoot 'build\last-gradle.log'
$LogDir     = Split-Path -Parent $LogPath

if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir -Force | Out-Null }

$gradleArgs = @(":organellium-neoforge:$Task") + $ExtraArgs

Write-Host "[INFO] gradlew $($gradleArgs -join ' ')"
Write-Host "[INFO] log: $LogPath"

Push-Location $RepoRoot
try {
    & ".\gradlew.bat" @gradleArgs 2>&1 | Tee-Object -FilePath $LogPath
    $ec = $LASTEXITCODE
} finally {
    Pop-Location
}

if ($ec -ne 0) {
    Write-Host "[ERROR] gradlew exit=$ec (ver $LogPath)" -ForegroundColor Red
}

exit $ec