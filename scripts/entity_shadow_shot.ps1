# entity_shadow_shot.ps1 - LA SOMBRA DE LAS ENTIDADES, VERIFICADA SIN QUE NADIE MOVIDA NADA.
#
# POR QUE EXISTE (2026-10-21, pedido del General: "automatiza los testeos por ahora para que no
# tenga que andar moviendo"): una sombra de entidad es un efecto VISUAL => se verifica mirando. Pero
# "mirar" sin control no vale: hay que poder comparar CON y SIN la entidad, con la MISMA escena
# (misma seed, misma hora, misma camara) => si solo se mueve el mob, la foto "sin sombra" no existe.
#
# QUE HACE: dos corridas de captura (la misma escena, una con el mob y otra sin el) + el diff
# numerico de la region del suelo donde la sombra DEBERIA caer. El veredicto sale solo.
#
# USO:
#   .\scripts\entity_shadow_shot.ps1
#   .\scripts\entity_shadow_shot.ps1 -Only con          (una sola captura, para depurar la escena)
#   .\scripts\entity_shadow_shot.ps1 -Extra @('-Dorganellium.light.entityShadow=false')  (el A/B)
#
# SALIDA: PASS/FAIL + el % de pixeles que cambian en la region del suelo.
# CODIGO DE SALIDA: 0 = PASS (la sombra aparece), 1 = FAIL, 2 = no se pudo medir.
#
# OJO CON LOS FLAGS (regla del General: avisar de los que bajan FPS): este script usa
# `-Dorganellium.render.dynamicLight=true` y `-Dorganellium.light.entityShadow=true`. NINGUNO baja el
# FPS (todo el calculo de la sombra es de GPU). NO usa la sonda `[FieldProbe]` (esa baja el FPS).

param(
    # [DELTA] 2026-10-21: flags extra del juego (para el A/B).
    [string[]]$Extra = @(),
    # La region de interes (x,y,w,h en pixeles) donde se mide la sombra. Por defecto: el suelo DEBAJO
    # del mob (la sombra cae al sur, hacia la camara, con la fuente al norte) y SIN el mob encima
    # (si el mob esta en la region, el diff mide al mob, no a su sombra: medido el 2026-10-21).
    [string]$Rect = '',
    # El umbral de "cambio" (0..255) del diff.
    [int]$Threshold = 8,
    # El % minimo de pixeles que tienen que cambiar para dar el PASS.
    # OJO: el umbral es 3% porque la sombra ahora es la SILUETA EXACTA (con el SDF), que es mas
    # PEQUEÑA que la mancha de la caja: medido el 2026-10-21 => con la sombra ON da 5,52% y con la
    # sombra OFF da 0,55% (ruido). Un umbral de 5% daba PASS por los pelos.
    [double]$MinPct = 3,
    [int]$Wait = 90,
    [int]$Settle = 150,
    # El timeout de cada corrida (la escena del proyecto es pesada: ~9.000 bloques y el mundo del
    # arnes tiene que generarlos; con el presupuesto del `light_shot` (434 s) no llegaba a la foto).
    [int]$TimeoutSec = 900,
    # [DELTA] 2026-10-21: EL DIRECTORIO DE JUEGO. `run-light` (el del arnés de worldgen: el mundo
    # limpio de la semilla 1024) y NO el `run` compartido (el "New World" tarda mucho en cargar y el
    # mundo se regenera cada vez => el cliente no llegaba a la captura: medido el 2026-10-21, la
    # corrida se comio el timeout de 429 s sin sacar ni una foto).
    [string]$GameDir = 'run-light',
    # No mata el cliente que haya vivo (por defecto el script lo mata: es su cliente de pruebas).
    [switch]$KeepAlive,
    # [DELTA] 2026-10-21: UNA SOLA captura (para depurar la escena sin correr el diff). Con
    # 'con' = la escena con el mob; con 'sin' = sin el mob.
    [ValidateSet('', 'con', 'sin')][string]$Only = '',
    # [DELTA] 2026-10-21: LA CAMARA (x y z yaw pitch). Por defecto, la de siempre (la sala entera).
    # Con una mas cerca se ve la silueta de la zombi y su sombra en primer plano.
    [string]$Cam = '0 106 18 180 18',
    # [DELTA] 2026-10-21: el nombre del PNG (para tener varias capturas de la misma escena).
    [string]$ShotName = ''
)

