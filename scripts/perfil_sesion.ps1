# perfil_sesion.ps1 - LA SESION LARGA E ILUMINADA DEL MEDIDOR `[perfil]`.
#
# POR QUE EXISTE (2026-11-14, pedido del General: "este test es demasiado corto y sin luces como para
# poder concluir de verdad algo"): la primera corrida del medidor duro 42-48 s y midio la CARGA DEL
# MUNDO (24-83 fps, `resto` = 80-92 %). Con eso no se puede concluir nada, y con razon: no habia
# luces (el campo duerme y mide 0,02 ms), no habia movimiento (la caja del campo no se mueve => no
# hornea) y no habia tiempo (el p99 lo mandan los primeros 20 s).
#
# QUE HACE: monta una ARENA ILUMINADA con comandos (glowstone, shroomlight, sea lantern, lava,
# antorchas, alma y una pared blanca para ver la sombra), suelta cuatro mobs y barre la camara en una
# orbita de 16 bloques durante `-Sec` segundos. Despues lee las lineas `[perfil]` del log y publica la
# tabla de lo que se lleva el tiempo.
#
# POR QUE BARRE Y NO GIRA: el composito duerme cuando la caja del campo no se mueve (`originMoved`).
# Una camara que solo rota mide 0,02 ms de luz: el experimento perfecto para no concluir nada.
#
# POR QUE NO HACE CAPTURAS: una captura fuerza `vkQueueWaitIdle` y el medidor mide EL INTERVALO del
# frame => una foto por segundo seria un pico artificial en `max`. Las capturas son otro instrumento
# (`scripts/light_shot.ps1`).
#
# USO:
#   .\scripts\perfil_sesion.ps1 -Nombre campo-on -Sec 150
#   .\scripts\perfil_sesion.ps1 -Nombre campo-off -Sec 150 -SinCampo     # brazo A/B
#   .\scripts\perfil_sesion.ps1 -Ab -Sec 150                             # los dos brazos + comparacion
#
# ASCII puro.

param(
    [string]$Nombre = 'perfil',
    [int]$Sec = 150,
    [int]$View = 8,
    [long]$Seed = 1024,
    # [string]$GameDir = ''  # reservado: el banco usa el gameDir por defecto del runClient (raiz)
    [switch]$SinCampo,
    [switch]$Ab,
    # [DELTA] LUMINA PERF (2026-12-01): quita el tope de fps (260/vsync off) para que el p50 mida el
    # COSTE del frame y no el techo del cliente. Sin esto el A/B es ciego (ver `Set-OpcionesPerfil`). (o_-)
    [switch]$SinTope,
    # [DELTA] LUMINA PERF (2026-12-01) **LA CAMARA, EN ABSOLUTAS PARA PODER PAREAR.**
    # MEDIDO: con `~ ~8 ~` el punto de partida se ancla al spawn, y el spawn SUBE un bloque por brazo
    # porque la plataforma del brazo anterior sigue ahi (82 -> 83 -> 84). Los tres brazos midieron
    # escenas distintas con la misma etiqueta: eso no es un A/B. Con absolutas, los tres caen en el
    # MISMO bloque aunque el mundo se reutilice. (x_x)
    [string]$Cam = '~ ~8 ~ 0 -10',
    # Los ticks de asentamiento (recoleccion de emisores + horneado). Medir antes es medir el arranque.
    [int]$Settle = 80,
    # [DELTA] LUMINA PERF (2026-12-01) **LOS FLAGS QUE `-D` NO PUEDE LLEVAR, POR ARCHIVO.**
    # MEDIDO: `build.gradle.kts` reenvia a la JVM del juego SOLO una lista blanca de `-D`, y
    # `organellium.perfil` y `organellium.light.field.taps` NO estan en ella => el brazo de `taps=1`
    # corrio con `taps=8` y el medidor de frames no publico una sola linea (`publicaciones=0`).
    # Formato de cada elemento: `clave=valor`. Se restaura el archivo al terminar el brazo. (x_x)
    [string[]]$ExtraCfg = @(),
    [string[]]$Extra = @()
)

$ErrorActionPreference = 'Stop'

$ScriptRoot = $PSScriptRoot
$RepoRoot = Split-Path -Parent $ScriptRoot

