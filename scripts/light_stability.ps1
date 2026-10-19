# light_stability.ps1 - EL TEST DE LUZ: VARIOS ANGULOS + FLUCTUACION, EN UNA CORRIDA.
#
# QUE ES (2026-10-19, pedido del General: "vuelve a los tests automaticos, yo diria que tomes fotos de
# distintos angulos en un mismo test para ver que se mantengan y no haya fluctuacion o bugs raros").
#
# UNA corrida = UNA escena + N fotos, cada una desde su propia camara. Y el test DECIDE:
#   - si dos fotos son de la MISMA camara (separadas en el tiempo) tienen que ser IGUALES
#     => ese es el CRITERIO DE FLUCTUACION: si la luz "fluctua", las dos PNG difieren;
#   - si dos fotos son de camaras DISTINTAS, la diferencia se informa (se espera que sea grande: son
#     puntos de vista distintos) y se deja la imagen de diferencias para que se vea a ojo.
#
# POR QUE ESTO Y NO "EL GENERAL MIRA LAS FOTOS": mirar es opinion; el numero es dato. ElGeneral ya
# reporto "fluctua" varias veces y cada vez hubo que perseguirlo a mano. Con este test, la fluctuacion
# es un PASS/FAIL, y las fotos de distintos angulos quedan como evidencia para el ojo.
#
# USO:
#   .\scripts\light_stability.ps1 -Name cueva -Cmds "tp @s ...;fill ..." -Cams "0 200 0 0 0;5 200 5 45 20;0 200 0 0 0"
#
# OJO: las camaras repetidas son las que forman el par de ESTABILIDAD (la 1 y la 3 del ejemplo).

param(
    [Parameter(Mandatory = $true)][string]$Name,
    [string]$Cmds = '',
    # [DELTA] 2026-10-19: la lista de camaras, separadas por ';'. La foto i se toma desde la camara i.
    # Si se deja vacia y la escena es predefinida, se usa la camara por defecto de esa escena.
    [string]$Cams = '',
    # [DELTA] 2026-10-19: ESCENAS PREDEFINIDAS (reproducibles). "custom" = la que venga en -Cmds.
    # La escena 'sol' es la que hace visible la sombra del sol/luna (F-SUN): al aire libre, con un
    # pilar, un mob (silueta) y una antorcha (el campo de irradiancia). OJO: hay que ABRIR el volumen
    # sobre la plataforma (fill ... air), si no la camara queda DENTRO del terreno y no hay cielo =>
    # el termino de cielo es 0 y no se ve ni la sombra del sol ni la luz del dia.
    # [DELTA] 2026-10-19 (tarde): la escena 'colina' = CON RELIEVE. La 'sol' es una PLATAFORMA PLANA
    # y con ella el corte de la cascada NO SE VE (el borde de la cascada es una recta en el suelo: en
    # una plataforma plana no hay nada que la delate). La 'colina' tiene un escalonado de 3 niveles,
    # dos arboles y un lago => hay sombras proyectadas de distinta longitud: si aparece el corte de la
    # cascada, se ve.
    [ValidateSet('custom', 'sol', 'cueva', 'colina')]
    [string]$Scene = 'custom',
    # [DELTA] 2026-10-19 (tarde): -1 = la hora de la ESCENA (la 'colina' usa 2000 = sol bajo =>
    # las sombras son largas y el corte se ve; las otras usan 18000 = medianoche => la luna).
    [int]$Daytime = -1,
    [int]$Wait = 60,
    [int]$Settle = 150,
    [int]$ShotStep = 30,
    [int]$View = 8,
    [int]$Person = 1,
    [string]$Seed = '1024',
    [switch]$Regen,
    # El criterio: % de pixeles que pueden cambiar entre dos fotos de la MISMA camara.
    [double]$MaxPct = 0.5,
    # [DELTA] 2026-10-19: region de interes ("x,y,w,h"). Vacia = el frame entero. Sirve para medir
    # la luz sin que la distraiga lo que se ANIMA en los bordes (hojas, nubes, el chat).
    # EL DEFAULT (medido 2026-10-19, 1920x1080): la region de la ESCENA sin el chat (abajo-izq) ni
    # el HUD (abajo). Con el frame entero el par de la misma camara daba 1,3 % (TODO el chat: el
    # `gamerule sendCommandFeedback false` no impidio el feedback) y con esta region da 0,00 %.
    [string]$Rect = '700,150,1200,600',
    # [DELTA] 2026-10-19: solo comparar (las PNG ya estan) => no relanza el cliente.
    [switch]$NoRun,
    [string[]]$Extra = @('-Dorganellium.render.backend=vulkan', '-Dorganellium.render.dynamicLight=true', '-Dorganellium.benchmark.expected=true')
)