$ErrorActionPreference = 'Stop'

# [DELTA] P8-ter (2026-10-21): LOS FLAGS AL ARCHIVO DEL JUEGO (`config/organellium-engine.properties`).
#
# POR QUE: el camino de pruebas pasa los flags por -D al GRADLE, y el CACHE DE CONFIGURACION de Gradle
# puede reusar una configuracion vieja => el cliente recibe el valor de la corrida que creo la cache
# (medido el 2026-10-21: `-Dorganellium.light.shadow.lattice=2` llego como 1, y el A/B "sombra OFF"
# podia no apagar la sombra => una medicion que miente). El cliente lee el archivo cuando no hay -D
# explicito => escribiendo ahi, el instrumento es INMUNE al cache.
#
# QUE HACE: traduce cada `-Dclave=valor` del -Extra a una linea `clave=valor` del archivo (crea el
# archivo si no existe; REEMPLAZA la linea si la clave ya estaba; no toca las demas claves).
function Set-EngineProps {
    param([hashtable]$Props, [string]$GameDir)
    if (-not $Props -or $Props.Count -eq 0) { return }
    $cfgDir = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'config'
    $cfg = Join-Path $cfgDir 'organellium-engine.properties'
    if (-not (Test-Path $cfgDir)) { New-Item -ItemType Directory -Path $cfgDir -Force | Out-Null }
    $lines = @()
    if (Test-Path $cfg) { $lines = Get-Content $cfg -ErrorAction SilentlyContinue }
    foreach ($k in $Props.Keys) {
        $val = $Props[$k]
        $found = $false
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match ('^\s*' + [regex]::Escape($k) + '\s*=')) {
                $lines[$i] = "$k=$val"; $found = $true; break
            }
        }
        if (-not $found) { $lines += "$k=$val" }
        Write-Host "[INFO] engine-props: $k=$val (archivo del juego)"
    }
    Set-Content -Path $cfg -Value $lines -Encoding ASCII
}

# [DELTA] LUMINA (2026-10-21): las claves de la ILUMINACION van a SU archivo
# (`config/organellium-light.properties`), que es el que las posee (las perillas del menu de
# opciones). Si fueran al archivo del motor, el archivo de LUMINA (que siempre trae su
# `resolution=1`) las pisaria => el A/B mediria otra cosa (el fallo de P8-ter, otra vez).
function Set-LuminaProps {
    param([hashtable]$Props, [string]$GameDir)
    if (-not $Props -or $Props.Count -eq 0) { return }
    $cfgDir = Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') (Join-Path $GameDir 'config')
    $cfg = Join-Path $cfgDir 'organellium-light.properties'
    if (-not (Test-Path $cfgDir)) { New-Item -ItemType Directory -Path $cfgDir -Force | Out-Null }
    $lines = @()
    if (Test-Path $cfg) { $lines = Get-Content $cfg -ErrorAction SilentlyContinue }
    foreach ($k in $Props.Keys) {
        $val = $Props[$k]
        $found = $false
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match ('^\s*' + [regex]::Escape($k) + '\s*=')) {
                $lines[$i] = "$k=$val"; $found = $true; break
            }
        }
        if (-not $found) { $lines += "$k=$val" }
        Write-Host "[INFO] lumina-props: $k=$val (archivo del juego)"
    }
    Set-Content -Path $cfg -Value $lines -Encoding ASCII
}

