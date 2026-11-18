# [DELTA] LUMINA 2.0 (2026-11-18) - UNA CAPTURA DEL ARNES, EN UN COMANDO.
#
# POR QUE EXISTE: cada corrida de captura eran 15 lineas de PowerShell copiadas a mano (censo de
# procesos, checkout del SHA en el worktree, BORRAR EL CACHE DE SPIR-V, escribir el request, mover los
# saves, lanzar). Copiarlas mal costo una noche entera: el cache de SPIR-V sirvio 46/46 shaders del
# disco (compilados=0) tras cambiar tres archivos, y la medicion "confirmo" una hipotesis que no se
# habia ejecutado. Aqui el cache se borra SIEMPRE y el SHA se verifica en el log.
#
# USO:
#   scripts\luz_captura.ps1 -Tag p1-ley
#   scripts\luz_captura.ps1 -Tag p1-ley -Sha fe14bb1f0 -Cmds "wait 40;tp @s 0 226 0 0 89;..."
#   scripts\luz_captura.ps1 -Tag gia -Escena sala-ab     <- el A/B de la GI en UNA sesion (4 fotos)
#
# NOTA: el SHA por defecto es el HEAD del repo PRINCIPAL y el worktree hace checkout de EL, no del
# arbol de trabajo (que puede tener 90 ficheros de otro track sin commitear).

param(
    [Parameter(Mandatory = $true)][string]$Tag,
    [string]$Sha = '',
    [string]$Cmds = 'wait 40;tp @s 0 226 0 0 89;wait 20;fill ~-10 ~-26 ~-10 ~10 ~-26 ~10 minecraft:smooth_stone;wait 20;setblock ~0 ~-25 ~0 minecraft:torch;wait 120',
    [int]$Altura = 26,
    [int]$Pitch = 89,
    [string]$Seed = '791',
    [string]$Daytime = '18000',
    [string]$ExtraD = '',
    [string]$ExtraCfg = '',
    # [DELTA] LUMINA 2.0 P2b (2026-11-18): CONSERVAR EL MUNDO entre dos capturas.
    #
    # Hace falta para medir el CACHE DE DISCO, que por definicion necesita DOS corridas sobre el MISMO
    # mundo: la primera escribe el cache, la segunda lo lee. Por defecto se APARTA el mundo (como
    # siempre: evita que el arnes "recuerde" la plataforma de la corrida anterior).
    [switch]$KeepSaves,
    # [DELTA] LUMINA 2.0 P6-bis (2026-11-18): UNA ESCENA HERMETICA DE SERIE.
    #
    # POR QUE: la GI (el rebote y su difusion) no se puede juzgar con la plataforma al aire -ahi la luz
    # directa llega a todo y el efecto es un borde-. La escena tiene que tener una zona donde la directa
    # NO llegue y una FUENTE de sobra al lado: eso es un pasillo cerrado con la antorcha en la boca.
    #   'ninguna' (defecto): el arnes no toca nada, mandan las -Cmds.
    #   'sala'  : pasillo de 3x5x17 con la antorcha en la entrada y la camara mirandolo desde dentro.
    #             Con el rebote apagado el fondo es NEGRO; con GI tiene que verse algo.
    [string]$Escena = 'ninguna',
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

# 1) CENSO: no se compila ni se toca build/ con un cliente vivo (deja el directorio a medias y mata
#    al cliente con NoClassDefFoundError). Se mata por PID, jamas con killall.
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'organellium' }
if ($vivos) {
    Write-Host "CLIENTE VIVO:" -ForegroundColor Red
    $vivos | ForEach-Object { Write-Host ("  PID " + $_.ProcessId) }
    throw 'hay un java de organellium corriendo: cierralo antes de capturar'
}

# 2) EL SHA: el del repo principal si no se pasa. Se ABREVIA (el worktree resuelve el prefijo).
if ([string]::IsNullOrWhiteSpace($Sha)) {
    Push-Location $Pri
    $Sha = (git rev-parse --short HEAD).Trim()
    Pop-Location
}
Write-Host ("[captura] sha=" + $Sha + " tag=" + $Tag) -ForegroundColor Cyan

