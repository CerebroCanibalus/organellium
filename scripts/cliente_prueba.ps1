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

# [DELTA] S5-V5 (2026-11-23) **CENSO ANTES DEL `checkout`, Y NO DESPUES.** Medido hoy: lanzar este
# script con un cliente vivo en el MISMO worktree hace `git checkout` debajo de el, el juego se cae
# ("Stopping!" en el log del que estaba jugando) y el arranque nuevo se queda a medias. Se mata por
# PID si el General lo pide; aqui solo se avisa y se para. (x_x)
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'organellium' }
if ($vivos) {
    Write-Host "CLIENTE VIVO:" -ForegroundColor Red
    $vivos | ForEach-Object { Write-Host ("  PID " + $_.ProcessId) }
    throw 'hay un java de organellium corriendo: cierralo antes de lanzar el cliente'
}

if (-not (Test-Path $Wt)) { throw ('no existe el worktree ' + $Wt) }

# [DELTA] (2026-11-19) **`-Sha HEAD` ERA EL HEAD DEL WORKTREE, NO EL DEL REPO.** El `checkout` corre
# DENTRO del worktree, asi que 'HEAD' se resolvia alli -en el commit que ese worktree tuviera
# aparcado-. Es la MISMA landmine que ya mordio a `luz_captura.ps1`. Se resuelve en el repo principal
# y despues se COMPRUEBA que el worktree quedo en ese commit. (x_x)
if ([string]::IsNullOrWhiteSpace($Sha) -or $Sha -eq 'HEAD') {
    Push-Location $Pri
    $Sha = (git rev-parse --short HEAD).Trim()
    Pop-Location
}
Push-Location $Wt
git checkout -q $Sha
if ($LASTEXITCODE -ne 0) { Pop-Location; throw ('checkout fallo en ' + $Sha) }
$head = (git rev-parse HEAD).Trim()
$want = (git rev-parse ($Sha + '^{commit}')).Trim()
Pop-Location
if ($head -ne $want) {
    throw ('el worktree quedo en ' + $head + ' y se pidio ' + $want)
}
Write-Host ('[cliente] worktree en ' + $head.Substring(0, 9)) -ForegroundColor Cyan

$run = Join-Path $Wt 'organellium-neoforge/run'
. (Join-Path $Pri 'scripts/lib/opciones_juego.ps1')
Set-OpcionesJuego -RunDir $run

# El harness de benchmark NO se activa: este cliente es para JUGAR (no se cierra solo).
Remove-Item (Join-Path $run 'benchmark-request.txt') -ErrorAction SilentlyContinue
$env:ORG_GRADLE_PROJECT_organellium_benchmark_expected = 'false'

Push-Location $Wt
$log = Join-Path $Wt 'run-client.log'
Write-Host ('[cliente] log: ' + $log) -ForegroundColor Cyan
# [DELTA] (2026-11-19) `--no-daemon`: medido - con daemon compartido, un `runClient` murio con
# "Gradle build daemon disappeared unexpectedly" y el cliente no llego a arrancar. El daemon no aporta
# nada aqui (una corrida larga) y su muerte se lleva al juego por delante. (x_x)
cmd /c (".\gradlew.bat --offline --no-daemon -Dorganellium.benchmark.expected=false " +
    ":organellium-neoforge:runClient > """ + $log + """ 2>&1")
Pop-Location