# [DELTA] 2026-10-21: el script es el DUEÑO del cliente de pruebas => mata el cliente que haya
# vivo (si no, ese proceso se COME el `benchmark-request.txt` y la corrida no mide nada: fue lo que
# paso la primera vez). Con `-KeepAlive` no se mata (para depurar a mano).
# [DELTA] 2026-10-21: EL ARNES MATABA EL CLIENTE VIVO SOLO AL PRINCIPIO => DOS CLIENTES A LA VEZ.
#
# EL SINTOMA (medido el 2026-10-21): el log dice "El proceso no tiene acceso al archivo porque otro
# proceso tiene bloqueada una parte del archivo" => dos clientes escribiendo el MISMO `latest.log` y
# peleando por el `benchmark-request.txt` => la captura sale de la corrida equivocada (la foto del
# "con mob" era la del "sin mob" en otro sitio) => el diff da 0,03% y el test dice FAIL sin que la
# sombra tenga nada que ver.
#
# POR QUE PASABA: el `runClient` del PRIMER disparo deja el cliente vivo un rato (el crash del
# teardown de Vulkan es al final, y el proceso puede tardar en morir) => el segundo disparo arranca
# con el primero todavia en pie.
#
# EL ARREGLO: matar al cliente vivo ANTES DE CADA disparo (no solo al principio) y ESPERAR a que
# muera de verdad.
function Stop-AliveClients {
    $alive = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
    foreach ($p in $alive) {
        Write-Host "[INFO] entity_shadow_shot: matando el cliente vivo (PID $($p.ProcessId))"
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    }
    # Y ESPERAR a que se mueran de verdad (un zombie de 3 s suffitia para corromper la corrida).
    for ($i = 0; $i -lt 15; $i++) {
        $left = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
        if (-not $left) { break }
        Start-Sleep -Seconds 1
    }
    # Y QUE NO QUEDE EL LOG BLOQUEADO: si el cliente anterior sigue con el `latest.log` abierto, el
    # nuevo falla al escribirlo ("otro proceso tiene bloqueada una parte del archivo") y la captura
    # se pierde.
    for ($i = 0; $i -lt 10; $i++) {
        $log = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'logs\latest.log'
        if (-not (Test-Path $log)) { break }
        try {
            $fs = [System.IO.File]::Open($log, 'Open', 'ReadWrite', 'None')
            $fs.Close()
            break
        } catch {
            Start-Sleep -Seconds 1
        }
    }
}

if (-not $KeepAlive) {
    # OJO: el filtro tiene que ser EXACTAMENTE el de `light_shot.ps1` (si no, el cliente vivo se
    # escapa y se come el `benchmark-request.txt` => la corrida no mide nada).
    Stop-AliveClients
}

# [DELTA] P8-ter (2026-10-21): RESTAURAR EL ARCHIVO DE FLAGS al terminar (el directorio de juego es
# compartido: si se deja el lattice de esta corrida, la siguiente mide con otro nivel).
function Restore-EngineProps {
    if ($null -ne $script:origCfg) {
        Set-Content -Path $script:cfgPath -Value $script:origCfg -Encoding ASCII -NoNewline
    } elseif (Test-Path $script:cfgPath) {
        Remove-Item $script:cfgPath -Force -ErrorAction SilentlyContinue
    }
    # [DELTA] LUMINA (2026-10-21): el archivo de iluminacion tambien se restaura (si no, la
    # siguiente corrida mide con el nivel de esta).
    if ($null -ne $script:origLumCfg) {
        Set-Content -Path $script:lumCfgPath -Value $script:origLumCfg -Encoding ASCII -NoNewline
    } elseif (Test-Path $script:lumCfgPath) {
        Remove-Item $script:lumCfgPath -Force -ErrorAction SilentlyContinue
    }
}

$ScriptRoot = $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
# OJO: el autopilot mete el PNG en `outdir/screenshots/<shot>.png` => el `outdir` del request tiene que
# ser la CARPETA PADRE (si no, el PNG cae en `screenshots/screenshots/` y no se encuentra: medido el
# 2026-10-21, dos corridas "sin captura" que SI habian capturado).
$ShotRoot   = Join-Path $RepoRoot 'build\light-shots'
$ShotDir    = Join-Path $ShotRoot 'screenshots'
if (-not (Test-Path $ShotDir)) { New-Item -ItemType Directory -Path $ShotDir -Force | Out-Null }

