# [DELTA] Organellium (2026-10-26) - Module: scripts
# RECORRIDO VISUAL DEL CORAL: camina por una ruta y saca una foto por parada.
#
# CRITERIO (orden del General): el objetivo NO es que se parezca a vanilla, es que NO SE VEA
# ROTO. Por eso no hay par de comparacion ni diff: hay N fotos a lo largo de un recorrido, y lo que
# se mira es si alguna muestra un artefacto (agua a distinta altura, terreno cortado, parche de
# bioma, seccion sin generar).
#
# MECANISMO: `mode=screenshot` del autopilot con `camseq` (una camara POR FOTO, hasta 24) y
# `shots`/`shotstep`. Los PNG salen `<nombre>-0.png`, `-1.png`... en `<outdir>/screenshots/`.
#
# TRES TRAMPAS QUE YA COSTARON CORRIDAS (2026-10-26), todas comprobadas:
#  1. El request va al GAMEDIR DEL CLIENTE (`organellium-neoforge/run`). En `run-light` el cliente no
#     lo ve y se queda en el MENU SIN ERROR.
#  2. Hay que COPIAR `scripts/benchmark-options.txt` a `run/options.txt`, o el cliente no entra solo.
#  3. Hay que BORRAR el mundo entre pasadas: con un mundo ya generado las fotos muestran chunks
#     guardados y la bandera `coral.enabled` no hace nada (solo afecta a chunks NUEVOS). (. _ .)
#
# USO:
#   .\scripts\coral_visual_shot.ps1                       # 6 fotos en linea recta, mira al frente
#   .\scripts\coral_visual_shot.ps1 -Shots 8 -Paso 48
#   .\scripts\coral_visual_shot.ps1 -NoBorrarMundo        # reusa el mundo (mas rapido, NO juzga gen)

param(
    [int]$Shots = 6,
    # Bloques entre paradas: "varias zonas". Con view alto cada parada ya ve 256 bloques alrededor.
    [int]$Paso = 64,
    # [DELTA] (2026-10-26, orden del General) 1,5 s POR FOTO (30 ticks) y nada mas: sirve para ver
    # si los chunks alcanzan a generarse a la vista elegida => tambien mide velocidad de generacion
    # VISUAL. Antes: wait=60 + settle=150 (10,5 s) y la corrida se hacia eterna.
    [int]$ShotStep = 30,
    [int]$Wait = 30,
    [int]$Settle = 0,
    [int]$Altura = 140,
    [double]$Pitch = 30,
    [double]$Yaw = 45,
    # [DELTA] (2026-10-26) RANGO DE VISION ALTO y FPS BAJOS: menos carga de render, mas chunks
    # pedidos por parada (que es lo que queremos ver generado).
    [int]$View = 16,
    [int]$Fps = 15,
    [int]$TimeoutSec = 1200,
    [string]$GameDir = 'run',
    [string]$ShotRoot = '',
    [string]$Nombre = 'coral',
    [switch]$NoBorrarMundo
)

$ErrorActionPreference = 'Stop'
$ScriptRoot = $PSScriptRoot
$RepoRoot = Split-Path -Parent $ScriptRoot
if (-not $ShotRoot) { $ShotRoot = Join-Path $RepoRoot 'build\visual' }
$ShotDir = Join-Path $ShotRoot 'screenshots'

$gameRoot = Join-Path (Join-Path $RepoRoot 'organellium-neoforge') $GameDir
$reqDir = $gameRoot
if (Test-Path $ShotDir) { Remove-Item $ShotDir -Recurse -Force }   # no comparar fotos viejas
New-Item -ItemType Directory -Path $ShotDir -Force | Out-Null

# --------------------------- flags al archivo del juego ---------------------------
$cfgDir = Join-Path $gameRoot 'config'
if (-not (Test-Path $cfgDir)) { New-Item -ItemType Directory -Path $cfgDir -Force | Out-Null }
$cfg = Join-Path $cfgDir 'organellium-engine.properties'
$lines = @()
if (Test-Path $cfg) { $lines = @(Get-Content $cfg -ErrorAction SilentlyContinue) }
$encontrado = $false
for ($i = 0; $i -lt $lines.Count; $i++) {
    if ($lines[$i] -match '^\s*organellium\.coral\.enabled\s*=') {
        $lines[$i] = 'organellium.coral.enabled=true'; $encontrado = $true; break
    }
}
if (-not $encontrado) { $lines += 'organellium.coral.enabled=true' }
Set-Content -Path $cfg -Value $lines -Encoding ASCII
Write-Host "[INFO] engine-props: organellium.coral.enabled=true"