# 3) EL WORKTREE: checkout del SHA (no del arbol de trabajo) y CACHE DE SPIR-V BORRADO.
Push-Location $Wt
git checkout -q $Sha
if ($LASTEXITCODE -ne 0) { Pop-Location; throw ("checkout fallo en " + $Sha) }
$head = (git rev-parse --short HEAD).Trim()
Write-Host ("[captura] worktree en " + $head)
$cache = Join-Path $Wt 'organellium-neoforge/run/organellium-cache/spirv'
if (Test-Path $cache) {
    Remove-Item $cache -Recurse -Force
    Write-Host '[captura] cache de SPIR-V borrado'
}

# 4) EL REQUEST. Un solo consumidor (landmine 49): se escribe y se lanza en el MISMO comando.
$run = Join-Path $Wt 'organellium-neoforge/run'
$req = Join-Path $run 'benchmark-request.txt'
$saves = Join-Path $run 'saves'
$outdir = ($Wt + '/build/shots/' + $Tag) -replace '\\', '/'

# 4-bis) LOS FLAGS DEL ENGINE, por el ARCHIVO y no por -D: la lista blanca del .kts es de otro track
#        (no se toca) y el cache de configuracion de Gradle puede reusar un -D viejo. `ExtraCfg` es
#        "clave=valor|clave=valor". Se APUNTAN las lineas puestas para quitarlas al final (el archivo
#        es del jugador: el instrumento no lo deja sucio).
$cfg = Join-Path $run 'config/organellium-engine.properties'
$puestas = @()
if (-not [string]::IsNullOrWhiteSpace($ExtraCfg)) {
    # OJO (2026-11-18, medido): LAS CLAVES DE ILUMINACION VAN A SU PROPIO ARCHIVO.
    # `LuminaConfig.value()` busca primero en `organellium-light.properties` y DESPUES en el del
    # motor, asi que un `organellium.lumina.*` escrito en el del motor NO SE LEE NUNCA si la clave ya
    # existe en el de iluminacion (que la escribe la primera jugada). Paso el 19-11 con
    # `organellium.lumina.entityShadows=true`: la corrida se hizo con sombras_entidades=false y el
    # A/B comparo dos brazos IDENTICOS. Se enruta por prefijo.
    $cfgLuz = Join-Path $run 'config/organellium-light.properties'
    foreach ($kv in $ExtraCfg.Split('|')) {
        if ([string]::IsNullOrWhiteSpace($kv)) { continue }
        $destino = $cfg
        if ($kv -match '^\s*organellium\.lumina\.') { $destino = $cfgLuz }
        # atomico: se lee, se anade en memoria y se reemplaza de golpe
        $tmp0 = $destino + '.tmp'
        $lineas0 = @(Get-Content $destino -Encoding UTF8)
        $lineas0 += $kv
        Set-Content -Path $tmp0 -Value $lineas0 -Encoding UTF8
        Move-Item $tmp0 $destino -Force
        $puestas += ($kv + '@@' + $destino)
        Write-Host ('[captura] cfg -> ' + (Split-Path $destino -Leaf) + ': ' + $kv)
    }
}