# LA ESCENA: LA MISMA DEL PROYECTO (`LightTestRunner.sendScene`: la sala con antorcha, muro y pilar a
# medianoche). NO se inventa otra: esa ya funciona (y la usa `/organellium light scene`).
#   - la camara: 0,106,18 mirando al norte y hacia abajo => se ve la sala entera;
#   - el MURO en x=10 (parte este de la sala) y el PILAR en -5,100,0.
# OJO: `difficulty normal` ANTES de summonar: en modo PACIFICO los mobs hostiles (el zombie)
# desaparecen al instante => el summon no servia de nada y no habia ningun mob en la lista (ni un log
# de su modelo): medido el 2026-10-21. Y `doMobSpawning false` para que no llene el mundo de mobs.
$base = 'tp @s 0 106 18 180 18;gamemode spectator;difficulty normal;gamerule doMobSpawning false;fill -10 99 -10 10 109 10 stone;fill -10 100 -10 10 109 10 air;fill 10 99 -10 10 103 10 stone;fill -5 100 0 -5 103 0 stone;time set midnight;gamerule doDaylightCycle false'
# [DELTA] 2026-10-21: LA FUENTE DE LUZ DEL MOB (un glowstone al NORTE, a la altura del pecho) Y
# **SE BORRA LA ANTORCHA VIEJA** (que se quedaba en el mundo de las corridas anteriores).
#
# POR QUE (medido el 2026-10-21, la causa de que la sombra saliera hacia el NORTE): con la antorcha
# de la escena (en (0,100,2), a la altura de los PIES del mob en (0,101,4)) la luz le llegaba AL MOB
# DE ABAJO => la sombra se proyectaba HACIA ARRIBA => flotaba en el aire y nunca tocaba el suelo.
# Y ADEMAS: la antorcha (nivel 14, distancia 2 => i255=218) le GANABA al glowstone (nivel 15,
# distancia 4 => i255=187) => el "emisor dominante" era la antorcha, no el glowstone => la sombra
# apuntaba hacia la antorcha (al norte) y no hacia el sur (hacia la camara) => invisible en la region
# que mide el test. => hay que BORRARLA (`setblock ... air`) para que la unica fuente sea el glowstone.
$fuente = 'setblock 0 100 2 air;setblock 0 102 0 minecraft:glowstone'
# EL MOB va en (0,101,4) (a 14 de la camara => se ve de tamano decente), ENCERRADO en un hueco de 1x2
# con BARRIERS (que son TRANSPARENTES => la jaula no tapa la silueta; con stone el mob se veia
# "volteado"/tapado) y ABIERTO AL SUR (hacia la camara).
# OJO 1: el hueco es de y=101..102 => el zombie se spawnea en (0,101,4) (pies en 101); spawneado en
# 100 quedaba medio enterrado (medido el 2026-10-21: "la caja esta volteada").
# OJO 2 (medido el 2026-10-21): el `kill @e` AL PRINCIPIO NO MATA a los zombies que ya estan en el
# MUNDO GUARDADO (si su chunk no esta cargado, el servidor no los tiene en memoria => no hay nada que
# matar; y cuando el chunk carga, el zombie vuelve). => el `kill` va DESPUES de un `wait` (para que
# el chunk este cargado) y se repite. Sin esto, la escena "sin mob" salia CON mob => el diff daba
# 0,000% y el FAIL no tenia nada que ver con la sombra.
$jaula = 'fill -1 100 3 1 100 5 barrier;fill -1 101 3 -1 102 5 barrier;fill 1 101 3 1 102 5 barrier;fill -1 101 5 1 102 5 barrier'
# [DELTA] 2026-10-21: EL MOB CONGELADO (`NoAI`), porque SINLO el test NO ES DETERMINISTA: el zombie
# camina (la jaula esta abierta por el norte) => su sombra cambia de sitio entre las dos capturas
# => el diff mide el movement, no la sombra (medido el 2026-10-21: la sombra salia en un sitio y al
# dia siguiente en otro).
$conMob = "kill @e[type=zombie];$base;wait 40;kill @e[type=zombie];$fuente;$jaula;summon minecraft:zombie 0 101 4;wait 20;data merge entity @e[type=zombie,limit=1] {NoAI:1b}"
$sinMob = "kill @e[type=zombie];$base;wait 40;kill @e[type=zombie];$fuente"

