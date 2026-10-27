# [DELTA] Organellium (2026-10-19) - captura de pantalla COMPARABLE para el trabajo visual.
#
# Por que un script: las capturas se comparan, y comparar exige mismas condiciones. El modo
# `screenshot` del autopilot fija HORA y CAMARA con comandos vanilla antes de disparar, asi que dos
# corridas con flags distintos (por ejemplo Q-1 on/off, o color de luz on/off) salen con la misma
# camara, la misma hora y la misma seed => se pueden poner lado a lado.
#
# Uso:
#   powershell scripts\screenshot.ps1 -Name L1-on  -Extra "-Dorganellium.render.sunDirectional=true"
#   powershell scripts\screenshot.ps1 -Name L1-off -Extra "-Dorganellium.render.sunDirectional=false"
#   powershell scripts\screenshot.ps1 -Name tarde -Daytime 12000 -Shots 2
#
# Salida: docs\plans\noche-2026-10-18\screenshots\<Name>[-0..n].png  (NO se borra: es el progreso)
param(
    [Parameter(Mandatory = $true)][string]$Name,
    [long]$Daytime = 6000,
    [int]$Shots = 3,
    [int]$Wait = 120,
    [int]$View = 12,
    [string]$Cam = "",
    # 1 = primera persona; 3 = tercera persona atras (necesaria para VER el sombreado de modelo L1).
    [int]$Person = 1,
    [string]$Extra = "",
    # El mundo del test se REUSA por defecto: regenerarlo cada vez es lento y ademas hace que las
    # capturas no sean comparables (otro terreno, otra altura de camara). -Regen solo cuando haga
    # falta terreno nuevo de verdad.
    [switch]$Regen
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$runDir = Join-Path $root 'organellium-neoforge\run'
$outDir = Join-Path $root 'docs\plans\noche-2026-10-18'
$req = Join-Path $runDir 'benchmark-request.txt'

New-Item -ItemType Directory -Force -Path $outDir | Out-Null
New-Item -ItemType Directory -Force -Path $runDir | Out-Null

$lines = @(
    'mode=screenshot',
    "shot=$Name",
    "outdir=$outDir",
    "daytime=$Daytime",
    "wait=$Wait",
    "shots=$Shots",
    'shotstep=20',
    "view=$View",
    "person=$Person",
    'seed=1024',
    # [DELTA] 2026-10-19: el mundo se reusa por defecto (el General lo pidio: un mundo unico para los
    # tests de luz). -Regen lo regenera cuando de verdad se necesita terreno nuevo.
    "regen=$($Regen.IsPresent.ToString().ToLower())"
)
if ($Cam -ne '') { $lines += "cam=$Cam" }
# [DELTA] encoding: ASCII sin BOM. El autopilot lee con StandardCharsets.UTF_8 y estas claves son
# ASCII puro, asi que no hay ambiguedad posible.
[System.IO.File]::WriteAllLines($req, $lines, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "[INFO] screenshot: name=$Name daytime=$Daytime shots=$Shots wait=$Wait view=$View"
Write-Host "[INFO] request: $req"
Write-Host "[INFO] salida:  $outDir\screenshots\"

# [DELTA] timeout: el subcomando `run` usa 120 s DUROS, que no alcanzan para crear mundo + esperar el
# mesh + capturar (medido: el mundo fresco tarda ~10 s y el mesh de view=12 bastante mas). Se llama al
# helper del proyecto con un timeout largo, que es el mismo camino que usa `profile`.
$timeoutSec = [int]($Wait / 20) + ($Shots * 20) + 420
Write-Host "[INFO] runClient con timeout ${timeoutSec}s"

if ($Extra -ne '') {
    & "$PSScriptRoot\lib\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec -ExtraArgs $Extra -NoConfigCache
} else {
    & "$PSScriptRoot\lib\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec
}

Write-Host "[INFO] capturas:"
Get-ChildItem -Path (Join-Path $outDir 'screenshots') -Filter "$Name*.png" -ErrorAction SilentlyContinue |
    ForEach-Object { '  ' + $_.Name + '  (' + [Math]::Round($_.Length / 1KB) + ' KB)' }