# 4-ter) LA ESCENA DE SERIE. Escribe las MISMAS ordenes siempre (mismo mundo, misma camara): sin eso
#        dos brazos no son comparables y la cifra es clima (landmine 136).
if ($Escena -eq 'sala-ab') {
    # [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL A/B DE LA GI EN UNA SOLA SESION.**
    #
    # POR QUE (landmine 138): el A/B de la GI entre dos SESIONES no es atribuible -el estado del
    # horneado (que tile se horneo, que seccion llego del cache) pesa lo mismo que el efecto; medido el
    # 18-11: +26 % de luma y una pared de OLIVA a GRIS que no era GI-. Aqui el MISMO cliente, en el
    # MISMO mundo y con el MISMO horneado, hace cuatro fotos y el unico cambio es el interruptor:
    #
    #   ab1-gi-off   la referencia
    #   ab2-gi1b     la difusion de 1 bloque (P6-bis): /organellium lumina gi on ; salto off
    #   ab3-gi4b     la difusion + el SALTO de 4 bloques (P6-quater)
    #   ab4-control  se apaga otra vez: TIENE que volver a ab1 (si no, el instrumento miente)
    #
    # La escena es la misma que `sala` (pasillo 3x5x17 con oclusor en z=8): la sombra tras el oclusor
    # es donde la GI tiene que hablar.
    $Cmds = ('gamemode creative;wait 20;' +
        # LA CAMARA MIRA DESDE ARRIBA: el oclusor es una pared de UN bloque en el SUELO, asi que
        # desde el nivel del suelo la sombra que proyecta queda DETRAS de la pared y NO SE VE (medido
        # en la primera corrida de esta escena: el pasillo salia iluminado y sin sombra visible). A
        # y=203 (1 bloque bajo el techo) con pitch 45 se ve el suelo de 3 a 14, que es donde esta.
        'tp @s 0 203 1 0 45;wait 20;' +
        'fill -1 199 0 1 199 16 minecraft:smooth_stone;wait 5;' +
        'fill -2 199 0 -2 204 16 minecraft:smooth_stone;wait 5;' +
        'fill 2 199 0 2 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 204 0 1 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 199 16 1 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 199 -1 1 204 -1 minecraft:smooth_stone;wait 5;' +
        'fill -1 200 8 1 200 8 minecraft:smooth_stone;wait 5;' +
        'setblock 0 200 2 minecraft:torch;wait 200;' +
        'organellium lumina gi off;wait 140;organellium shot ab1-gi-off;' +
        'organellium lumina gi on;organellium lumina salto off;wait 160;' +
        'organellium shot ab2-gi1b;' +
        'organellium lumina salto on;wait 160;organellium shot ab3-gi4b;' +
        'organellium lumina gi off;wait 140;organellium shot ab4-control')
    if (-not $PSBoundParameters.ContainsKey('Altura')) { $Altura = 2 }
    if (-not $PSBoundParameters.ContainsKey('Pitch')) { $Pitch = 12 }
    Write-Host '[captura] escena=sala-ab (cuatro fotos, mismo cliente: off / 1 bloque / 4 bloques / control)'
}
elseif ($Escena -eq 'sala') {
    $Cmds = ('gamemode creative;wait 20;' +
        'tp @s 0 200 0 0 0;wait 20;' +
        'fill -1 199 0 1 199 16 minecraft:smooth_stone;wait 5;' +
        'fill -2 199 0 -2 204 16 minecraft:smooth_stone;wait 5;' +
        'fill 2 199 0 2 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 204 0 1 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 199 16 1 204 16 minecraft:smooth_stone;wait 5;' +
        'fill -1 199 -1 1 204 -1 minecraft:smooth_stone;wait 5;' +
        # EL OCLUSOR: una pared de UN bloque en z=8. La luz pasa POR ENCIMA y el suelo de 9..12 queda
        # en sombra CON cobertura (que es donde la GI tiene que hablar). Sin oclusor no hay nada que
        # medir: un pasillo de 17 bloques con una antorcha de nivel 14 esta iluminado entero.
        'fill -1 200 8 1 200 8 minecraft:smooth_stone;wait 5;' +
        'setblock 0 200 2 minecraft:torch;wait 140')
    if (-not $PSBoundParameters.ContainsKey('Altura')) { $Altura = 2 }
    if (-not $PSBoundParameters.ContainsKey('Pitch')) { $Pitch = 12 }
    Write-Host '[captura] escena=sala (pasillo cerrado 3x5x17, antorcha en la boca)'
}

$lineas = @(
    ('name=' + $Tag),
    'mode=screenshot',
    ('seed=' + $Seed),
    ('daytime=' + $Daytime),
    'wait=340',
    'settle=60',
    'shots=1',
    'shotstep=60',
    'gamemode=spectator',
    ('outdir=' + $outdir),
    ('cmds=' + $Cmds)
)
Set-Content -Path $req -Value $lineas -Encoding ASCII