# LA CAMARA: al sur, mirando al NORTE (yaw 180: en Minecraft el yaw 0 mira al SUR) y hacia abajo.
# [DELTA] 2026-10-21: es un PARAMETRO (`-Cam`) => se puede pedir una foto con la zombi mas cerca.
$cam = $Cam
# [DELTA] 2026-10-21: el nombre del PNG (parametro `-ShotName`; si no, el de siempre).
if ($ShotName -eq '') { $ShotName = 'eshadow-con-mob' }

$flags = @(
    '-Dorganellium.render.backend=vulkan',
    '-Dorganellium.render.dynamicLight=true',
    '-Dorganellium.lumina.entityShadows=true',
    '-Dorganellium.benchmark.expected=true',
    "-Dorg.gameDir=$($GameDir -replace '\\','/')",
    '-Dorg.world=organellium-bench-1024'
) + $Extra

# [DELTA] P8-ter (2026-10-21): LAS FLAGS QUE VAN POR EL ARCHIVO DEL JUEGO (no por -D).
#
# POR QUE: el -D MANDA sobre el archivo (el contrato del archivo) => si el -D llega con el valor
# VIEJO (el cache de configuracion de Gradle reusado), PISA el valor nuevo => el A/B mediria otra
# cosa (medido el 2026-10-21: el lattice 2 llego como 1). => las claves que el cliente lee del ARCHIVO
# (`config/organellium-engine.properties`) se SACAN del -D y van SOLO al archivo => el instrumento es
# INMUNE al cache. (El -Extra manda sobre el valor de la lista base: es el A/B.)
$script:FILE_KEYS = @(
    'organellium.light.shadow.debug',
    'organellium.render.dynamicLight'
)
# [DELTA] LUMINA (2026-10-21): las claves de la iluminacion van a SU propio archivo.
$script:LUMINA_FILE_KEYS = @(
    'organellium.lumina.resolution',
    'organellium.lumina.entityShadows',
    'organellium.lumina.enabled',
    'organellium.lumina.blockShadows'
)
$script:fileProps = @{}
$script:luminaProps = @{}
$keepFlags = @()
foreach ($f in $flags) {
    if ($f -match '^-D([^=]+)=(.*)$') {
        if ($script:FILE_KEYS -contains $Matches[1]) {
            $script:fileProps[$Matches[1]] = $Matches[2]
        } elseif ($script:LUMINA_FILE_KEYS -contains $Matches[1]) {
            $script:luminaProps[$Matches[1]] = $Matches[2]
        } else {
            $keepFlags += $f
        }
    } else {
        $keepFlags += $f
    }
}
$flags = $keepFlags
# [DELTA] P8-ter (2026-10-21): EL LATTICE SE FIJA SIEMPRE (1 por defecto) y el archivo se RESTAURA al
# terminar. POR QUE: el archivo del juego es persistente => la corrida anterior dejaba su lattice
# (medido el 2026-10-21: una corrida creed estar en N=1 y corrio en N=2 => una medicion que miente).
if (-not $script:luminaProps.ContainsKey('organellium.lumina.resolution')) {
    $script:luminaProps['organellium.lumina.resolution'] = '1'
}
# El archivo original (para restaurarlo al terminar).
$script:origCfg = $null
$script:origLumCfg = $null
$script:cfgPath = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'config\organellium-engine.properties'
$script:lumCfgPath = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'config\organellium-light.properties'
if (Test-Path $script:cfgPath) { $script:origCfg = Get-Content $script:cfgPath -Raw }
if (Test-Path $script:lumCfgPath) { $script:origLumCfg = Get-Content $script:lumCfgPath -Raw }

