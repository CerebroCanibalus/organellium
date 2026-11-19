# [DELTA] LUMINA 2.0 (2026-11-19) - LANZA EL CLIENTE DE PRUEBA (el que juega el General).
#
# POR QUE EXISTE: `run-client-normal.bat` hace `cd /d <neoforge-workspace>\organellium` (el repo
# PRINCIPAL), y las corridas se hacen en un WORKTREE con su propio `build/`. Ademas hay tres ajustes
# que el General pidio el 19-11 y que hay que dejar escritos ANTES de lanzar (el juego reescribe
# `options.txt` al salir): 30 FPS, sin vsync, sin pausa al perder el foco y sin sonido. Esa logica
# vive en `scripts/lib/opciones_juego.ps1`, compartida con el banco.
#
# USO:
#   scripts\cliente_prueba.ps1                       -> worktree organellium-luz en su HEAD
#   scripts\cliente_prueba.ps1 -Sha 01787cb1c        -> ese commit (checkout en el worktree)
#   scripts\cliente_prueba.ps1 -Wt D:/.../otro       -> otro worktree
#
# OJO: compila y lanza en el `build/` de ESE worktree. No lo lances si estas compilando ahi.
#
# ASCII puro. (o_-)

param(
    [string]$Sha = '',
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path $Wt)) { throw ('no existe el worktree ' + $Wt) }
if (-not [string]::IsNullOrWhiteSpace($Sha)) {
    Push-Location $Wt
    git checkout -q $Sha
    if ($LASTEXITCODE -ne 0) { Pop-Location; throw ('checkout fallo en ' + $Sha) }
    $head = (git rev-parse --short HEAD).Trim()
    Pop-Location
    Write-Host ('[cliente] worktree en ' + $head) -ForegroundColor Cyan
} else {
    Push-Location $Wt
    $head = (git rev-parse --short HEAD).Trim()
    Pop-Location
    Write-Host ('[cliente] worktree en ' + $head + ' (su HEAD)') -ForegroundColor Cyan
}

$run = Join-Path $Wt 'organellium-neoforge/run'
. (Join-Path $Pri 'scripts/lib/opciones_juego.ps1')
Set-OpcionesPrueba -RunDir $run

# El harness de benchmark NO se activa: este cliente es para JUGAR (no se cierra solo).
Remove-Item (Join-Path $run 'benchmark-request.txt') -ErrorAction SilentlyContinue
$env:ORG_GRADLE_PROJECT_organellium_benchmark_expected = 'false'

Push-Location $Wt
$log = Join-Path $Wt 'run-client.log'
Write-Host ('[cliente] log: ' + $log) -ForegroundColor Cyan
cmd /c (".\gradlew.bat --offline -Dorganellium.benchmark.expected=false " +
    ":organellium-neoforge:runClient > """ + $log + """ 2>&1")
Pop-Location