# 5) LOS SAVES: se APARTAN (nunca se borran): el mundo de la escena se regenera de la seed y mover el
#    viejo evita que el arnes "recuerde" la plataforma de la corrida anterior.
if ((Test-Path $saves) -and -not $KeepSaves) {
    Move-Item $saves ($saves + '.bak-' + (Get-Date -Format 'HHmmss')) -Force
}
if ($KeepSaves) {
    Write-Host '[captura] mundo CONSERVADO (para medir el cache entre dos corridas)'
}

# 6) LA CORRIDA.
$log = Join-Path $Wt ('build/' + $Tag + '.log')
$gargs = '--offline --no-daemon --no-configuration-cache -Dorganellium.benchmark.expected=true ' +
    ('-Dorganellium.shot.altura=' + $Altura + ' ') +
    ('-Dorganellium.shot.pitch=' + $Pitch + ' ') +
    '-Dorganellium.shot.sinNubes=true '
if (-not [string]::IsNullOrWhiteSpace($ExtraD)) { $gargs += ($ExtraD + ' ') }
$gargs += ':organellium-neoforge:runClient'
cmd /c ("gradlew.bat " + $gargs + ' > "' + $log + '" 2>&1')

Remove-Item $req -Force -ErrorAction SilentlyContinue
if ($puestas.Count -gt 0) {
    # ESCRITURA ATOMICA (2026-11-18, medido a golpes): un reinicio del servidor a mitad de un
    # `Set-Content` dejo el archivo ENTERO EN ESPACIOS (2.395 bytes) y el cliente ya no arrancaba
    # (`ParsingException: Not enough data available`). Se escribe a un temporal y se MUEVE encima:
    # el archivo viejo o el nuevo, nunca uno a medias.
    $porArchivo = @{}
    foreach ($p in $puestas) {
        # OJO (2026-11-18, medido): `$p.Split('@@')` NO parte por "@@": PowerShell castea el string a
        # char[] y String.Split(char[]) trata CADA caracter como separador => 'linea@@ruta' devuelve
        # TRES partes ('linea', '', 'ruta'), el `Count -ne 2` saltaba la entrada y el flag se quedaba
        # escrito en el archivo del jugador para siempre. Se vio con tres `penumbra=` acumuladas (43,
        # 44, 45) despues de tres corridas que imprimieron "flags retirados". `-split` es regex y si
        # respeta la cadena. (x_x)
        $partes = $p -split '@@'
        if ($partes.Count -ne 2) { continue }
        if (-not $porArchivo.ContainsKey($partes[1])) { $porArchivo[$partes[1]] = @() }
        $porArchivo[$partes[1]] += $partes[0]
    }
    foreach ($destino in $porArchivo.Keys) {
        $quitar = $porArchivo[$destino]
        $tmp = $destino + '.tmp'
        $lineasCfg = Get-Content $destino -Encoding UTF8 | Where-Object { $quitar -notcontains $_ }
        Set-Content -Path $tmp -Value $lineasCfg -Encoding UTF8
        Move-Item $tmp $destino -Force
    }
    Write-Host '[captura] flags retirados'
}
Pop-Location

# 7) EL VEREDICTO DE LA CORRIDA, del log (no de la memoria): si `compilados=0` el cache sirvio los
#    shaders viejos y la medicion NO es del codigo. Si `rotos>0` un shader no compilo.
Write-Host ''
Write-Host '== spirv ==' -ForegroundColor Cyan
$sp = Select-String -Path $log -Pattern 'spirv. pedidos' | Select-Object -Last 1
if ($sp) { Write-Host $sp.Line.Trim() } else { Write-Host 'sin linea de spirv' -ForegroundColor Yellow }
Write-Host '== captura ==' -ForegroundColor Cyan
$shot = Select-String -Path $log -Pattern 'Saved screenshot' | Select-Object -Last 1
if ($shot) { Write-Host $shot.Line.Trim() } else { Write-Host 'SIN CAPTURA' -ForegroundColor Red }
$png = Join-Path $Wt ('build/shots/' + $Tag + '/screenshots/shot.png')
if (Test-Path $png) { Write-Host ('png: ' + $png) -ForegroundColor Green }