# EL REQUEST (el mismo formato que escribe `light_shot.ps1`, pero lo escribimos NOSOTROS porque
# necesitamos un timeout MAYOR: la escena del proyecto es PESADA (el `fill` de la sala son ~9.000
# bloques y el mundo del arnes tiene que generarlos) => con el presupuesto del `light_shot` (434 s) el
# cliente no llegaba a la foto: medido el 2026-10-21, dos corridas sin ni una captura).
$reqDir = Join-Path $RepoRoot ("organellium-neoforge\" + $GameDir)
if (-not (Test-Path $reqDir)) { New-Item -ItemType Directory -Path $reqDir -Force | Out-Null }
$ReqPath = Join-Path $reqDir 'benchmark-request.txt'

function Write-Request([string]$name, [string]$cmds) {
    $lines = @(
        'mode=screenshot',
        'seed=1024',
        'regen=false',
        "outdir=$ShotRoot",
        "shot=$name",
        'daytime=18000',
        "wait=$Wait",
        "settle=$Settle",
        'shots=1',
        'shotstep=20',
        'view=8',
        'person=1',
        "cam=$cam",
        "cmds=$cmds"
    )
    Set-Content -Path $ReqPath -Value $lines -Encoding ASCII
}

function Invoke-Shot([string]$name, [string]$cmds) {
    Write-Host "[INFO] entity_shadow_shot: la escena $name (timeout $TimeoutSec s)"
    # [DELTA] P8-ter (2026-10-21): ANTES DE CADA DISPARO, LOS FLAGS AL ARCHIVO DEL JUEGO.
    #
    # POR QUE (el bug que costo una tarde): los flags que llegan por -D al GRADLE pasan por el
    # CACHE DE CONFIGURACION de Gradle, que puede reusar una configuracion vieja => el cliente recibe
    # el valor de la corrida que creo la cache (medido: `-D...shadow.lattice=2` llego como 1, y el
    # A/B "sombra OFF" podia no apagar la sombra => una medicion que miente).
    # El cliente lee las flags del ARCHIVO (`config/organellium-engine.properties`) cuando no hay -D
    # explicito => escribiendolas ahi, el instrumento es inmune al cache.
    Set-EngineProps -Props $script:fileProps -GameDir $GameDir
# [DELTA] LUMINA (2026-10-21): las claves de iluminacion van a SU archivo.
Set-LuminaProps -Props $script:luminaProps -GameDir $GameDir
    # [DELTA] 2026-10-21: matar al cliente vivo ANTES de cada disparo (si no, dos clientes a la vez
    # se pelean por el log y por el `benchmark-request.txt` => la captura es de la corrida
    # equivocada; medido: el diff dio 0,03% y el FAIL no tenia nada que ver con la sombra).
    if (-not $KeepAlive) { Stop-AliveClients }
    Write-Request $name $cmds
    # El exit code NO se propaga: el cliente CRASHEA al salir (el teardown de Vulkan: -1073740791, el
    # crash conocido del proyecto) => el gradle sale con 1 aunque la captura este hecha. Lo que manda
    # es que el PNG exista.
    & "$ScriptRoot\lib\run_gradle_task.ps1" -Task runClient -TimeoutSec $TimeoutSec -ExtraArgs $flags -NoConfigCache
}

# OJO: se BORRAN los PNGs viejos ANTES de capturar: si la captura falla, el diff compararia las
# imagenes de la corrida anterior (medido el 2026-10-21: un "PASS" comparando imagenes de corridas
# distintas).
# [DELTA] P8-ter (2026-10-21): VERIFICAR EL VALOR EFECTIVO DEL LATTICE (el log lo dice:
# "sombra: lattice=N"). POR QUE: un A/B que no verifica el valor efectivo del flag NO es un A/B
# (medido el 2026-10-21: la corrida "N=1" arranco con `lattice=4` porque el cache de configuracion
# de Gradle reenviaba el valor viejo por -D, que PISA al archivo del juego).
$wantLat = $script:luminaProps['organellium.lumina.resolution']
$effLat = $null
$latLog = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'logs\latest.log'
if (Test-Path $latLog) {
    $m = Get-Content $latLog | Select-String -Pattern 'sombra: lattice=(\d+)' | Select-Object -Last 1
    if ($m) { $effLat = $Matches[1] }
}
if ($null -ne $wantLat -and $effLat -ne $wantLat) {
    Write-Host "[FAIL] el lattice EFECTIVO ($effLat) NO es el pedido ($wantLat) => las capturas serian de otra resolucion. NO se sigue." -ForegroundColor Red
    Write-Host "[FAIL] mira el log: $latLog" -ForegroundColor Red
    Restore-EngineProps
    exit 3
}
Write-Host "[INFO] entity_shadow_shot: lattice efectivo verificado = $effLat (el pedido era $wantLat)"

foreach ($old in @('eshadow-con-mob.png', 'eshadow-sin-mob.png', "$ShotName.png")) {
    $p = Join-Path $ShotDir $old
    if (Test-Path $p) { Remove-Item $p -Force -ErrorAction SilentlyContinue }
}

Invoke-Shot $ShotName $conMob
if ($Only -eq 'con') {
    Write-Host "[INFO] capturas => $ShotDir"
    Get-ChildItem $ShotDir -Filter 'eshadow-*.png' -ErrorAction SilentlyContinue |
        ForEach-Object { Write-Host ("  " + $_.FullName + "  " + $_.Length + " B") }
    Restore-EngineProps
    exit 0
}

Invoke-Shot 'eshadow-sin-mob' $sinMob
if ($Only -eq 'sin') {
    Write-Host "[INFO] capturas => $ShotDir"
    Get-ChildItem $ShotDir -Filter 'eshadow-*.png' -ErrorAction SilentlyContinue |
        ForEach-Object { Write-Host ("  " + $_.FullName + "  " + $_.Length + " B") }
    Restore-EngineProps
    exit 0
}

# [DELTA] 2026-10-21 (P8-ter): la foto "con" es la que se PIDIO con `-ShotName` (si no, el diff
# buscaba el nombre fijo y no encontraba nada => un FAIL sin que faltara ninguna captura: medido
# con el lattice 2, el FAIL de "no estan las capturas" era ESTO).
$a = Join-Path $ShotDir "$ShotName.png"
$b = Join-Path $ShotDir 'eshadow-sin-mob.png'
if (-not (Test-Path $a) -or -not (Test-Path $b)) {
    Write-Host "[FAIL] no estan las capturas (mira $ShotDir)"
    Restore-EngineProps
    exit 2
}

# La region por defecto: la franja a la DERECHA del mob (donde cae la sombra) y libre del chat.
if ($Rect -eq '') { $Rect = '890,580,180,140' }

Write-Host "[INFO] entity_shadow_shot: el diff de la region $Rect (donde cae la sombra)"
$diffOut = Join-Path $ShotRoot 'eshadow-diff.png'
$json = & "$ScriptRoot\png_diff.ps1" -A $a -B $b -Rect $Rect -Threshold $Threshold -DiffOut $diffOut -Json
Write-Host "[INFO] $json"
Write-Host "[INFO] la imagen del diff => $diffOut"

$pct = 0.0
try {
    $obj = $json | ConvertFrom-Json
    foreach ($k in @('changedPct', 'pctChanged', 'percent', 'changedPercent')) {
        if ($null -ne $obj.$k) { $pct = [double]$obj.$k; break }
    }
    if ($pct -eq 0.0 -and $null -ne $obj.changed) { $pct = 100.0 * [double]$obj.changed / [double]$obj.total }
} catch {
    Write-Host "[WARN] no se pudo leer el JSON del diff: $($_.Exception.Message)"
}

if ($pct -ge $MinPct) {
    Write-Host ("[PASS] la SOMBRA DE LA ENTIDAD aparece: {0:N3}% de pixeles cambian en el suelo" -f $pct)
    Restore-EngineProps
    exit 0
}
Write-Host ("[FAIL] NO se ve la sombra de la entidad: {0:N3}% de pixeles cambian (minimo {1}%)" -f $pct, $MinPct)
Restore-EngineProps
exit 1