# La libreria del resumen (una sola aritmetica para el banco y para el master-test).
. (Join-Path $ScriptRoot 'lib\perfil_resumen.ps1')
# [DELTA] LUMINA PERF (2026-12-01): las opciones de cliente, para poder correr SIN TOPE (-SinTope).
. (Join-Path $ScriptRoot 'lib\opciones_juego.ps1')

# ---------------------------------------------------------------------------------------------
# LA ESCENA: arena de 29x29 con luces de cuatro colores, lava, pared blanca y cuatro mobs.
#
# Las coordenadas son RELATIVAS a la camara (`~`), que el autopiloto fija en la superficie + 8: asi la
# arena se construye exactamente igual en las dos configuraciones del A/B, sin depender del spawn.
# Los `wait N` son ticks SIN mandar nada: un `fill` y un `setblock` en el mismo tick dejan el orden al
# azar del pipeline de comandos y la escena deja de ser comparable.
# ---------------------------------------------------------------------------------------------
function Get-EscenaPerfil {
    $cmds = @(
        'gamerule randomTickSpeed 0',
        'gamerule doDaylightCycle false',
        'gamerule doWeatherCycle false',
        'gamerule doMobSpawning false',
        'gamerule doFireTick false',
        'gamerule mobGriefing false',
        'gamerule sendCommandFeedback false',
        'time set 18000',
        # [DELTA] (2026-11-14) LIMPIAR LOS MOBS DEL BRAZO ANTERIOR. Sin esto cada corrida SUMA cuatro
        # entidades (el mundo se reutiliza entre brazos) y el segundo brazo del A/B mediria mas
        # entidades que el primero: una diferencia de carga que no es de la luz.
        'kill @e[type=!player]',
        'wait 20',
        'fill ~-14 ~-8 ~-14 ~14 ~-8 ~14 smooth_stone',
        'fill ~-13 ~-7 ~-13 ~13 ~-1 ~13 air',
        'fill ~-2 ~-8 ~-2 ~2 ~-8 ~2 lava',
        'fill ~-10 ~-7 ~-10 ~-10 ~-3 ~-10 glowstone',
        'fill ~10 ~-7 ~-10 ~10 ~-4 ~-10 shroomlight',
        'fill ~-10 ~-7 ~10 ~-10 ~-5 ~10 sea_lantern',
        'fill ~-14 ~-7 ~13 ~14 ~-1 ~13 white_concrete',
        'setblock ~-5 ~-7 ~5 torch',
        'setblock ~5 ~-7 ~5 torch',
        'setblock ~5 ~-7 ~-5 soul_torch',
        'setblock ~-5 ~-7 ~-5 torch',
        'setblock ~-7 ~-7 ~0 lantern',
        'setblock ~7 ~-7 ~0 lantern',
        'summon cow ~-6 ~-7 ~-6 {NoAI:1b,Silent:1b,PersistenceRequired:1b}',
        'summon sheep ~7 ~-7 ~-6 {NoAI:1b,Silent:1b,PersistenceRequired:1b}',
        'summon pig ~-6 ~-7 ~7 {NoAI:1b,Silent:1b,PersistenceRequired:1b}',
        'summon sheep ~8 ~-7 ~7 {NoAI:1b,Silent:1b,PersistenceRequired:1b}'
    )
    return ($cmds -join ';')
}

$Escena = Get-EscenaPerfil

# Un cliente vivo se COME el request (medido 2026-10-18: el run queda mudo y sin salida). Filtro
# ESPECIFICO: el daemon de Gradle tambien es java.exe y matarlo seria el error opuesto.
$GuionInicio = Get-Date