$ErrorActionPreference = 'Stop'

$ScriptRoot = $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
$RunDir     = Join-Path $RepoRoot 'organellium-neoforge\run'
$ShotDir    = Join-Path $RepoRoot 'build\light-shots'
$ReqPath    = Join-Path $RunDir 'benchmark-request.txt'
$PngDir     = Join-Path $ShotDir 'screenshots'
$DiffDir    = Join-Path $ShotDir 'diffs'

if (-not (Test-Path $RunDir))  { New-Item -ItemType Directory -Path $RunDir  -Force | Out-Null }
if (-not (Test-Path $ShotDir)) { New-Item -ItemType Directory -Path $ShotDir -Force | Out-Null }
if (-not (Test-Path $DiffDir)) { New-Item -ItemType Directory -Path $DiffDir -Force | Out-Null }

$camList = @()
if ($Cams -ne '') {
    $camList = @($Cams.Split(';') | Where-Object { $_.Trim() -ne '' } | ForEach-Object { $_.Trim() })
}
if ($camList.Count -eq 0) {
    # [DELTA] 2026-10-19: la camara por defecto de cada escena.
    # POR QUE NO "pitch 50" (el que usaba antes): con la camara mirando tan hacia abajo, el pig y el
    # pilar quedaban FUERA del encuadre (el techo del frame a 15 grados bajo el horizonte y el pilar
    # estaba 30 grados por encima) => la foto no mostraba NADA y parecia que no habia sombra.
    # Con pitch 15-20 y 12 bloques de distancia, el bicho y su sombra quedan en el centro.
    # [DELTA] 2026-10-19 (tarde): OJO con el YAW. El `tp` del harness pone la ROTACION de la entidad,
    # pero la CAMARA del vendor gira 180 mas (`Camera.rotation()` = `getYRot() + 180`) => con yaw 0 la
    # camara mira hacia -Z (NORTE), no hacia +Z. Medido con la foto de la cueva: la antorcha (z=0)
    # sale en el centro desde la camara (z=6) con yaw 0.
    $camList = switch ($Scene) {
        'sol'    { @('0 98 12 0 15', '6 98 10 25 12', '0 98 12 0 15') }
        'cueva'  { @('0 201 6 0 25', '4 201 4 20 20', '0 201 6 0 25') }
        'colina' { @('0 100 18 0 18', '-14 96 -6 120 15', '0 100 18 0 18') }
        default  { @('0 98 12 0 15', '0 98 12 0 15') }
    }
}
$n = $camList.Count
if ($n -lt 1) {
    Write-Host "[FAIL] no hay camaras en -Cams"
    exit 1
}