# --------------------------- mundo ---------------------------
if (-not $NoBorrarMundo) {
    $mundo = Join-Path (Join-Path $gameRoot 'saves') 'organellium-bench-1024'
    if (Test-Path $mundo) { Remove-Item $mundo -Recurse -Force; Write-Host "[INFO] mundo borrado (generar de cero)" }
}

# --------------------------- ruta: una camara por foto ---------------------------
$seq = @()
for ($k = 0; $k -lt $Shots; $k++) {
    $x = $k * $Paso
    $seq += ("{0} {1} 0 {2} {3}" -f $x, $Altura, $Yaw, $Pitch)
}
$camseq = $seq -join ';'
Write-Host "[INFO] ruta ($Shots paradas, paso $Paso): $camseq"

# --------------------------- el request del autopilot ---------------------------
$opts = Join-Path $ScriptRoot 'benchmark-options.txt'
$destOpts = Join-Path $reqDir 'options.txt'
if (Test-Path $opts) {
    # [DELTA] (2026-10-26) VISTA ALTA + FPS BAJOS (orden del General): el render deja de ser el
    # cuello y cada parada pide muchos chunks, que es lo que queremos VER generado. Las opciones
    # del harness se copian y se parchean; el cliente las lee de aqui, no de -D. (¬‿¬)
    $ol = @(Get-Content $opts)
    for ($i = 0; $i -lt $ol.Count; $i++) {
        if ($ol[$i] -match '^maxFps:') { $ol[$i] = "maxFps:$Fps" }
        if ($ol[$i] -match '^renderDistance:') { $ol[$i] = "renderDistance:$View" }
    }
    Set-Content -Path $destOpts -Value $ol -Encoding ASCII
    Write-Host "[INFO] options: maxFps=$Fps renderDistance=$View"
}
$reqLines = @(
    'mode=screenshot',
    'seed=1024',
    'regen=false',
    "outdir=$ShotRoot",
    "shot=$Nombre",
    'daytime=6000',
    "wait=$Wait",
    "settle=$Settle",
    "shots=$Shots",
    "shotstep=$ShotStep",
    'view=' + $View,
    'person=1',
    # [DELTA] (2026-10-26) SPECTATOR: con `person=1` el jugador CAE desde la altura de la camara
    # hasta el suelo antes de la foto (medido: y=140 -> foto a nivel de suelo, y una parada con la
    # camara DENTRO de un cerro). En spectator se queda donde se le teletransporta. (¬_¬)
    'cmds=gamemode spectator',
    "camseq=$camseq"
)
$reqPath = Join-Path $reqDir 'benchmark-request.txt'
Set-Content -Path $reqPath -Value $reqLines -Encoding ASCII
Write-Host "[INFO] request: $reqPath"

# --------------------------- el disparo ---------------------------
Write-Host "[INFO] runClient (coral) timeout=${TimeoutSec}s"
# [DELTA] (2026-10-26) Los flags del MOTOR por -D (build.gradle los reenvia al runClient).
# `lattice.linea` es el camino nuevo y va OFF por defecto: aqui se enciende para la corrida.
$flags = @(
    '-Dorganellium.coral.lattice.linea=true',
    '-Dorganellium.coral.motor.demanda=true'
)
& (Join-Path $ScriptRoot 'lib\run_gradle_task.ps1') -Task runClient -TimeoutSec $TimeoutSec -NoConfigCache -ExtraArgs $flags

# --------------------------- que salio ---------------------------
$pngs = @(Get-ChildItem $ShotDir -Filter *.png -ErrorAction SilentlyContinue | Sort-Object Name)
if ($pngs.Count -eq 0) {
    Write-Host "[FAIL] no se genero ninguna foto en $ShotDir"
    exit 1
}
Write-Host "[OK] $($pngs.Count) foto(s):"
foreach ($p in $pngs) { Write-Host ("  {0}  ({1} KB)" -f $p.Name, [math]::Round($p.Length / 1KB, 0)) }
if ($pngs.Count -lt $Shots) {
    Write-Host "[WARN] se pidieron $Shots y salieron $($pngs.Count): el autopilot corto antes (mira el log)"
}