# [DELTA] (2026-11-14) ESPERAR AL CLIENTE DEL BRAZO ANTERIOR, Y MATAR SOLO EL NUESTRO.
#
# MEDIDO en el primer A/B: el brazo ON termino, Gradle devolvio el control y el cliente todavia
# tardaba unos segundos en morir (halt + flush de logs) => el brazo OFF aborto con "hay un cliente del
# juego VIVO". Dos errores posibles aqui, y los dos son malos: (a) abortar la mitad del A/B, (b) matar
# el cliente DEL USUARIO. El discriminador es la HORA DE CREACION: solo se mata un proceso nacido
# despues de empezar este guion (o sea, uno que he lanzado yo). Si el cliente lleva mas tiempo vivo, es
# de alguien jugando y el script se planta.
function Wait-SinCliente {
    param([int]$Segundos = 30)
    $limite = (Get-Date).AddSeconds($Segundos)
    while ($true) {
        $alive = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
        if (-not $alive) { return $true }
        if ((Get-Date) -lt $limite) { Start-Sleep -Milliseconds 500; continue }

        $mios = @($alive | Where-Object { $_.CreationDate -ge $GuionInicio.AddMinutes(-2) })
        $ajenos = @($alive | Where-Object { $_.CreationDate -lt $GuionInicio.AddMinutes(-2) })
        if ($ajenos.Count -gt 0) {
            Write-Host ("[FAIL] hay un cliente del juego VIVO que NO he lanzado yo (PID {0})." -f (($ajenos | ForEach-Object { $_.ProcessId }) -join ', ')) -ForegroundColor Red
            Write-Host "       Cerrarlo ANTES (taskkill /T /F /PID <pid>): ese proceso se comeria el request."
            return $false
        }
        foreach ($p in $mios) {
            Write-Host ("[WARN] el cliente del brazo anterior (PID {0}) seguia vivo tras {1}s: lo mato por PID (es mio)" -f $p.ProcessId, $Segundos) -ForegroundColor Yellow
            & taskkill.exe /T /F /PID $p.ProcessId 2>&1 | Out-Null
        }
        Start-Sleep -Seconds 2
        return $true
    }
}

function Assert-SinCliente {
    if (-not (Wait-SinCliente -Segundos 30)) { exit 1 }
}

function Write-RequestPerfil {
    param([string]$NombreArm)
    # Las MISMAS cuatro rutas que limpia el master-test: el gameDir del cliente depende del CWD de
    # Gradle y adivinar cual es ha costado dos corridas mudas (ver MasterTest.ps1).
    $rutas = @(
        "$RepoRoot\benchmark-request.txt",
        "$RepoRoot\run\benchmark-request.txt",
        "$RepoRoot\organellium-neoforge\benchmark-request.txt",
        "$RepoRoot\organellium-neoforge\run\benchmark-request.txt"
    )
    $lineas = @(
        'mode=perfil',
        "seed=$Seed",
        'view=' + $View,
        'daytime=18000',
        'wait=120',
        "settle=$Settle",
        "sec=$Sec",
        'gamemode=spectator',
        "cam=$Cam",
        "cmds=$Escena"
    )
    foreach ($p in $rutas) {
        $dir = Split-Path $p -Parent
        if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
        Set-Content -Path $p -Value $lineas -Encoding ASCII
    }
}

# [DELTA] LUMINA PERF (2026-12-01): escribe `clave=valor` en el properties del motor. El archivo lo
# lee `EngineAutoConfig` AL ARRANCAR y aplica cada clave como system property si no hay `-D` explicito,
# asi que esto SI llega a la JVM del juego (a diferencia de un `-D` que no este en la lista blanca del
# build). Se escribe sin BOM: con BOM, la primera clave se lee como `\ufeffclave`. (o_-)
function Set-FlagsArchivo {
    param([string]$Path, [string[]]$Pares)
    $lineas = @()
    if (Test-Path $Path) { $lineas = @(Get-Content $Path -Encoding UTF8) }
    foreach ($par in $Pares) {
        $i = $par.IndexOf('=')
        if ($i -le 0) { continue }
        $k = $par.Substring(0, $i).Trim()
        $v = $par.Substring($i + 1).Trim()
        $pos = -1
        for ($j = 0; $j -lt $lineas.Count; $j++) {
            if ($lineas[$j] -match ('^' + [regex]::Escape($k) + '=')) { $pos = $j; break }
        }
        if ($pos -ge 0) { $lineas[$pos] = $k + '=' + $v } else { $lineas += ($k + '=' + $v) }
    }
    $utf8SinBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($Path, [string[]]$lineas, $utf8SinBom)
}