# [DELTA] 2026-10-19: las escenas predefinidas. `gamerule sendCommandFeedback false` va SIEMPRE
# primero: sin el, el chat de la esquina (que cambia con cada comando) ensucia la comparacion y el
# test mide el chat, no la luz.
if ($Scene -eq 'sol') {
    # [DELTA] 2026-10-19 (tarde): el `tp` va PRIMERO. Antes los `fill` iban antes del `tp` => se
    # ejecutaban en una zona SIN CHUNKS CARGADOS (el jugador estaba en el spawn, lejos del origen) =>
    # "No blocks were filled" => la plataforma NO existia en las fotos (medido en la foto 'sol-mob-0').
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            'forceload add -2 -2 2 2;' +
            'tp @s 0 99 10 0 30;' +
            'time set 18000;' +
            'fill -14 95 -14 14 95 14 stone;' +
            'fill -14 96 -14 14 112 14 air;' +
            'fill -2 96 0 -2 104 0 stone;' +
            'summon minecraft:pig 2 96 2 {Tags:["orgtest"]};' +
            'data merge entity @e[tag=orgtest,limit=1] {NoAI:1b};' +
            'setblock -6 96 4 minecraft:torch;'
} elseif ($Scene -eq 'cueva') {
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            'forceload add -2 -2 2 2;' +
            'tp @s 0 201 6 0 30;' +
            'fill -10 200 -10 10 200 10 stone;' +
            'fill -10 201 -10 10 210 10 air;' +
            'fill -10 201 -10 10 210 -10 stone;' +
            'fill 2 201 0 2 206 0 stone;' +
            'setblock 0 201 0 minecraft:torch;'
} elseif ($Scene -eq 'colina') {
    # [DELTA] 2026-10-19 (tarde): LA ESCENA CON RELIEVE (F-SUN). Por que hace falta: el corte de la
    # cascada del CSM es el BORDE del cuadrado de la ortho => en el mundo es una RECTA. Sobre una
    # plataforma PLANA no hay nada que la delate (y con la 'sol' la plataforma ni se construia).
    # Aqui: 3 escalones (91/92/93), un lago al este y dos arboles => hay sombras proyectadas de
    # distinta longitud y el corte se ve SI aparece.
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            'forceload add -4 -4 4 4;' +
            'tp @s 0 100 18 0 20;' +
            'time set 2000;' +
            'time set 2000;' +
            'fill -22 88 -22 22 88 22 stone;' +
            'fill -22 89 -22 22 89 22 grass_block;' +
            'fill -22 90 -22 2 91 -14 dirt;' +
            'fill -22 92 -14 2 92 -8 dirt;' +
            'fill -22 90 -8 2 93 -2 dirt;' +
            'fill -22 91 -22 2 91 -14 grass_block;' +
            'fill -22 92 -14 2 92 -8 grass_block;' +
            'fill -22 93 -8 2 93 -2 grass_block;' +
            'fill 6 89 2 18 89 14 water;' +
            'fill -3 90 -4 -3 96 -4 stone;' +
            'setblock -6 94 -5 minecraft:oak_log;' +
            'setblock -6 95 -5 minecraft:oak_log;' +
            'setblock -6 96 -5 minecraft:oak_log;' +
            'setblock -6 97 -5 minecraft:oak_log;' +
            'setblock -6 98 -5 minecraft:oak_leaves;' +
            'setblock -7 98 -5 minecraft:oak_leaves;' +
            'setblock -5 98 -5 minecraft:oak_leaves;' +
            'setblock -6 98 -6 minecraft:oak_leaves;' +
            'setblock -6 98 -4 minecraft:oak_leaves;' +
            'setblock -12 93 -11 minecraft:oak_log;' +
            'setblock -12 94 -11 minecraft:oak_log;' +
            'setblock -12 95 -11 minecraft:oak_log;' +
            'setblock -12 96 -11 minecraft:oak_log;' +
            'setblock -12 97 -11 minecraft:oak_leaves;' +
            'setblock -13 97 -11 minecraft:oak_leaves;' +
            'setblock -11 97 -11 minecraft:oak_leaves;' +
            'setblock -12 97 -12 minecraft:oak_leaves;' +
            'setblock -12 97 -10 minecraft:oak_leaves;'
} else {
    # 'custom': la escena que venga. Se antepone el corte del feedback del chat.
    $Cmds = 'gamerule sendCommandFeedback false;' + $Cmds
}

# [DELTA] 2026-10-19 (tarde): la HORA de la escena (-1 = la de la escena). La 'colina' usa 2000
# (sol bajo => las sombras son largas y el corte se ve); las demas, 18000 (medianoche => la luna).
if ($Daytime -lt 0) {
    $Daytime = switch ($Scene) {
        'colina' { 2000 }
        default  { 18000 }
    }
}

