# [DELTA] Organellium (2026-10-07) - Diagnostico MSPT (campana F1.5).
#
# Corre un pregen radio 32 con JFR activo (via gancho organellium.jvm.extra),
# vuelca la grabacion a mitad de corrida con jcmd JFR.dump (el exit del
# harness es un crash documentado -> dumponexit puede no correr; el dump
# medio lo garantiza) y reporta la tasa DONE.
#
# Uso:
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\jfr_profile.ps1 `
#       -Label on [-Scheduler] [-Radius 32] [-Seed 1024]
#
# Salida: build\jfr\<label>.jfr + tasa en stdout.
# Analisis: jfr view hot-methods build\jfr\<label>.jfr
#           jfr print --events jdk.ExecutionSample build\jfr\<label>.jfr
param(
    [Parameter(Mandatory = $true)][string]$Label,
    [switch]$Scheduler,
    [int]$Radius = 32,
    [int]$Seed = 1024
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $RepoRoot
New-Item -ItemType Directory -Force (Join-Path $RepoRoot "build\jfr") | Out-Null

$jcmd = Join-Path $env:USERPROFILE ".gradle\jdks\eclipse_adoptium-21-amd64-windows.2\bin\jcmd.exe"
if (-not (Test-Path $jcmd)) {
    # Fallback: jcmd del JAVA_HOME activo.
    $jcmd = Join-Path $env:JAVA_HOME "bin\jcmd.exe"
}
if (-not (Test-Path $jcmd)) { Write-Host "[ERR] jcmd no encontrado"; exit 1 }

$extra = @(
    "--extra", "-Dorganellium.motor.enabled=true",
    "--extra", "-Dferrumius.enabled=true",
    "--extra", "-Dorganellium.pregen.purge=true",
    "--extra", "-Dorganellium.pregen.syncRelease=true",
    "--extra", "-Dorganellium.jvm.extra=-XX:StartFlightRecording=settings=profile,dumponexit=true"
)
if ($Scheduler) { $extra += @("--extra", "-Dorganellium.scheduler=true") }

$args = @("profile", "--radius", "$Radius", "--view", "8", "--seed", "$Seed", "--regen") + $extra
$out = Join-Path $RepoRoot "build\jfr\$Label.out"
$err = Join-Path $RepoRoot "build\jfr\$Label.err"
$p = Start-Process -FilePath (Join-Path $RepoRoot "scripts\organellium.bat") `
    -ArgumentList $args -PassThru -NoNewWindow `
    -RedirectStandardOutput $out -RedirectStandardError $err

# Esperar al game JVM (bootstraplauncher, excluir daemon de Gradle).
$gamePid = $null
for ($i = 0; $i -lt 60 -and -not $gamePid; $i++) {
    Start-Sleep -Seconds 2
    $gamePid = (Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -match "bootstraplauncher" -and $_.CommandLine -notmatch "GradleDaemon" } |
        Select-Object -First 1).ProcessId
}
if (-not $gamePid) {
    Write-Host "[ERR] game JVM no aparecio (ver $err)"
    exit 1
}
Write-Host "[JFR] game pid=$gamePid label=$Label scheduler=$([bool]$Scheduler)"

# Dump a mitad de pregen (boot ~15-40s ya consumidos en el loop; +45s cae
# dentro de la ventana de generacion radio 32 ~70-100s).
Start-Sleep -Seconds 45
$dumpFile = Join-Path $RepoRoot "build\jfr\$Label.jfr"
& $jcmd $gamePid "JFR.dump" "filename=$dumpFile"
Write-Host "[JFR] dump exit=$LASTEXITCODE -> $dumpFile"

try { Wait-Process -Id $p.Id -Timeout 600 } catch { Write-Host "[WARN] timeout esperando el proceso" }

$gt = Join-Path $RepoRoot "organellium-neoforge\run\logs\latest.log"
$m = Select-String -Path $gt -Pattern "DONE radius=$Radius .*chunksPerSec=([\d.]+)" | Select-Object -First 1
if ($m) {
    Write-Host "RESULT label=$Label scheduler=$([bool]$Scheduler) rate=$($m.Matches[0].Groups[1].Value)"
} else {
    Write-Host "RESULT label=$Label sin DONE (ver $out)"
}