function Invoke-BrazoPerfil {
    param([string]$NombreArm, [bool]$CampoApagado)

    Write-Host ""
    Write-Host ("=== BRAZO {0} (campo {1}) ===" -f $NombreArm, $(if ($CampoApagado) { 'OFF' } else { 'ON' })) -ForegroundColor Cyan
    Assert-SinCliente
    # [DELTA] LUMINA PERF (2026-12-01) **EL RELOJ DE TARJETA, SIEMPRE.**
    #
    # MEDIDO hoy: el campo cuesta 4,4 ms de GPU y CERO de CPU, mientras `[campo]` (que mide CPU)
    # decia 0,7-1,8 ms. O sea que TODAS las medidas de esta fase estaban mirando el 15 % del coste.
    # El motor ya trae el reloj (`FrameTimer`) y solo lo enciende si existe este fichero en el
    # gameDir, asi que el banco lo crea SIEMPRE: el resumen publica `GPU=` en cada ventana. (x_x)
    foreach ($d in @(
            (Join-Path $RepoRoot 'organellium-neoforge\run'),
            (Join-Path $RepoRoot 'run'))) {
        if (-not (Test-Path $d)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
        if (-not (Test-Path (Join-Path $d 'moltenvk-diag'))) {
            New-Item -ItemType File -Path (Join-Path $d 'moltenvk-diag') -Force | Out-Null
        }
    }
    # [DELTA] LUMINA PERF (2026-12-01): el tope de fps se quita ANTES de lanzar (el juego reescribe
    # `options.txt` al salir, asi que hacerlo despues no sirve de nada). (o_-)
    if ($SinTope) {
        Set-OpcionesPerfil -RunDir (Join-Path $RepoRoot 'organellium-neoforge\run')
    }
    # [DELTA] LUMINA PERF (2026-12-01): los flags que `-D` no puede llevar, al archivo del motor, con
    # COPIA para dejarlo como estaba (el archivo es tambien el del jugador). (o_-)
    $cfg = Join-Path $RepoRoot 'organellium-neoforge\run\config\organellium-engine.properties'
    $cfgBak = if ($ExtraCfg.Count -gt 0 -and (Test-Path $cfg)) { [System.IO.File]::ReadAllText($cfg) } else { $null }
    if ($ExtraCfg.Count -gt 0) {
        Set-FlagsArchivo -Path $cfg -Pares $ExtraCfg
        Write-Host ("[cfg] {0}" -f ($ExtraCfg -join ' ')) -ForegroundColor DarkGray
    }
    Write-RequestPerfil -NombreArm $NombreArm

    $flags = @(
        '-Dorganellium.render.backend=vulkan',
        '-Dorganellium.render.dynamicLight=true',
        '-Dorganellium.benchmark.expected=true',
        '-Dorganellium.perfil=true',
        # Fuente en la MANO: sin ella `dynSources` = 0 y el splat solo corre cuando cambia la firma =>
        # la mitad del trabajo del campo quedaria fuera de la medida.
        '-Dorganellium.shot.hand=minecraft:torch'
    )
    if ($CampoApagado) { $flags += '-Dorganellium.light.field=false' }
    $flags += $Extra

    # El cliente sale solo al terminar el barrido (exitClient). El timeout es red de seguridad:
    # arranque de JVM+Gradle + espera + escena + asentamiento + barrido + salida.
    $timeoutSec = $Sec + 480
    Write-Host ("[INFO] sec={0} view={1} timeout={2}s" -f $Sec, $View, $timeoutSec)
    Write-Host ("[INFO] flags: {0}" -f ($flags -join ' '))

    & (Join-Path $ScriptRoot 'lib\run_gradle_task.ps1') -Task runClient -TimeoutSec $timeoutSec -ExtraArgs $flags -NoConfigCache

    # El archivo del motor vuelve a como estaba ANTES de leer el log (si se queda escrito, el cliente
    # del General arrancaria con el medidor de perfil encendido y con los taps cambiados). (x_x)
    if ($ExtraCfg.Count -gt 0) {
        $utf8SinBom = New-Object System.Text.UTF8Encoding($false)
        if ($null -ne $cfgBak) {
            [System.IO.File]::WriteAllText($cfg, $cfgBak, $utf8SinBom)
        } elseif (Test-Path $cfg) {
            Remove-Item $cfg -Force
        }
    }

    # La salida del cliente va a `build\last-gradle.log` (run_gradle_task lo redirige para los run*).
    $log = Join-Path $RepoRoot 'build\last-gradle.log'
    if (-not (Test-Path $log)) {
        Write-Host "[FAIL] no hay log de la corrida ($log)" -ForegroundColor Red
        return $null
    }
    $lineas = Get-Content $log -Encoding UTF8
    $res = Get-PerfilResumen -Lineas $lineas
    $md = Format-PerfilResumen -Resumen $res -Titulo ("PERFIL DE FRAME - brazo {0} (campo {1})" -f $NombreArm, $(if ($CampoApagado) { 'OFF' } else { 'ON' }))

    # [DELTA] LUMINA PERF (2026-12-01) **LA TARJETA, EN EL RESUMEN.** Sin esta tabla no se puede
    # saber si el frame esta limitado por GPU o por CPU, y ese dato decide si un arreglo puede servir:
    # se midieron TRES hipotesis de CPU que no movian el coste porque el coste era de tarjeta. Se
    # pega el bloque `Perf:` tal cual (lo escribe el motor cada 2 s) al final del resumen. (o_-)
    $perf = @($lineas | Where-Object { $_ -match 'Perf: FPS=' } | Select-Object -Last 6)
    if ($perf.Count -gt 0) {
        $md += "`n## Tarjeta contra procesador (reloj del motor)`n"
        $md += '```'
        foreach ($p in $perf) { $md += $p.Trim() }
        $md += '```'
    }

    $outDir = Join-Path $RepoRoot 'build\perfil'
    if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }
    $outFile = Join-Path $outDir ("{0}.md" -f $NombreArm)
    $md | Set-Content -Path $outFile -Encoding UTF8
    Copy-Item -Path $log -Destination (Join-Path $outDir ("{0}.log" -f $NombreArm)) -Force
    Write-Host ("  resumen => {0}" -f $outFile) -ForegroundColor Cyan
    return $res
}