if (-not $NoRun) {
    # Un cliente vivo se COME el request (bug medido 2026-10-18).
    $alive = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
    if ($alive) {
        Write-Host "[FAIL] hay un cliente del juego VIVO (PID $($alive.ProcessId -join ', ')). Cerrarlo antes."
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
        "shots=$n",
        "shotstep=$ShotStep",
        "view=$View",
        "person=$Person",
        "camseq=$($camList -join ';')"
    )
    if ($Cmds -ne '') { $lines += "cmds=$Cmds" }

    # ASCII explicito: el request es un archivo de datos simple.
    Set-Content -Path $ReqPath -Value $lines -Encoding ASCII

    $inGame = [Math]::Max(180, [int](($Wait + $Cmds.Split(';').Count + $Settle + $n * $ShotStep) / 20) + 180)
    # OJO: el margen tiene que cubrir el BUILD entero (compilar + test + jar = ~3 min cuando hay
    # cambios) + el arranque del cliente. Con 240 s el run se mataba ANTES de que el cliente
    # llegara al final (medido 2026-10-19: sin PNG y sin 'Benchmark screenshot complete').
    $timeoutSec = $inGame + 540

    Write-Host "[INFO] light_stability: name=$Name cams=$n settle=$Settle step=$ShotStep"
    Write-Host "[INFO] flags: $($Extra -join ' ')"
    & "$ScriptRoot\lib\run_gradle_task.ps1" -Task runClient -TimeoutSec $timeoutSec -ExtraArgs $Extra
    # OJO: el exit code de `runClient` NO es el gate. El teardown de Vulkan del vendor CRASHEA al
    # salir (exit -1073740791) => `gradlew` devuelve 1 aunque la corrida haya ido bien (medido
    # 2026-10-19: las 3 PNG estaban y el log decia "Benchmark screenshot complete"). El gate de
    # verdad es que las PNG existan (se comprueba abajo) y que el log tenga la linea de fin.
    $logPath = Join-Path $RepoRoot 'build\last-gradle.log'
    if (Test-Path $logPath) {
        $logTail = Get-Content $logPath -Tail 200 -ErrorAction SilentlyContinue
        if ($logTail -notmatch 'Benchmark screenshot complete') {
            Write-Host "[FAIL] el log no dice 'Benchmark screenshot complete' => la corrida no llego al final"
            Write-Host "       log: $logPath"
            exit 1
        }
    } else {
        Write-Host "[FAIL] no hay log en $logPath"
        exit 1
    }
}

# ---------------------------------------------------------------- comparacion
$shots = @()
for ($i = 0; $i -lt $n; $i++) {
    $p = Join-Path $PngDir ("{0}-{1}.png" -f $Name, $i)
    if (Test-Path $p) { $shots += $p } else { Write-Host "[FAIL] falta la foto: $p"; exit 1 }
}

$report = @()
$report += "# Test de luz: $Name"
$report += ""
$report += "- camaras: $($camList -join ' | ')"
$report += "- fotos: $($shots.Count)"
$report += "- criterio de fluctuacion: <= $MaxPct % de pixeles distintos entre fotos de la MISMA camara"
$report += ""
$report += "| par | camaras | % pixeles distintos | delta max | veredicto |"
$report += "|---|---|---|---|---|"

$fail = 0
$stablePairs = 0
for ($i = 0; $i -lt $shots.Count; $i++) {
    for ($j = $i + 1; $j -lt $shots.Count; $j++) {
        $sameCam = ($camList[$i] -eq $camList[$j])
        $diffOut = Join-Path $DiffDir ("{0}-{1}-{2}.png" -f $Name, $i, $j)
        $json = & "$ScriptRoot\png_diff.ps1" -A $shots[$i] -B $shots[$j] -DiffOut $diffOut -Json -Rect $Rect
        $obj = ($json | Select-Object -Last 1) | ConvertFrom-Json
        $verdict = 'info (angulos distintos)'
        if ($sameCam) {
            $stablePairs++
            if ($obj.pctChanged -le $MaxPct) {
                $verdict = 'ESTABLE'
            } else {
                $verdict = 'FLUCTUA'
                $fail++
            }
        }
        $camA = $camList[$i]
        $camB = $camList[$j]
        $report += "| $i-$j | $camA / $camB | $($obj.pctChanged) % | $($obj.maxDelta) | $verdict |"
        Write-Host ("[TEST] {0}-{1}  {2,8}%  delta {3,3}  {4}" -f $i, $j, $obj.pctChanged, $obj.maxDelta, $verdict)
    }
}

$report += ""
if ($stablePairs -eq 0) {
    $report += "> OJO: no hay ningun par de la MISMA camara => este test NO mide fluctuacion (solo angular)."
    Write-Host "[OJO] no hay par de la misma camara: no se midio fluctuacion"
} elseif ($fail -eq 0) {
    $report += "> **PASS**: los pares de la misma camara son iguales => la luz NO fluctua."
    Write-Host "[PASS] la luz NO fluctua ($stablePairs par(es) de la misma camara)"
} else {
    $report += "> **FAIL**: $fail par(es) de la misma camara difieren => la luz FLUCTUA."
    Write-Host "[FAIL] la luz fluctua ($fail de $stablePairs pares)"
}

$reportPath = Join-Path $ShotDir "$Name-report.md"
Set-Content -Path $reportPath -Value $report -Encoding UTF8
Write-Host "[INFO] informe => $reportPath"
Write-Host "[INFO] fotos   => $PngDir ($Name-*.png)"

if ($fail -gt 0) { exit 1 }
exit 0
