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
        # [DELTA] 2026-10-19 (tarde): las camaras de la cueva, dentro de la sala nueva.
        #   cam 0 y 2 = la MISMA (la pareja de estabilidad): el lado de la antorcha, con el pilar
        #   delante => se ve la sombra del pilar en el suelo.
        #   cam 1 = el otro lado del MURO => tiene que estar OSCURO.
        'cueva'  { @('2 202 11 0 20', '12 202 6 90 15', '2 202 11 0 20') }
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
    # [DELTA] 2026-10-19 (tarde): OJO con el YAW. El `tp` del harness pone la ROTACION de la entidad,
    # pero la CAMARA del vendor gira 180 mas (`Camera.rotation()` = `getYRot() + 180`) => con yaw 0 la
    # camara mira hacia -Z (NORTE), no hacia +Z. Medido con la foto de la cueva: la antorcha (z=0)
    # sale en el centro desde la camara (z=6) con yaw 0.
    # [DELTA] 2026-10-19 (tarde): la `tp` va PRIMERO. Antes los `fill` iban antes del `tp` => se
    # ejecutaban en una zona SIN CHUNKS CARGADOS (el jugador estaba en el spawn, lejos del origen) =>
    # "No blocks were filled" => la plataforma NO existia en las fotos (medido en la foto 'sol-mob-0').
    # Y el volumen va DENTRO del chunk del jugador (x 1..14, z 1..14): un `fill` falla entero si
    # cualquier parte esta en un chunk sin cargar (medido 2026-10-19).
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            'tp @s 0 99 10 0 30;' +
            'wait 60;' +
            'time set 18000;' +
            'fill 1 95 1 14 95 14 stone;' +
            'fill 1 96 1 14 112 14 air;' +
            'fill 4 96 6 4 104 6 stone;' +
            'summon minecraft:pig 6 96 6 {Tags:["orgtest"]};' +
            'data merge entity @e[tag=orgtest,limit=1] {NoAI:1b};' +
            'setblock 6 96 4 minecraft:torch;'
} elseif ($Scene -eq 'cueva') {
    # [DELTA] 2026-10-19 (tarde): LA ESCENA, DENTRO DEL CHUNK DEL JUGADOR.
    #
    # POR QUE (medido): un `fill` falla ENTERO si CUALQUIER parte del volumen esta en un chunk que
    # el servidor no tiene cargado ("No blocks were filled"). La escena vieja iba de -10 a 10 => cruzaba
    # al chunk vecino (-1) => el servidor no lo tenia => el fill entero fallaba => LA ESCENA NO EXISTIA
    # y las fotos median el mundo por defecto. Ahora todo el volumen esta dentro del chunk del jugador
    # (x 1..14, z 1..14) => el servidor SI lo tiene => el fill funciona.
    #
    # LA ESCENA (sala partida en dos por un muro en x=8):
    #   - lado x<8: la antorcha (2,201,6) y un PILAR (3,201,6) => se ve la sombra del pilar en el suelo.
    #   - lado x>8: NADA => tiene que estar OSCURO (si la luz cruza el muro, el bug sigue vivo).
    #   - un pig (5,201,10) para la silueta (el DDA de las entidades).
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            'tp @s 0 201 6 0 30;' +
            'wait 60;' +
            'fill 1 200 1 14 200 14 stone;' +
            'fill 1 201 1 14 210 14 air;' +
            'fill 1 201 1 14 206 1 stone;' +
            'fill 8 200 1 8 206 14 stone;' +
            'fill 3 201 6 3 204 6 stone;' +
            'setblock 2 201 6 minecraft:torch;' +
            'summon minecraft:pig 5 201 10 {Tags:["orgtest"]};' +
            'data merge entity @e[tag=orgtest,limit=1] {NoAI:1b};'
} elseif ($Scene -eq 'colina') {
    # [DELTA] 2026-10-19 (tarde): LA ESCENA CON RELIEVE (F-SUN). Por que hace falta: el corte de la
    # cascada del CSM es el BORDE del cuadrado de la ortho => en el mundo es una RECTA. Sobre una
    # plataforma PLANA no hay nada que la delate (y con la 'sol' la plataforma ni se construia).
    # Aqui: 3 escalones (91/92/93), un lago al este y dos arboles => hay sombras proyectadas de
    # distinta longitud y el corte se ve SI aparece.
    $Cmds = 'gamerule sendCommandFeedback false;' +
            'gamerule doDaylightCycle false;' +
            # [DELTA] 2026-10-19 (tarde): el forceload tiene que cubrir LOS CHUNKS DE LA ESCENA.
            # La escena va de -22 a 22 => chunks -2..1 en los dos ejes => `add -2 -2 2 1` (el
            # `add -2 -2 2 2` de antes dejaba fuera el chunk z=1, que es donde esta el jugador).
            'forceload add -2 -2 2 1;' +
            'tp @s 0 100 18 0 20;' +
            # Y el wait tiene que cubrir la GENERACION de esos chunks (~16 chunks a 7,6 ch/s => >2 s).
            'wait 200;' +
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
    # La marca de arranque: el gate exige que el log sea POSTERIOR a esta (si no, acepta el log
    # viejo de la corrida anterior y se da por buena una corrida que ni arranco).
    $runStart = Get-Date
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
    # [DELTA] 2026-10-19 (tarde): `-x test` (y `-x check`): el `runClient` arrastra el task de tests
    # (el de la GPU, que dura 4 min y puede morir con el teardown de Vulkan) => la corrida visual se
    # caia ANTES de llegar al cliente (medido: "falta la foto", con el log del juego sin tocar).
    # Los tests son el gate del BUILD, no de la corrida visual: se corren aparte.
    $runArgs = @($Extra) + @('-x', 'test', '-x', 'check')
    & "$ScriptRoot\lib\run_gradle_task.ps1" -Task runClient -TimeoutSec $timeoutSec -ExtraArgs $runArgs
    # OJO: el exit code de `runClient` NO es el gate. El teardown de Vulkan del vendor CRASHEA al
    # salir (exit -1073740791) => `gradlew` devuelve 1 aunque la corrida haya ido bien (medido
    # 2026-10-19: las 3 PNG estaban y el log decia "Benchmark screenshot complete"). El gate de
    # verdad es que las PNG existan (se comprueba abajo) y que el log tenga la linea de fin.
    $logPath = Join-Path $RepoRoot 'build\last-gradle.log'
    # El gate de verdad: la linea de fin. Se mira PRIMERO el log del JUEGO (el autoritativo: el mod
    # loguea ahi) y despues el log de GRADLE (el stdout del cliente), ENTERO.
    # OJO (medido 2026-10-19): el "tail 200" del log de gradle se saltaba la linea => despues del
    # final salen cientos de lineas del teardown del cliente (y del volcado del crash de Vulkan) =>
    # la corrida se daba por FALLIDA aunque las 3 PNG estuvieran y el juego hubiera terminado bien.
    # OJO (medido 2026-10-19, otra vez): el log del juego puede ser VIEJO (de la corrida anterior) =>
    # si la corrida ni arranco, el gate lo daba por bueno. => el log tiene que ser POSTERIOR al
    # arranque de esta corrida.
    $gameLog = Join-Path $RunDir 'logs\latest.log'
    $found = $false
    foreach ($lp in @($gameLog, $logPath)) {
        if (Test-Path $lp) {
            $item = Get-Item $lp
            if ($item.LastWriteTime -lt $runStart) {
                Write-Host "[WARN] $lp es VIEJO ( $($item.LastWriteTime) < arranque $($runStart) ) => no cuenta"
                continue
            }
            $hit = Get-Content $lp -ErrorAction SilentlyContinue | Select-String -Pattern 'Benchmark screenshot complete' -Quiet
            if ($hit) { $found = $true; Write-Host "[OK] la linea de fin esta en $lp"; break }
        }
    }
    if (-not $found) {
        Write-Host "[FAIL] ningun log dice 'Benchmark screenshot complete' => la corrida no llego al final"
        Write-Host "       logs: $gameLog | $logPath"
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
