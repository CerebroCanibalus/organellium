# light_shot.ps1 - UNA CORRIDA = UNA ESCENA + CAPTURAS. El instrumento del trabajo visual.
#
# POR QUE EXISTE (2026-10-19, pedido del General: "como no voy a estar, toma screenshots para
# comprobar las cosas visualmente"): una mejora de RENDER no se verifica con un log. Se verifica
# MIRANDO. Pero "mirar" sin control no sirve: hay que poder comparar antes/despues, y para eso la
# escena tiene que ser la MISMA (misma seed, misma hora, misma camara, mismos bloques).
#
# QUE HACE: escribe `organellium-neoforge/run/benchmark-request.txt` con mode=screenshot y la ESCENA
# (comandos vanilla separados por `;`, uno por tick), lanza el cliente y deja los PNG en
# build/light-shots/screenshots/.
#
# USO:
#   .\scripts\light_shot.ps1 -Name cueva -Cmds "tp @s 0 203 0 0 0;fill -10 200 -10 10 210 10 stone;..."
#
# OJO con las comillas: los comandos llevan espacios. En PowerShell, `-Cmds` toma UNA cadena.

param(
    [Parameter(Mandatory = $true)][string]$Name,
    [string]$Cmds = '',
    [string]$Cam = '',
    # [DELTA] 2026-10-19: secuencia de camaras (una por foto), separadas por ';'. Si viene, MANDA
    # sobre -Cam. Es lo que usa el test multi-angulo (`light_stability.ps1`).
    [string]$CamSeq = '',
    [long]$Daytime = 18000,
    # [DELTA] P7 (2026-10-20): EL DIRECTORIO DE JUEGO de la corrida. El de por defecto es el `run`
    # COMPARTIDO con el arnés de worldgen (que escribe su propio request ahi y arranca el pregen:
    # measured 2026-10-20, el cliente de la prueba de luz arranco el pregen del arnés y se cerr solo
    # => la prueba no probaba nada). Con un directorio propio, la prueba de luz no se pisa con el arnés.
    [string]$GameDir = '',
    [int]$Wait = 60,
    [int]$Settle = 120,
    [int]$Shots = 2,
    [int]$ShotStep = 20,
    [int]$View = 8,
    [int]$Person = 1,
    [string]$Seed = '1024',
    [switch]$Regen,
    # Flags del juego. Por defecto: el backend canonico + la luz dinamica (el estado que se quiere
    # fotografiar). Se puede pisar con -Extra.
    [string[]]$Extra = @('-Dorganellium.render.backend=vulkan', '-Dorganellium.render.dynamicLight=true', '-Dorganellium.benchmark.expected=true')
)

$ErrorActionPreference = 'Stop'

$ScriptRoot = $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
if ($GameDir -eq '') { $GameDir = 'run' }
$RunDir     = Join-Path $RepoRoot ("organellium-neoforge\" + $GameDir)
$ShotDir    = Join-Path $RepoRoot 'build\light-shots'
$ReqPath    = Join-Path $RunDir 'benchmark-request.txt'

if (-not (Test-Path $RunDir))  { New-Item -ItemType Directory -Path $RunDir  -Force | Out-Null }
if (-not (Test-Path $ShotDir)) { New-Item -ItemType Directory -Path $ShotDir -Force | Out-Null }

# Un cliente vivo se COME el request (bug medido 2026-10-18: el run queda mudo y sin salida).
# El filtro es ESPECIFICO a proposito: el daemon de Gradle tambien es un java.exe y matarlo (o
# abortar por el) seria el error opuesto.
$alive = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
if ($alive) {
    Write-Host "[FAIL] hay un cliente del juego VIVO (PID $($alive.ProcessId -join ', '))."
    Write-Host "       Ese proceso se comeria el request. Cerrarlo ANTES (taskkill /T /F /PID <pid>)."
    exit 1
}

$lines = @(
    'mode=screenshot',
    "seed=$Seed",
    "regen=$($Regen.IsPresent.ToString().ToLower())",
    "outdir=$ShotDir",
    "shot=$Name",
    "daytime=$Daytime",
    "wait=$Wait",
    "settle=$Settle",
    "shots=$Shots",
    "shotstep=$ShotStep",
    "view=$View",
    "person=$Person"
)
if ($Cam -ne '')  { $lines += "cam=$Cam" }
if ($CamSeq -ne '') {
    # [DELTA] 2026-10-19: una camara por foto => el numero de fotos lo manda la secuencia.
    $lines += "camseq=$CamSeq"
    $lines += "shots=$($CamSeq.Split(';').Count)"
}
if ($Cmds -ne '') { $lines += "cmds=$Cmds" }

# ASCII explicito: el request es un archivo de datos simple (regla del proyecto: ASCII puro).
Set-Content -Path $ReqPath -Value $lines -Encoding ASCII

# Timeout: el mismo presupuesto que usa el autopilot, mas margen de arranque de JVM/Gradle.
$inGame = [Math]::Max(180, [int](($Wait + $Cmds.Split(';').Count + $Settle + $Shots * $ShotStep) / 20) + 180)
$timeoutSec = $inGame + 240

Write-Host "[INFO] light_shot: name=$Name daytime=$Daytime person=$Person view=$View shots=$Shots"
Write-Host "[INFO] escena: $($Cmds.Split(';').Count) comandos, settle=$Settle"
Write-Host "[INFO] capturas => $ShotDir\screenshots"
if ($Extra.Count -gt 0) { Write-Host "[INFO] flags: $($Extra -join ' ')" }
if ($GameDir -ne 'run') {
    # El cliente tiene que usar EL MISMO directorio que el request (si no, no lo encuentra), y cargar
    # el mundo solo (el autopiloto del modo `screenshot` espera a que haya un mundo).
    $Extra = @($Extra) + @("-Dorg.gameDir=$($GameDir -replace '\\','/')", '-Dorg.world=organellium-bench-1024')
    Write-Host "[INFO] directorio de juego: $GameDir (mundo: organellium-bench-1024)"
}

& "$ScriptRoot\lib\run_gradle_task.ps1" -Task runClient -TimeoutSec $timeoutSec -ExtraArgs $Extra -NoConfigCache

Write-Host "[INFO] PNGs:"
Get-ChildItem (Join-Path $ShotDir 'screenshots') -Filter "$Name*.png" -ErrorAction SilentlyContinue |
    ForEach-Object { Write-Host ("  " + $_.FullName + "  " + $_.Length + " B") }

exit $LASTEXITCODE