if ($Ab) {
    $on = Invoke-BrazoPerfil -NombreArm "$Nombre-campo-on" -CampoApagado $false
    $off = Invoke-BrazoPerfil -NombreArm "$Nombre-campo-off" -CampoApagado $true
    if ($null -ne $on -and $null -ne $off -and $on.Ventanas -gt 0 -and $off.Ventanas -gt 0) {
        # El DATO, que es lo que se publica (L21: la puerta mide dano, la diferencia es informacion).
        $campoOn = if ($on.Piezas.ContainsKey('campo')) { $on.Piezas['campo'] } else { 0.0 }
        $campoOff = if ($off.Piezas.ContainsKey('campo')) { $off.Piezas['campo'] } else { 0.0 }
        $dl = $campoOn - $campoOff
        $pct = if ($campoOff -gt 0.0001) { 100.0 * $dl / $campoOff } else { 0.0 }
        Write-Host ""
        Write-Host "=== A/B CAMPO ON vs OFF (misma escena, mismo barrido) ===" -ForegroundColor Cyan
        Write-Host ("  {0,-14} {1,10} {2,10} {3,10}" -f "cantidad", "ON", "OFF", "delta") -ForegroundColor DarkGray
        Write-Host ("  {0,-14} {1,10:N2} {2,10:N2} {3,10:N2}" -f "campo ms", $campoOn, $campoOff, $dl)
        Write-Host ("  {0,-14} {1,10:N2} {2,10:N2} {3,10:N2}" -f "p50 ms", $on.P50, $off.P50, ($on.P50 - $off.P50))
        Write-Host ("  {0,-14} {1,10:N2} {2,10:N2} {3,10:N2}" -f "p95 ms", $on.P95, $off.P95, ($on.P95 - $off.P95))
        Write-Host ("  {0,-14} {1,10:N2} {2,10:N2} {3,10:N2}" -f "p99 ms", $on.P99, $off.P99, ($on.P99 - $off.P99))
        Write-Host ("  {0,-14} {1,10:N2} {2,10:N2} {3,10:N2}" -f "tirones/s", ($on.Tirones / [Math]::Max(0.001, $on.Segundos)), ($off.Tirones / [Math]::Max(0.001, $off.Segundos)), (($on.Tirones / [Math]::Max(0.001, $on.Segundos)) - ($off.Tirones / [Math]::Max(0.001, $off.Segundos))))
        Write-Host ("  el campo cuesta {0:N2} ms/frame ({1:N1} % del p50 con el campo ON)" -f $dl, (100.0 * $dl / [Math]::Max(0.001, $on.P50))) -ForegroundColor Yellow
        Write-Host ""
    }
    exit 0
}

$res = Invoke-BrazoPerfil -NombreArm $Nombre -CampoApagado $SinCampo.IsPresent
if ($null -eq $res -or $res.Ventanas -le 0) { exit 1 }
exit 0
