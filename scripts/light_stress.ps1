# [DELTA] Organellium (2026-10-08) - W4.1 medicion 1: sesion de cliente con loop
# sintetico de ediciones de luz (gameplay, no pregen).
#
# Escribe benchmark-request.txt (mode=lightstress) en run/, lanza el cliente con la
# sonda de luz ON y espera a que el autopilot bootstrap el mundo determinista, ejecute
# el loop (GLOWSTONE->STONE->AIR en grid 64x64) y salga solo. Lectura del resultado
# en build\last-gradle.log:
#   [LightStress] ARMED / DONE / tick Pre->Post (MSPT)
#   [LightStats]  (prop/batch por hilo de la ventana del stress; flag ON)
#
# Uso:
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\light_stress.ps1 `
#       [-Sec 60] [-Edits 6] [-View 8] [-Seed 1024] [-NoStats]
param(
    [int]$Sec = 60,
    [int]$Edits = 6,
    [int]$View = 8,
    [int]$Seed = 1024,
    [switch]$NoStats
)
$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $RepoRoot

$req = Join-Path $RepoRoot "organellium-neoforge\run\benchmark-request.txt"
@(
    "mode=lightstress",
    "sec=$Sec",
    "edits=$Edits",
    "view=$View",
    "seed=$Seed"
) | Set-Content -Path $req -Encoding ASCII
Write-Host "[INFO] request escrito: $req"
Get-Content $req | ForEach-Object { Write-Host "  $_" }

$extraArgs = @()
if (-not $NoStats) {
    $extraArgs += "-Dorganellium.light.stats=true"
}

# Timeout = boot (~60-90s) + duracion del stress + margen. El harness sale solo.
$timeout = 240 + ($Sec * 2)
Write-Host "[INFO] lightstress sec=$Sec edits/tick=$Edits stats=$(-not $NoStats) timeout=${timeout}s"
& "$RepoRoot\scripts\lib\run_gradle_task.ps1" -Task "runClient" -TimeoutSec $timeout -ExtraArgs $extraArgs -NoConfigCache
$ec = $LASTEXITCODE

# Limpieza: si el run murio antes de consumirlo, un request huerfano contaminaria la
# siguiente sesion (leccion W2.5).
if (Test-Path $req) {
    Write-Host "[WARN] request no consumido; limpiando"
    Remove-Item $req -Force -ErrorAction SilentlyContinue
}
exit $ec
