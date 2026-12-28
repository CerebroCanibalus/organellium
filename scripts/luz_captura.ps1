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
    # [DELTA] LUMINA (2026-11-30): EL TOPE DE FPS DEL BANCO, COMO PARAMETRO. Los 30 fps del banco
    # tapan cualquier diferencia de coste GPU por debajo de 33 ms, asi que un A/B de RENDIMIENTO
    # (p. ej. `lumina.enabled=false`) necesita el cliente sin tope de regimen. 260 = practicamente
    # sin tope (el maximo del juego). (o_-)
    [int]$MaxFps = 30,
    # [DELTA] S5-V3h (2026-11-23, pedido del General): FOV del cliente para ZOOM. Se escribe en
    # `options.txt` (`fov:0.0` = 30 grados, el minimo del juego; `0.5` = 70). Con un FOV pequeno el
    # charco de una fuente a 128 bloques llena el encuadre y se ven sus detalles.
    [string]$Fov = '',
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
# [DELTA] S2 (2026-11-20) **LA SONDA FIJA, AL REQUEST**: `-Sonda "x y z;x y z;..."`. Lee el CAMPO en
# la GPU en bloques del MUNDO (no en pixeles) y escribe una linea `[sonda fija]` por lectura. Es el
# instrumento que separa "no hay cobertura" (nivel=0) de "hay cobertura y esta tapado" (nivel>0, rgb
# negro): una foto no puede hacerlo porque el vertex mezcla los dos con `autoridad` y `tono`.
[string]$Sonda = '',
    # [DELTA] LUMINA 2.0 (2026-11-18): anade a CUALQUIER escena las cuatro fotos del A/B de la GI.
    [switch]$AbGi,
    # [DELTA] LUMINA 2.0 (2026-11-18): las cuatro MAGNITUDES de la GI en la misma sesion (40/60/75/100).
    # Elige el preset con el OJO: `/organellium lumina escala N` es en caliente.
    [switch]$AbEscala,
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

# 1) CENSO: no se compila ni se toca build/ con un cliente vivo (deja el directorio a medias y mata
#    al cliente con NoClassDefFoundError). Se mata por PID, jamas con killall.
# [DELTA] (2026-11-24) **EL CENSO NO PUEDE CASAR LA RUTA.** Aqui ponia `-match 'organellium'`, y la
# linea de comandos del LAUNCHER del gradle wrapper lleva la ruta del repo
# (`...\gradle-wrapper.jar ... organellium`), asi que un wrapper zombi de una corrida anterior hacia
# que el arnes se negara a arrancar ("CLIENTE VIVO: PID N") con CERO clientes vivos. Medido tres veces
# en la misma sesion. Los marcadores del cliente son los de AGENTS: `fml.modFolders` o
# `organellium.abrun`. (x_x)
# [DELTA] (2026-12-16, pedido del General) **EL CENSO ES POR DIRECTORIO DE JUEGO, NO GLOBAL.**
# El banco corre en el WORKTREE (`$Wt`), con su propio `run/` y su propio `build/`: un cliente
# abierto en el repo principal no comparte mundos, ni log, ni clases con el, y bloquearlo obligaba
# a cerrar la partida para medir. Ahora solo bloquea un cliente sobre el MISMO directorio (el del
# worktree); los de fuera se listan como aviso y se dejan VIVOS (jamas se matan).
$raizBanco = if ([string]::IsNullOrWhiteSpace($Wt)) { '' } else { [System.IO.Path]::GetFullPath($Wt).TrimEnd('\') }
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'fml\.modFolders|organellium\.abrun' }
$mios = @(if ($raizBanco) { $vivos | Where-Object { $_.CommandLine -like ('*' + $raizBanco + '*') } } else { $vivos })
$ajenos = @(if ($raizBanco) { $vivos | Where-Object { $_.CommandLine -notlike ('*' + $raizBanco + '*') } } else { @() })
if ($ajenos.Count -gt 0) {
    Write-Host "clientes vivos en OTRO directorio (se dejan):" -ForegroundColor Yellow
    $ajenos | ForEach-Object { Write-Host ("  PID " + $_.ProcessId) }
}
if ($mios.Count -gt 0) {
    Write-Host "CLIENTE VIVO en el directorio del banco:" -ForegroundColor Red
    $mios | ForEach-Object { Write-Host ("  PID " + $_.ProcessId) }
    throw 'hay un java de organellium corriendo sobre el directorio del banco: cierralo antes de capturar'
}

# 2) EL SHA: el del repo principal si no se pasa. Se ABREVIA (el worktree resuelve el prefijo).
#
# [DELTA] (2026-11-19) **`-Sha HEAD` ERA EL HEAD DEL WORKTREE, NO EL DEL REPO.** El checkout de abajo
# corre DENTRO del worktree, asi que 'HEAD' se resolvia alli -en el commit que ese worktree tuviera
# aparcado- y la corrida media CODIGO VIEJO sin avisar: `[captura] worktree en 130ceb946` con el repo
# principal en otro commit, y los dos brazos del A/B saliendo identicos porque el flag que se probaba
# ni existia en ese arbol. Se costo dos corridas. Ahora 'HEAD' (y vacio) significan SIEMPRE el HEAD del
# repo principal, y despues del checkout se COMPRUEBA que el worktree quedo en el commit pedido (el
# script ya exigia "el SHA se verifica en el log"; esto lo convierte en un aborto, no en una nota). (x_x)
if ([string]::IsNullOrWhiteSpace($Sha) -or $Sha -eq 'HEAD') {
    Push-Location $Pri
    $Sha = (git rev-parse --short HEAD).Trim()
    Pop-Location
}
Write-Host ("[captura] sha=" + $Sha + " tag=" + $Tag) -ForegroundColor Cyan

# 3) EL WORKTREE: checkout del SHA (no del arbol de trabajo) y CACHE DE SPIR-V BORRADO.
Push-Location $Wt
git checkout -q $Sha
if ($LASTEXITCODE -ne 0) { Pop-Location; throw ("checkout fallo en " + $Sha) }
$head = (git rev-parse HEAD).Trim()
Write-Host ("[captura] worktree en " + $head.Substring(0, 9))
# [DELTA] (2026-11-19) la comprobacion, no la nota: si el worktree no quedo en el commit pedido, el
# resultado no es del codigo que se cree y la corrida se tira ANTES de gastar 3 minutos de cliente. (!)
# Se compara el SHA COMPLETO: `--short` puede dar 7 caracteres y el prefijo pedido 9.
$want = (git rev-parse ($Sha + '^{commit}')).Trim()
if ($head -ne $want) {
    Pop-Location
    throw ("el worktree quedo en " + $head + " y se pidio " + $want + ": la medida NO seria de ese codigo")
}
$cache = Join-Path $Wt 'organellium-neoforge/run/organellium-cache/spirv'
if (Test-Path $cache) {
    Remove-Item $cache -Recurse -Force
    Write-Host '[captura] cache de SPIR-V borrado'
}

# [DELTA] S5-V12 (2026-11-23) **LOS RECURSOS COMPILADOS TAMBIEN SE BORRAN, Y ESTO COSTO CUATRO
# CORRIDAS.** El `checkout` del worktree cambia los `.csh`/`.glsl` de `src/`, pero Gradle daba
# `processResources` por ACTUALIZADO (cache de configuracion) y el cliente seguia ejecutando los
# shaders de `build/resources/main` de un commit ANTERIOR. MEDIDO: el instrumento publicaba los
# valores de hace cuatro commits mientras el Java (que si se recompilaba) ya tenia los nuevos; el
# arreglo del `int(uint)` del push NUNCA se llego a probar en el banco. Se borra el arbol de
# recursos y Gradle lo vuelve a copiar. (x_x)
$recursos = Join-Path $Wt 'organellium-neoforge/build/resources'
if (Test-Path $recursos) {
    Remove-Item $recursos -Recurse -Force
    Write-Host '[captura] recursos compilados borrados (shaders frescos)'
}

# 4) EL REQUEST. Un solo consumidor (landmine 49): se escribe y se lanza en el MISMO comando.
$run = Join-Path $Wt 'organellium-neoforge/run'
# [DELTA] (2026-11-19) en un worktree NUEVO la carpeta `run/` no existe (la crea el juego al arrancar
# y aqui se escribe el request ANTES de arrancar) => `Set-Content` abortaba. (x_x)
if (-not (Test-Path $run)) { New-Item -ItemType Directory -Force -Path $run | Out-Null }
# y `build/` tampoco: el log de la corrida se redirige ANTES de que exista (cmd /c ... > log).
$build = Join-Path $Wt 'build'
if (-not (Test-Path $build)) { New-Item -ItemType Directory -Force -Path $build | Out-Null }
$req = Join-Path $run 'benchmark-request.txt'
$saves = Join-Path $run 'saves'
$outdir = ($Wt + '/build/shots/' + $Tag) -replace '\\', '/'
# [DELTA] (2026-11-19) el arnes escribe las fotos en `outdir`: se crea aqui (worktree nuevo). (o_-)
if (-not (Test-Path $outdir)) { New-Item -ItemType Directory -Force -Path $outdir | Out-Null }

# 4-bis) LOS FLAGS DEL ENGINE, por el ARCHIVO y no por -D: la lista blanca del .kts es de otro track
#        (no se toca) y el cache de configuracion de Gradle puede reusar un -D viejo. `ExtraCfg` es
#        "clave=valor|clave=valor". Se APUNTAN las lineas puestas para quitarlas al final (el archivo
#        es del jugador: el instrumento no lo deja sucio).
$cfg = Join-Path $run 'config/organellium-engine.properties'
$puestas = @()
if (-not [string]::IsNullOrWhiteSpace($ExtraCfg)) {
    # [DELTA] (2026-11-19) **EL WORKTREE NUEVO NO TIENE `run/` NI LOS FICHEROS DE CONFIG.** El juego
    # los escribe en su primer arranque; un worktree recien creado abortaba aqui con "no se encuentra
    # la ruta" (medido: dos corridas tiradas antes de gastar un frame de GPU). Se crean vacios: el
    # lector de flags devuelve "sin valor" para una clave ausente y manda el default del codigo. (x_x)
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
        # el worktree nuevo no tiene ni `config/` ni el archivo (ver 4-bis): se crean vacios
        $dirCfg = Split-Path $destino
        if (-not (Test-Path $dirCfg)) { New-Item -ItemType Directory -Force -Path $dirCfg | Out-Null }
        if (-not (Test-Path $destino)) { New-Item -ItemType File -Force -Path $destino | Out-Null }
        # atomico: se lee, se anade en memoria y se reemplaza de golpe
        $tmp0 = $destino + '.tmp'
        $lineas0 = @(Get-Content $destino -Encoding UTF8)
        $lineas0 += $kv
        # [DELTA] (2026-11-19) SIN BOM: `Properties.load` de Java se comeria el primer key
        # (`\ufefforganellium...`) y el flag de la primera linea no llegaria NUNCA.
        [System.IO.File]::WriteAllLines($tmp0, [string[]]$lineas0, (New-Object System.Text.UTF8Encoding($false)))
        Move-Item $tmp0 $destino -Force
        $puestas += ($kv + '@@' + $destino)
        Write-Host ('[captura] cfg -> ' + (Split-Path $destino -Leaf) + ': ' + $kv)
    }
}

# 4-quater) LAS OPCIONES DEL JUEGO: 30 FPS, SIN VSYNC, NO PAUSAR AL PERDER EL FOCO Y SIN SONIDO.
#
# (pedido del General, 19-11: "el test se pone en pausa cuando minimizo... solo 30 FPS, sin
# sonido"). La logica vive en `scripts/lib/opciones_juego.ps1` para que el cliente de prueba y el
# banco no puedan divergir. (o_-)
. (Join-Path $Pri 'scripts/lib/opciones_juego.ps1')
Set-OpcionesPrueba -RunDir $run
# [DELTA] LUMINA (2026-11-30): el tope de regimen, si se pide uno distinto del banco (30). Es el
# interruptor de los A/B de RENDIMIENTO: con 30 fps el frame esta topado y un coste de 2-5 ms no se
# ve; con 260 el `p50` de `[perfil]` es coste de verdad. (o_-)
if ($MaxFps -ne 30) {
    Set-Opciones -RunDir $run -Valores ([ordered]@{ maxFps = [string]$MaxFps; enableVsync = 'false' }) -Etiqueta ('regimen ' + $MaxFps + ' fps, vsync off (A/B de tasa)')
}
# [DELTA] S5-V3h (2026-11-23): EL FOV DEL ZOOM (si se pide). `Set-Opciones` es el mismo escritor sin
# BOM que usa el resto: escribirlo a mano con `Set-Content -Encoding UTF8` tira el archivo entero. (o_-)
if (-not [string]::IsNullOrWhiteSpace($Fov)) {
    # [DELTA] S5-V7d (2026-11-23) **`options.txt` GUARDA GRADOS, NO UNA FRACCION.** Se escribia
    # `fov:0.5` y el juego lo lee como 0,5 GRADOS (recortado a 30): la escala de la foto no cuadraba
    # con ninguna cuenta y el verificador de la planicie derivaba 4,59 px/bloque cuando tocaba 7,71.
    # Se acepta la fraccion 0..1 (0.0 = 30, 0.5 = 70, 1.0 = 110) y se escribe el valor en GRADOS. (x_x)
    $pFov = 0.0
    if ([double]::TryParse($Fov, [System.Globalization.NumberStyles]::Float,
            [System.Globalization.CultureInfo]::InvariantCulture, [ref]$pFov)) {
        $grados = [Math]::Round(30.0 + 80.0 * [Math]::Max(0.0, [Math]::Min(1.0, $pFov)), 1)
        $txt = $grados.ToString([System.Globalization.CultureInfo]::InvariantCulture)
        Set-Opciones -RunDir $run -Valores @{ fov = $txt } -Etiqueta ('ZOOM ' + $txt + ' grados')
        Write-Host ('[opciones] fov=' + $Fov + ' -> ' + $txt + ' grados')
    } else {
        Set-Opciones -RunDir $run -Valores @{ fov = $Fov } -Etiqueta 'ZOOM (literal)'
        Write-Host ('[opciones] fov=' + $Fov + ' (literal)')
    }
}

# 4-ter) LAS CUATRO ESCENAS CANONICAS.
#
# POR QUE CUATRO Y NO UNA POR FENOMENO: casi todo lo que hay que mirar de LUMINA convive en la misma
# imagen si el encuadre esta pensado -el charco y su borde, la penumbra de un oclusor, el suelo de GI en
# la sombra, el tono de dos fuentes de distinto color, el tinte del material, el medio bloque, las
# sombras de entidades y el horizonte-. Un micro-test por cosa es la forma de no volver a mirar la
# escena entera nunca. La LISTA de lo que se ve en cada una esta en `docs/plans/lumina-2.0.md` 34.
#
#   -Escena sala      SALA CON PILAR (11x6x11): charco en el suelo, penumbra del pilar, suelo de GI en
#                     su base, losa (medio bloque), AMBAR vs AZUL vs BLANCO de tres fuentes y agua.
#   -Escena pasillo   PASILLO 3x5x17: la COLA y el TONO a 15 bloques, la sombra del oclusor, la costura
#                     near/far (z 12-13) y la niebla si esta encendida.
#   -Escena dinamica  SALA OSCURA + LAVA: la luz cambia RAPIDO y en areas grandes. Cuatro fotos en el
#                     TIEMPO (oscuro / lava a 4 ticks / lava asentada / lava fuera).
#   -Escena cueva     CAMARA DE ROCA SELLADA con LAVA (G17): 3 fotos, incluida la de CONTROL.
#   -Escena material  SALA SIMETRICA piedra|hierba con antorchas en espejo (G7b, con niveldebug).
#   -Escena borde     LA DEGRADACION A DISTANCIA: lago de lava a 100 bloques (fuera de la caja del
#                     campo) con suelo, muro de frente y panel lateral del MISMO material => si la
#                     luz lejana tiene DIRECCION, los tres no pueden valer lo mismo. (⌒‿⌒)
#   -Escena noche     MESETA ABIERTA de noche: sombras de entidades y N.L (oveja y zombi), tintes de
#                     agua y hierba, cuatro antorchas (union de charcos) y el HORIZONTE.
#
# -AbGi: a CUALQUIER escena le anade las cuatro fotos del A/B de la GI en la MISMA sesion.
#        '-Escena sala-ab' queda como atajo de 'sala' + '-AbGi'.
#
# DOS TRAMPAS QUE COSTARON UNA TANDA ENTERA DE FOTOS MALAS (18-11):
#   1) EL JUGADOR CAE. La camara NO se pone antes de construir: en `creative` hay gravedad, y el
#      jugador se caia al suelo (o fuera de la escena) mientras se hacian los `fill` => las fotos
#      salian desde otro sitio. La camara se pone AL FINAL y en `spectator` (que vuela y no cae).
#   2) LOS RESTOS DE OTRA ESCENA SON EMISORES. El mundo se conserva (`-KeepSaves`) y lo que quedo de la
#      corrida anterior no se ve pero cuenta en `emisores=`. Cada escena limpia un volumen generoso.

if ($Escena -eq 'sala-ab') {
    $Escena = 'sala'
    $AbGi = $true
}

if ($Escena -eq 'sala') {
    # 11x6x11 con un pilar de 1x4 en el centro. La camara mira desde la esquina alta: el charco de la
    # antorcha (3,3) a la derecha, el pilar en el centro con su sombra hacia la esquina opuesta, el
    # charco azul del alma (-3,3) a la izquierda, el agua delante y la linterna marina en la pared.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;' +
        'fill -16 196 -16 16 207 16 minecraft:air;wait 6;' +
        'fill -6 199 -6 6 199 6 minecraft:smooth_stone;wait 4;' +
        'fill -6 200 -6 6 204 6 minecraft:air;wait 4;' +
        'fill -6 205 -6 6 205 6 minecraft:smooth_stone;wait 3;' +
        'fill -7 199 -6 -7 205 6 minecraft:smooth_stone;wait 3;' +
        'fill 7 199 -6 7 205 6 minecraft:smooth_stone;wait 3;' +
        'fill -6 199 -7 6 205 -7 minecraft:smooth_stone;wait 3;' +
        'fill -6 199 7 6 205 7 minecraft:smooth_stone;wait 3;' +
        'fill 0 200 0 0 203 0 minecraft:smooth_stone;wait 3;' +
        'setblock 3 201 1 minecraft:smooth_stone_slab;wait 2;' +
        'fill 2 198 -4 5 198 -3 minecraft:smooth_stone;wait 2;' +
        'fill 2 199 -4 5 199 -3 minecraft:water;wait 2;' +
        # LA FUENTE DOMINANTE ES UNA: la antorcha ambar (nivel 14) es la que ilumina la sala; el alma
        # (azul, nivel 10) y el redstone (rojo, nivel 7) son ACENTOS EN LAS ESQUINAS, cada uno con su
        # charco. OJO CON ESTO, que costo dos corridas entenderlo: tres fuentes de colores
        # COMPLEMENTARIOS de fuerza parecida en 11 bloques dan... BLANCO. Y no es un bug: la irradiancia
        # de un punto con ambar + azul + rojo es blanca (asi funciona una luz blanca). La escena tiene
        # que tener UNA fuente dominante para poder juzgar el color; si no, mide una lampara blanca.
        'setblock 3 200 3 minecraft:torch;wait 2;' +
        'setblock -5 200 -5 minecraft:soul_torch;wait 2;' +
        'setblock 6 201 -5 minecraft:redstone_wall_torch[facing=west];wait 2;' +
        'tp @s -3 202 -3 -42 24;wait 120')
    Write-Host '[captura] escena=sala (11x6x11 con pilar, 3 colores, losa, agua)'
}
elseif ($Escena -eq 'pasillo') {
    # El pasillo de siempre (3x5x17) con el oclusor en z=8 y una LINTERNA MARINA en el fondo: la pared
    # del final esta a 15 bloques de la antorcha, asi que su TONO dice si la cola conserva el color a
    # distancia (blanco de la linterna, no ambar del promedio).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;' +
        'fill -8 196 -8 8 207 20 minecraft:air;wait 6;' +
        'fill -1 199 0 1 199 16 minecraft:smooth_stone;wait 4;' +
        'fill -2 199 0 -2 204 16 minecraft:smooth_stone;wait 3;' +
        'fill 2 199 0 2 204 16 minecraft:smooth_stone;wait 3;' +
        'fill -1 204 0 1 204 16 minecraft:smooth_stone;wait 3;' +
        'fill -1 199 16 1 204 16 minecraft:smooth_stone;wait 3;' +
        'fill -1 199 -1 1 204 -1 minecraft:smooth_stone;wait 3;' +
        # EL OCLUSOR: DOS bloques de alto y de pared a pared, y de OTRO MATERIAL (`stone_bricks`): con
        # `smooth_stone` su silueta se leia solo por la luz y no se sabia donde acababa la pared. Con UN
        # bloque de alto la luz pasaba por encima y la sombra era un matiz; con dos el pasillo queda
        # CORTADO y el hueco de z 9..11 solo lo puede rellenar la GI (que es lo que se viene a ver).
        'fill -1 200 8 1 201 8 minecraft:stone_bricks;wait 3;' +
        'setblock 0 201 10 minecraft:smooth_stone_slab;wait 2;' +
        'setblock 0 201 15 minecraft:sea_lantern;wait 2;' +
        'setblock 0 200 2 minecraft:torch;wait 2;' +
        'tp @s 0 202 0 0 12;wait 140')
    Write-Host '[captura] escena=pasillo (3x5x17, oclusor en z=8, linterna marina al fondo)'
}
elseif ($Escena -eq 'dinamica') {
    # Sala oscura (9x5x9) sin una sola fuente: la foto 1 es el CONTROL del negro. Luego entra un lago de
    # lava de 5x5 y se mira CUANTO TARDA (4 ticks = 0,2 s es el criterio de "rapido"). Despues se quita.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;' +
        'fill -10 196 -10 10 207 10 minecraft:air;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:smooth_stone;wait 4;' +
        'fill -5 200 -5 5 204 5 minecraft:smooth_stone;wait 3;' +
        'fill -4 200 -4 4 203 4 minecraft:air;wait 3;' +
        'tp @s 0 203 -4 0 28;wait 60;organellium shot din1-oscuro;' +
        'fill -2 200 -2 2 200 2 minecraft:lava;wait 4;organellium shot din2-lava-4t;' +
        'wait 40;organellium shot din3-lava;' +
        'fill -2 200 -2 2 200 2 minecraft:smooth_stone;wait 10;organellium shot din4-fuera;' +
        # EL FRENTE (G9): una colada que AVANZA en cuatro pasos hacia +X, 6 bloques por paso y 3 ticks
        # entre pasos. Es lo que una foto unica no puede decir: si el frente de LUZ va detras del frente
        # del FLUIDO, se ve en din6/din7 (el suelo de la derecha todavia apagado con la lava ya puesta).
        'fill -6 200 -1 -5 200 1 minecraft:lava;wait 3;organellium shot din5-frente1;' +
        'fill -4 200 -1 -3 200 1 minecraft:lava;wait 3;organellium shot din6-frente2;' +
        'fill -2 200 -1 -1 200 1 minecraft:lava;wait 3;organellium shot din7-frente3;' +
        'fill 0 200 -1 1 200 1 minecraft:lava;wait 3;organellium shot din8-frente4')
    Write-Host '[captura] escena=dinamica (9x5x9 a oscuras; la lava entra, se asienta, se va, y un FRENTE de 4 pasos para G9)'
}
elseif ($Escena -eq 'dinamica64') {
    # ================== G11: 64 LUCES DINAMICAS EN EL TERRENO ==================
    # LA PREGUNTA: el splat del campo ilumina el TERRENO (1 muestra por bloque, todos los pixeles) y
    # hasta P10 topaba a 8 fuentes. Subirlo a 64 cuesta mas por frame; la puerta dice si ese coste es
    # ACEPTABLE: p99 del frame con 64 <= p99 con 8 + 5 %.
    #
    # POR QUE ZOMBIS CON ANTORCHA Y NO ANTORCHAS PUESTAS: una antorcha de bloque se HORNEA en el campo
    # y no ejercita el camino dinamico. El zombi con antorcha en la mano entra por `DynLightSource`
    # (`blockStateOf` del `BlockItem` => emission 14) y es una fuente que NO puede estar horneada: es
    # el consumidor que se quiere medir. `NoAI` + `PersistenceRequired` para que no se muevan ni se
    # despawnen durante la corrida, y `Silent` para no llenar el log.
    #
    # LA REJILLA: 8x8, paso 3 bloques => 21x21 de suelo, dentro de una sala de 25x25. Separacion 3 es
    # lo que hace que las 64 esferas de luz SE SOLAPEN en el suelo (que es donde el splat paga).
    $summons = ''
    for ($iz = 0; $iz -lt 8; $iz++) {
        for ($ix = 0; $ix -lt 8; $ix++) {
            $bx = -10 + $ix * 3
            $bz = -10 + $iz * 3
            $summons += ('summon minecraft:zombie ' + $bx + ' 200 ' + $bz +
                ' {NoAI:1b,Silent:1b,PersistenceRequired:1b,Invulnerable:1b,' +
                'HandItems:[{id:"minecraft:torch",count:1},{}]};')
        }
    }
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set midnight;' +
        'gamemode spectator;wait 20;' +
        'fill -14 195 -14 14 210 14 minecraft:air;wait 6;' +
        'fill -12 199 -12 12 199 12 minecraft:smooth_stone;wait 4;' +
        'fill -12 200 -12 -12 206 12 minecraft:smooth_stone;wait 2;' +
        'fill 12 200 -12 12 206 12 minecraft:smooth_stone;wait 2;' +
        'fill -12 200 -12 12 206 -12 minecraft:smooth_stone;wait 2;' +
        'fill -12 200 12 12 206 12 minecraft:smooth_stone;wait 2;' +
        'fill -12 207 -12 12 207 12 minecraft:smooth_stone;wait 3;' +
        $summons + 'wait 60;' +
        'tp @s 0 205 -3 0 62;wait 120')
    Write-Host '[captura] escena=dinamica64 (64 zombis con antorcha en rejilla 8x8, sala cerrada: G11 p99 64 vs 8)'
}
elseif ($Escena -eq 'cristal') {
    # ================== G15: EL CRISTAL TINE LA LUZ QUE LO CRUZA ==================
    # UNA SALA PARTIDA EN DOS POR UNA PARED DE CRISTAL **AZUL**, con UNA linterna marina detras y la
    # camara en LATERAL: en el mismo encuadre se ve el lado de detras (luz directa) y el de delante
    # (que SOLO se ilumina cruzando el cristal).
    #
    # POR QUE AZUL: la antorcha ya es ambar y ambar filtrado por ROJO sigue pareciendo ambar; ambar
    # filtrado por AZUL da violeta oscuro (landmine 156). Y la fuente es BLANCA (`sea_lantern`) a
    # proposito: con una fuente sin azul, "el tinte es sutil" y "la fuente no tiene azul que dejar
    # pasar" son la misma foto.
    #
    # LAS CUATRO FOTOS EN UNA SESION (2026-11-19): el tinte se conmuta EN CALIENTE
    # (`/organellium light tinte on|off`), asi que el A/B no paga dos arranques del cliente ni sufre
    # el efecto de orden -el primer brazo corre con el mundo recien creado y el campo a medio hornear,
    # y salia "mas oscuro" siempre-. Y dos de las fotos llevan el modo debug del campo (`w = 2`): eso
    # separa "el horneado no tinta" de "la composicion lo diluye", que son dos averias distintas y
    # hasta hoy se confundian. (o_-)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set midnight;' +
        'gamemode spectator;wait 10;' +
        # la sala: 11x11, suelo liso (piedra = albedo neutro)
        'fill -8 195 -8 8 208 8 minecraft:air;wait 4;' +
        'fill -5 199 -5 5 199 5 minecraft:smooth_stone;wait 3;' +
        'fill -6 200 -6 -6 204 6 minecraft:smooth_stone;wait 3;' +
        'fill 6 200 -6 6 204 6 minecraft:smooth_stone;wait 3;' +
        'fill -6 200 -6 6 204 -6 minecraft:smooth_stone;wait 3;' +
        'fill -6 200 6 6 204 6 minecraft:smooth_stone;wait 3;' +
        'fill -6 205 -6 6 205 6 minecraft:smooth_stone;wait 3;' +
        # LA PARED DE CRISTAL AZUL, de pared a pared
        'fill -5 200 0 5 203 0 minecraft:blue_stained_glass;wait 3;' +
        # LA UNICA FUENTE, DETRAS del cristal
        'setblock 0 200 3 minecraft:sea_lantern;wait 2;' +
        # camara LATERAL y baja: el suelo de los dos lados entra en el encuadre
        'tp @s -3 201 -4 14 20;wait 30;' +
        # 1) COMPUESTA, tinte OFF
        'organellium light tinte off;wait 80;organellium light albedo campo;wait 10;organellium shot cr1-off;' +
        # 2) COMPUESTA, tinte ON (se rehornea el campo: 256 secciones a 8 por frame)
        'organellium light tinte on;wait 80;organellium light albedo;wait 10;organellium light albedo campo;wait 10;organellium shot cr2-on;' +
        # 3) CAMPO CRUDO con el tinte ON: si aqui no hay azul, el fallo es del horneado
        'organellium light debug on;wait 6;organellium shot cr3-crudo-on;' +
        # 4) CAMPO CRUDO con el tinte OFF (la referencia del crudo)
        'organellium light tinte off;wait 80;organellium light albedo campo;wait 10;organellium shot cr4-crudo-off;' +
        'organellium light debug off')
    Write-Host '[captura] escena=cristal (cristal AZUL + linterna marina + lateral: 4 fotos en UNA sesion)'
}
elseif ($Escena -eq 'dimension') {
    # ================== G16/G19: EL CAMBIO DE DIMENSION NO SE HEREDA ==================
    # DOS SALAS IDENTICAS, a las MISMAS coordenadas absolutas: una en el Overworld y otra en el Nether.
    # Es la forma de que el bug sea VISIBLE y no una teoria: las claves del motor son coordenadas (el
    # sello del anillo, la clave del brick), asi que si el reset no existe, la sala del Nether hereda
    # los emisores y la geometria de la del Overworld SIN QUE NADIE LOS PONGA en el Nether.
    # La foto `dim2-nether` se juzga CONTRA `dim1-overworld`: tienen que salir iguales porque las dos
    # tienen la misma lava y la misma antorcha. Lo que NO puede pasar es que la del Nether salga
    # iluminada antes de que se construya (o con la luz de otra parte de la sala).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;' +
        # ---- el Overworld ----
        'fill -10 196 -10 10 207 10 minecraft:air;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:smooth_stone;wait 4;' +
        'fill -5 200 -5 5 204 5 minecraft:smooth_stone;wait 3;' +
        'fill -4 200 -4 4 203 4 minecraft:air;wait 3;' +
        'setblock 0 200 0 minecraft:lava;wait 2;' +
        'setblock 3 200 3 minecraft:torch;wait 2;' +
        'tp @s 0 203 -4 0 28;wait 140;organellium shot dim1-overworld;' +
        # ---- EL CAMBIO: la misma camara y la MISMA sala, en el Nether ----
        'execute in minecraft:the_nether run tp @s 0 203 -4 0 28;wait 30;' +
        'fill -10 196 -10 10 207 10 minecraft:air;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:smooth_stone;wait 4;' +
        'fill -5 200 -5 5 204 5 minecraft:smooth_stone;wait 3;' +
        'fill -4 200 -4 4 203 4 minecraft:air;wait 3;' +
        'setblock 0 200 0 minecraft:lava;wait 2;' +
        'setblock 3 200 3 minecraft:torch;wait 2;' +
        'wait 140;organellium shot dim2-nether;' +
        # ---- y VOLVER: el cambio inverso tambien tiene que resetear ----
        'execute in minecraft:overworld run tp @s 0 203 -4 0 28;wait 140;organellium shot dim3-vuelta')
    Write-Host '[captura] escena=dimension (misma sala en Overworld y Nether: G16/G19)'
}
elseif ($Escena -eq 'planicie') {
    # ================== LA PLANICIE DE ANTORCHAS (2026-11-23, pedido del General) ==================
    #
    # QUE MIDE: 16 antorchas AISLADAS en una rejilla de 32 bloques sobre una plataforma sellada. Una
    # antorcha alcanza 14 bloques, asi que con 32 de separacion cada pozo es un DISCO de 14 bloques
    # rodeado de oscuridad. Cualquier luz entre los discos es un fallo, y se ve a ojo y se mide.
    #
    # POR QUE LA PLATAFORMA ES GRUESA (11 capas): el mundo tiene lava en cuevas. Con 11 bloques de
    # piedra entre la superficie y las cuevas de arriba, cualquier luz que llegue al suelo tiene que
    # HABER ATRAVESADO PIEDRA => si aparece, la oclusion esta rota (que es el defecto que se busca).
    #
    # POR QUE 32 Y NO 8: con 8 los pozos se solapan y "todo iluminado" no distingue "bien" de "velo".
    # Con 32, el centro de cada celda esta a 16 de las cuatro antorchas: FUERA del alcance de todas.
    #
    # `/fill` topa en 32.768 bloques y lo rechaza EN SILENCIO (landmine 178): cada capa es 129 x 129
    # = 16.641 => una capa por fill.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doFireTick false;' +
        # [DELTA] D0 (2026-11-24): el RELOJ ES UN PARAMETRO (`-Daytime`, 18000 por defecto =
        # medianoche). El banco de luz mide a medianoche porque de dia el cielo tapa los charcos,
        # pero la puerta "el dia no se toca" necesita la MISMA escena a mediodia: con la hora
        # cableada habia que inventar una escena nueva y comparar cosas distintas. (o_-)
        "time set $Daytime;weather clear;gamemode spectator;" +
        # [DELTA] (2026-11-24) **FORCELOAD: LOS `fill` SON ABSOLUTOS Y EL CHUNK TIENE QUE ESTAR CARGADO.**
        #
        # MEDIDO esta noche: con la cantera (`-KeepSaves`) la corrida aplico los MISMOS 64 comandos que
        # la buena y la foto salio SIN antorchas ni pozos; la cuenta de emisores no hizo el escalon de
        # las 16 antorchas (`0 -> 4 -> 13 -> 20`, los 20 son lava de la cantera) mientras la corrida
        # buena hizo `0 -> 430 -> 41 -> 0 -> 8 -> 16`. La causa no es la luz: el `tp` de la escena va AL
        # FINAL, asi que las 11 capas de `fill` y los 16 `setblock` se mandan con el jugador en la
        # posicion GUARDADA del mundo de la cantera; si esa posicion no esta sobre (0,200,0) los chunks
        # no estan cargados y `/fill`/`setblock` se RECHAZAN EN SILENCIO (landmine 178). Con un mundo
        # fresco el jugador cae en el spawn y el fallo no se ve, por eso llevaba tres dias pasando.
        'forceload add -80 -80 80 80;wait 20;')
    for ($y = 190; $y -le 199; $y++) {
        $Cmds += "fill -64 $y -64 64 $y 64 minecraft:stone;wait 2;"
    }
    $Cmds += 'fill -64 200 -64 64 200 64 minecraft:smooth_stone;wait 6;'
    foreach ($tx in @(-48, -16, 16, 48)) {
        foreach ($tz in @(-48, -16, 16, 48)) {
            $Cmds += "setblock $tx 201 $tz minecraft:torch;wait 1;"
        }
    }
    # [DELTA] (2026-11-24) **LA COLUMNA DE LA CAMARA SE LIMPIA: LA CANTERA TRAE RESTOS DE OTRAS ESCENAS.**
    # MEDIDO: a y=300 la foto salia con un suelo a DOS BLOQUES y sin pozos; era la plataforma del
    # `reemplazo` (y=298) que se guardo en la cantera a las 16:04. Bajar la camara a 250 lo arreglaba
    # pero ROMPE al verificador (saca la plataforma del encuadre y su escala medida da 10,88 px/bloque
    # en vez de ~7,7 => proyecta los pozos entre antorchas y reporta fallos que no existen). La
    # solucion buena: camara en 300 (la canonica) y el aire despejado entre ella y nuestra plataforma.
    # 31 capas de 129x129 = 16.641 bloques (< 32.768, landmine 178) => una por fill. (x_x)
    for ($y = 290; $y -le 320; $y++) {
        $Cmds += "fill -64 $y -64 64 $y 64 minecraft:air;wait 1;"
    }
    # El forceload se retira para no dejar chunks clavados en el mundo de la cantera. (o_-)
    $Cmds += 'forceload remove all;'
    # La camara, 100 bloques encima del suelo y a plomo: la rejilla cae alineada con la pantalla y
    # el verificador puede buscar el pico y extrapolar el periodo sin saber la matriz.
    # [DELTA] S5-V7b: `wait 1200` (40 s a 30 fps) y no 240. MEDIDO: con 8 s el barrido del anillo de
    # emisores (4 slots/frame sobre 8000) todavia no habia llegado a 12 de las 16 antorchas y sus
    # secciones ya estaban horneadas SIN emisores => tile valido y vacio => vanilla para siempre.
    # Con 40 s se separa "es lento" de "no llega nunca".
    # [DELTA] (2026-11-24) `wait 400` CON EL BARRIDO RAPIDO: la receta de corridas cortas de AGENTS
    # (`-Dorganellium.light.occupancy.slotsPerFrame=64`) hace el barrido de las 8.000 secciones en
    # 125 frames (~4 s a 30 fps). Los 1200 ticks (40 s) eran para el barrido de 4/frame, que tarda 66 s.
    # Se dejan 400 (20 s) como margen para el horneado y para que la foto no salga a medio construir. (o_-)
    # [DELTA] (2026-11-24) **LA CAMARA BAJA A 250: EN LA CANTERA HAY UNA PLATAFORMA VIEJA A ~298.**
    # MEDIDO esta noche: a y=300 la foto salia con un SUELO A DOS BLOQUES de la camara y sin pozos,
    # mientras la sonda al lado de la antorcha leia `nivel=13 luma=0.408` en el atlas: el campo y el
    # mundo estaban bien y la foto miraba otra cosa. La cantera se guardo a las 16:04 con la
    # plataforma del `reemplazo` (y=298) de las corridas de la manana, y la `planicie` construye a
    # y=200 => desde 300 se ve la tapa de la vieja. A 250 (50 bloques sobre la nuestra) el encuadre
    # cubre los 129 bloques de plataforma y no hay nada entre medias. El verificador mide la escala
    # EN LA FOTO, asi que la altura no le importa. (x_x)
    $Cmds += 'tp @s 0.5 300 0.5 0 90;wait 400'
    Write-Host '[captura] escena=planicie (16 antorchas aisladas en rejilla de 32: pozos nitidos y nada entre ellos)'
}
elseif ($Escena -eq 'l128') {
    # ================== LA CALIDAD A 128 BLOQUES (2026-11-23) ==================
    #
    # QUE MIDE, todo en UNA foto (el encuadre esta pensado para eso):
    #   - CHARCO CALIDO Y CIRCULAR de la antorcha de delante (12 bloques del ojo): color, forma y
    #     BLOOM. Es el nucleo, que tiene que ser el de siempre.
    #   - LUZ LEJANA: torre de lava a ~140 bloques del ojo (128 + los 12 de la camara). Ahi el near
    #     tier no llega (su alcance es el nivel del emisor, 15) y lo que se ve es el far tier: si el
    #     suelo junto a la torre sale calido, la luz lejana tiene color; si sale gris, manda vanilla.
    #   - SOMBRA: un pilar de piedra ENTRE la lava y la camara. Su sombra cae hacia el jugador, o sea
    #     que se ve en el suelo de delante. Si la luz lejana atraviesa el pilar, no hay oclusion.
    #
    # `/fill` topa en 32.768 bloques y se RECHAZA EN SILENCIO (landmine 178): el barrido de aire va
    # por LOSETAS de 65 x 23 x 16 = 23.920.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doFireTick false;' +
        'gamemode spectator;wait 20;')
    for ($z = -24; $z -le 176; $z += 16) {
        $z1 = [Math]::Min($z + 15, 176)
        $Cmds += "fill -32 192 $z 32 214 $z1 minecraft:air;wait 2;"
    }
    # [DELTA] (2026-11-23) SHROOMLIGHT Y NO LAVA NI MAGMA: la lava FLUYE (sus bloques cambian entre
    # frames: escena no reproducible, landmine 109) y el magma solo emite NIVEL 3, asi que su charco
    # mide 3 bloques y no se ve a 140. El shroomlight es ESTATICO, de NIVEL 15 y calido: es el unico
    # que prueba "luz con color a 128 bloques" sin meter un fluido en la escena.
    $Cmds += ('fill -32 200 -16 32 200 176 minecraft:smooth_stone;wait 6;' +
        'setblock 0 201 0 minecraft:torch;wait 2;' +
        'fill -2 201 126 2 206 130 minecraft:shroomlight;wait 4;' +
        # [DELTA] (2026-11-23) EL PILAR DE LA SOMBRA, pegado a la fuente: a 2 bloques de la cara del
        # shroomlight (z=126) el pilar (z=122..124) tapa el rayo a un punto que esta a la MISMA
        # distancia de la fuente que su referencia (8 bloques => nivel 7). Asi la pareja sombra/luz es
        # comparable: (5,201,118) tapado contra (-5,201,118) al aire.
        'fill 4 201 122 6 206 124 minecraft:quartz_block;wait 4;' +
        'tp @s 0 204 -12 0 6;wait 240')
    Write-Host '[captura] escena=l128 (antorcha a 12, shroomlight a 140 y pilar: color, sombra y bloom a 128)'
}
elseif ($Escena -eq 'l128zoom') {
    # ================== EL ZOOM A 128 BLOQUES (2026-11-23, pedido del General) ==================
    #
    # "hacer la escena desde arriba un poco angulado como 80 grados hacia el punto de 128 bloques y
    # usar un FOV muy pequeno para hacer zoom y ver los detalles".
    #
    # Misma escena que `l128` (antorcha cerca, shroomlight a 128, pilar de sombra), pero la camara se
    # pone a 50 bloques SOBRE el pozo lejano mirando casi en vertical (pitch 80: el centro del encuadre
    # cae en z = 119 + 50/tan(80) = 127,8) y con `-Fov 0.0` (30 grados, el zoom maximo del juego).
    # A 50 bloques con 30 grados el encuadre cubre 2*50*tan(15) = 26,8 bloques: el pozo (15) y el
    # pilar entran casi enteros. Es la foto para JUZGAR el detalle lejano, no para medir la tasa.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doFireTick false;' +
        'gamemode spectator;wait 20;')
    for ($z = -24; $z -le 176; $z += 16) {
        $z1 = [Math]::Min($z + 15, 176)
        $Cmds += "fill -32 192 $z 32 214 $z1 minecraft:air;wait 2;"
    }
    $Cmds += ('fill -32 200 -16 32 200 176 minecraft:smooth_stone;wait 6;' +
        'setblock 0 201 0 minecraft:torch;wait 2;' +
        'fill -2 201 126 2 206 130 minecraft:shroomlight;wait 4;' +
        'fill 4 201 122 6 206 124 minecraft:quartz_block;wait 4;' +
        'tp @s 0 251 119 0 80;wait 240')
    Write-Host '[captura] escena=l128zoom (zoom a 128: camara a 50 bloques encima del pozo, pitch 80)'
}
elseif ($Escena -eq 'borde') {
    # ================== LA DEGRADACION A DISTANCIA (2026-11-19) ==================
    # QUE MIDE: el escalon de los 64 bloques (fin de la caja del campo) y la DIRECCION de la
    # luz lejana. Una sola escena, tres superficies del MISMO material y a la MISMA distancia de
    # la fuente, con la fuente FUERA de la caja (a 96-112 bloques del jugador):
    #
    #   - SUELO (normal +Y) a 100 bloques del lago: la direccion a la lava es casi horizontal, asi
    #     que su N.L es PEQUENO.
    #   - MURO DEL FONDO (normal -Z, a 8 bloques detras del lago): mira de frente a la lava => N.L
    #     casi 1. Es el CONTROL POSITIVO de la direccion.
    #   - PANEL LATERAL (normal -X, en x=9): mira a la lava con ~20 grados => N.L intermedio.
    #
    # HOY la cola entra como ESCALAR (`cola * (1 - autoridad)`, sin N.L), asi que las tres reciben
    # lo mismo: si el muro del fondo NO sale claramente mas claro que el suelo, la direccion no
    # esta llegando y la degradacion es ARITMETICA, no de resolucion.
    #
    # Y de paso: el suelo se ve de cerca a lejos, asi que su gradiente delata el escalon de los 64
    # (donde acaba la caja y empieza la escalera de 16 bloques).
    # [DELTA] LUMINA 2.0 (2026-11-19, T12) **EL BARRIDO DE AIRE VA EN LOSETAS, PORQUE EL DE ANTES
    # FALLABA EN SILENCIO.**
    #
    # Estaba como `fill -40 195 -12 40 216 140 air`: **272.646 bloques**, y `/fill` topa en 32.768 =>
    # el comando se rechaza SIN decir nada (el `sendCommandFeedback false` de arriba tampoco ayuda). La
    # escena se media entonces sobre el mundo HEREDADO de la corrida anterior: MEDIDO el 19-11, el A/B de
    # la ganancia salio con la SALA de `sala` en vez de `borde` y las dos fotos no eran comparables. La
    # misma bomba estaba en `cueva` (109.265). Ahora 81 x 22 x 16 = 28.512 por loseta. (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    for ($z = -12; $z -le 140; $z += 16) {
        $z1 = [Math]::Min($z + 15, 140)
        $Cmds += "fill -40 195 $z 40 216 $z1 minecraft:air;wait 2;"
    }
    $Cmds += ('fill -16 199 -10 16 199 130 minecraft:smooth_stone;wait 6;' +
        'fill -4 199 66 4 199 74 minecraft:lava;wait 4;' +
        'fill -16 200 82 16 205 82 minecraft:smooth_stone;wait 3;' +
        'fill 9 200 32 10 205 52 minecraft:smooth_stone;wait 3;' +
        # [DELTA] (2026-11-19) EL BARRIDO DE LA ESCALERA VA A 4 CHUNKS/FRAME: la ventana son 4.225
        # chunks, asi que la PRIMERA pasada tarda ~1.056 frames (35 s a 30 fps) y la lava de esta escena
        # (a 6 chunks) solo la ve la SEGUNDA. Con `wait 200` la foto salia con la escalera VACIA
        # (`n=0` en el log) y el suelo negro. 1500 frames = 50 s a 30 fps: pasada completa + margen.
        'tp @s 0 202 -6 0 2;wait 1500')
    Write-Host '[captura] escena=borde (lago de lava a 72 bloques FUERA de la caja: suelo, muro de frente y panel lateral)'
}
elseif ($Escena -eq 'lejos') {
    # ==================== LA CAIDA DE LA COLA CON LA DISTANCIA (2026-11-19, T11) ====================
    # QUE MIDE: el campo lejano a 86 / 134 / 180 bloques de la MISMA fuente, con el RECEPTOR pegado a la
    # camara (sin niebla) y la FUENTE DETRAS.
    #
    # LA GEOMETRIA ES LA UNICA QUE FUNCIONA, y costo deducirla: para que el N.L valga 1, la cara que
    # VEMOS tiene que mirar a la fuente, asi que la camara y la fuente estan del MISMO lado del muro =>
    # la fuente va DETRAS del jugador y los muros DELANTE. Ademas la lava tiene que quedar FUERA de la
    # caja del campo (z -70..58), o el nucleo horneado taparia la cola; y los muros a menos de 134 de la
    # camara, que es donde empieza la niebla (0,7 * 192).
    #
    #   lava    z -90..-82   (84 bloques detras de la camara, 12 FUERA de la caja)
    #   muro A  z + 4        => d = 86    (pegado: el pico de cerca, la referencia)
    #   muro B  z + 52       => d = 134
    #   muro C  z + 98       => d = 180   (el doble de A: la caida en una sola imagen)
    #
    # Los tres miran a -Z (a la camara Y a la lava) y estan separados en X para no taparse. Se miden con
    # `foto_region.py` sobre el CENTRO de cada muro, y la referencia de cada uno es el SUELO que tiene al
    # lado (misma profundidad, misma niebla): lo que se compara es R-B, que es 0 en el gris del cielo y
    # solo sube donde llega el ambar de la lava.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    # El barrido del aire: /fill tiene un tope de 32.768 bloques por comando, asi que va en losetas de
    # 26 en Z (67 x 17 x 26 = 29.614). Sin esto la lava y los muros caen dentro de una montana y el
    # rayo de oclusion se tapa: la escena mediria CERO y pareceria que la cola no llega. (x_x)
    for ($z = -92; $z -le 108; $z += 26) {
        $z1 = [Math]::Min($z + 25, 108)
        $Cmds += "fill -20 196 $z 46 212 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -30 199 -92 46 199 108 minecraft:smooth_stone;wait 6;' +
        'fill -6 199 -90 6 199 -82 minecraft:lava;wait 4;' +
        'fill -12 200 4 -2 210 4 minecraft:smooth_stone;wait 2;' +
        'fill 0 200 52 16 210 52 minecraft:smooth_stone;wait 2;' +
        'fill 30 200 98 46 210 98 minecraft:smooth_stone;wait 2;' +
        'tp @s 0 202 -6 0 2;wait 1500')
    Write-Host '[captura] escena=lejos (lava DETRAS a 84 bloques; muros a 86/134/180 de ella: la caida de la cola)'
}
elseif ($Escena -eq 'lejos-sombra') {
    # ============== S4-ter: LA LUZ Y LA SOMBRA A ~100 BLOQUES (2026-11-20) ==============
    # QUE MIDE: que el resplandor de una lava a ~100 bloques LLEGUE y que un obstaculo LO TAPE, en
    # horizontal (una pared delante del receptor) y en vertical (un techo encima del receptor).
    #
    # POR QUE ESTA ESCENA: `lejos` pide el resplandor, pero no la sombra. Con la ventana de busqueda
    # del far tier a +-64 bloques (FAR_BUSQUEDA = 4) la visibilidad se evalua igual que en el near
    # tier (el mismo `orgTransmitencia255`), asi que "hay luz a 100" y "se tapa" se pueden medir en la
    # MISMA foto con dos receptores gemelos: uno al aire y otro con una pared de 16x14 delante.
    #
    # GEOMETRIA (camara en (0,202,-6) mirando +Z, pitch 2; la lava va DETRAS):
    #   lava           z -90..-82, x -6..6          (a ~95 bloques de los receptores)
    #   receptor A     x -30..-18, z 8..9, y 200..212   AL AIRE      -> debe salir ambar
    #   receptor B     x  18..30, z 8..9, y 200..212   CON TAPADERA -> debe salir gris
    #   tapadera       x  16..32, z -8..-7, y 200..215   (mas alta y ancha que una celda de 8)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    # El barrido del aire va en losetas de 10 en Z (121 x 23 x 10 = 27.830 < 32.768): `/fill` topa en
    # 32.768 bloques y un comando de mas se RECHAZA EN SILENCIO (landmine 178), que aqui seria medir
    # sobre el mundo de la corrida anterior.
    for ($z = -92; $z -le 24; $z += 10) {
        $z1 = [Math]::Min($z + 9, 24)
        $Cmds += "fill -60 196 $z 60 218 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -60 199 -92 60 199 24 minecraft:smooth_stone;wait 6;' +
        'fill -6 199 -90 6 199 -82 minecraft:lava;wait 4;' +
        'fill -30 200 8 -18 212 9 minecraft:smooth_stone;wait 2;' +
        'fill 18 200 8 30 212 9 minecraft:smooth_stone;wait 2;' +
        'fill 16 200 -8 32 215 -7 minecraft:smooth_stone;wait 2;' +
        'tp @s 0 202 -6 0 2;wait 1500')
    Write-Host '[captura] escena=lejos-sombra (lava a ~100; receptor al aire, con tapadera y suelo bajo techo)'
}
elseif ($Escena -eq 'lejos-100') {
    # ============== S4-quater: LA LUZ Y LA SOMBRA A ~100 BLOQUES, EN CUADRO (2026-11-21) ==============
    # QUE MIDE: que la luz de una lava a 95 bloques LLEGUE a una superficie a 8 bloques de altura
    # (distancia VERTICAL ademas de horizontal) y que un muro la TAPE. Dos columnas gemelas, mismo
    # material y misma distancia a la lava; la derecha lleva un muro entre ella y el lago.
    #
    # POR QUE UNA ESCENA NUEVA: en `lejos-sombra` los receptores quedan a 60 grados del eje de la
    # camara (FOV 50) => NO SALEN EN LA FOTO, y las dos regiones que se median eran las caras de los
    # mismos pilares de piedra: R-B identico por construccion. Se mide lo que se ve, no lo que se cree.
    #
    # GEOMETRIA (camara en (0,215,42) mirando -Z con pitch 38; la lava al fondo):
    #   lava        z -90..-82, x -6..6, y 199          -> a 95 bloques de las columnas
    #   columna A   x -14..-8,  z 8..10, y 200..207     AL AIRE
    #   columna B   x   6..12,  z 8..10, y 200..207     CON MURO delante
    #   muro        x   5..13,  z -2..-1, y 195..215    (entre la lava y la columna B)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    # Barrido del aire en losetas de 10 en Z (121 x 23 x 10 = 27.830 < 32.768: `/fill` topa ahi y
    # un comando de mas se RECHAZA EN SILENCIO, landmine 178). (o_-)
    for ($z = -92; $z -le 44; $z += 10) {
        $z1 = [Math]::Min($z + 9, 44)
        $Cmds += "fill -60 196 $z 60 218 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -60 199 -92 60 199 44 minecraft:smooth_stone;wait 6;' +
        'fill -6 199 -90 6 199 -82 minecraft:lava;wait 4;' +
        'fill -14 200 8 -8 207 10 minecraft:smooth_stone;wait 2;' +
        'fill 6 200 8 12 207 10 minecraft:smooth_stone;wait 2;' +
        'fill 5 195 -2 13 215 -1 minecraft:smooth_stone;wait 2;' +
        'tp @s 0 215 42 180 22;wait 1500')
    Write-Host '[captura] escena=lejos-100 (dos columnas a 95 bloques y 8 de alto: una al aire, una tras muro)'
}
elseif ($Escena -eq 'lejos-sombra2') {
    # ============== S4-quater-bis: LA SOMBRA A 95 BLOQUES, MEDIBLE POR PARCHES (2026-11-21) ==============
    # QUE MIDE: la MISMA pregunta que `lejos-100` pero sin columnas: dos PARCHES DE SUELO simetricos a
    # 95 bloques de la lava, uno al aire (izquierda) y otro detras de un muro de 21x21 (derecha). La
    # foto da dos regiones grandes y comparables, y el muro es ancho y alto para que tape el CENTRO DE
    # CELDA de las dos columnas de celdas del parche tapado (el far tier decide en el centro de una
    # celda de 8: un obstaculo estrecho puede dejar el centro al aire y no tapar nada).
    #
    # GEOMETRIA (camara en (0,214,30) mirando -Z, pitch 25):
    #   lava        z -90..-82, x -6..6, y 199        -> a 95 bloques de los parches
    #   parche A    x -30..-18, z 2..14 (SUELO)       AL AIRE        -> debe salir ambar
    #   parche B    x  18..30, z 2..14 (SUELO)        CON MURO       -> debe salir gris
    #   muro        x  14..34, z -6..-5, y 195..215   (entre la lava y el parche B)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    for ($z = -92; $z -le 44; $z += 10) {
        $z1 = [Math]::Min($z + 9, 44)
        $Cmds += "fill -60 196 $z 60 218 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -60 199 -92 60 199 44 minecraft:smooth_stone;wait 6;' +
        'fill -6 199 -90 6 199 -82 minecraft:lava;wait 4;' +
        'fill 4 195 -6 44 215 -5 minecraft:smooth_stone;wait 2;' +
        # [DELTA] (2026-11-21) DOS FOTOS, UNA POR PARCHE. A 95 bloques y con el parche a 24 del eje, la
        # vista ancha deja los dos en los BORDES del encuadre (47 grados de 51 de medio-FOV) y el de la
        # derecha se sale. Dos fotos con la camara centrada en cada parche dan la misma region de
        # pixeles en las dos => el A/B no depende del encuadre. (o_-)
        'tp @s -24 205 18 180 45;wait 200;organellium shot lejos-a;wait 60;' +
        'tp @s 24 205 18 180 45;wait 200;organellium shot lejos-b;wait 60;' +
        'tp @s 0 214 30 180 25;wait 1500')
    Write-Host '[captura] escena=lejos-sombra2 (dos parches de suelo a 95: uno al aire, uno tras muro 21x21)'
}
elseif ($Escena -eq 'lejos-altura') {
    # ============== S4-quater-ter: LA SOMBRA EN ALTURA A 95 BLOQUES (2026-11-21) ==============
    # QUE MIDE: lo mismo que `lejos-sombra2` pero con los DOS receptores ELEVADOS 8 bloques: el rayo
    # desde la lava (y 200) hasta la superficie del pad (y 208) tiene componente VERTICAL, asi que si
    # la sombra aguanta aqui, aguanta en las dos direcciones.
    #
    # LA TRAMPA DE LA CELDA (landmine del far tier): el gather decide en el CENTRO de una celda de 8.
    # Por eso los pads son de 8 bloques de alto (y 200..207): la muestra de la superficie (y 208) cae
    # en la celda 208..215, cuyo centro (211,5) esta en AIRE. Un pad de 6 dejaria el centro DENTRO del
    # solido y el far tier lo descartaria (objeto mas fino que su celda).
    #
    # GEOMETRIA (camaras en (+-24,216,18) mirando -Z, pitch 40):
    #   lava        z -90..-82, x -6..6, y 199
    #   pad A       x -30..-18, z 2..14, y 200..207   AL AIRE
    #   pad B       x  18..30, z 2..14, y 200..207   CON MURO
    #   muro        x  14..34, z -6..-5, y 195..225  (mas alto que el pad: corta el rayo que sube)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    # El barrido del aire va en losetas de 10 en Z y DOS bandas de Y: `fill -60 196 .. 60 230` son
    # 42.350 bloques y `/fill` topa en 32.768 y RECHAZA EN SILENCIO (landmine 178). (o_-)
    foreach ($yb in @(@(196, 212), @(213, 230))) {
        for ($z = -92; $z -le 44; $z += 10) {
            $z1 = [Math]::Min($z + 9, 44)
            $Cmds += ("fill -60 " + $yb[0] + " $z 60 " + $yb[1] + " $z1 minecraft:air;wait 3;")
        }
    }
    $Cmds += ('fill -60 199 -92 60 199 44 minecraft:smooth_stone;wait 6;' +
        'fill -6 199 -90 6 199 -82 minecraft:lava;wait 4;' +
        'fill -30 200 2 -18 207 14 minecraft:smooth_stone;wait 2;' +
        'fill 18 200 2 30 207 14 minecraft:smooth_stone;wait 2;' +
        'fill 4 195 -6 44 225 -5 minecraft:smooth_stone;wait 2;' +
        'tp @s -24 216 18 180 40;wait 200;organellium shot alt-a;wait 60;' +
        'tp @s 24 216 18 180 40;wait 200;organellium shot alt-b;wait 60;' +
        'tp @s 0 214 30 180 25;wait 1500')
    Write-Host '[captura] escena=lejos-altura (dos pads ELEVADOS 8 a 95 bloques: uno al aire, uno tras muro)'
}
elseif ($Escena -eq 'escalon-caja') {
    # ================== S0: DONDE MUERE LA SOMBRA (2026-11-20) ==================
    # QUE MIDE: el escalon de los ~32-36 bloques, que es lo que el General ve como "me alejo 30-40
    # bloques y pierde la sombra". No es la caja (+-64 desde el JUGADOR): es el alcance del emisor en
    # el gather (`OrganelliumFarField.REACH = 32`) y el del near tier (`alcanceDe = min(nivel,15)`).
    #
    # SON MUROS Y NO PILARES, y esa fue la primera leccion de esta escena: un pilar de 3 bloques es MAS
    # ESTRECHO que la celda del far tier (8 bloques), asi que el rayo desde el centro de la celda al
    # emisor lo ESQUIVA y no hay sombra que medir. El muro mide 17 de ancho y 6 de alto: cualquier
    # centro de celda detras de el tiene el rayo tapado.
    #
    #   lava     z = -10..-2   (13 x 9, el unico emisor)
    #   muro A   z = 22..24    => a ~24-26 bloques del borde de la lava  => DENTRO del alcance (32)
    #   muro B   z = 42..44    => a ~44-46 bloques                        => FUERA
    #
    # DOS FOTOS en la misma sesion (la sombra de un muro esta DETRAS de el, y desde esa camara no se ve
    # la del otro: se mira cada uno desde su lado, con el muro al fondo y su sombra delante).
    #
    # LA LAVA ES UNA FRANJA LARGA EN X, y no un charco: asi la distancia desde la lava depende SOLO de
    # Z, y el suelo a la izquierda y a la derecha del muro esta IGUAL de lejos de la fuente. Con un
    # charco, la referencia lateral estaba 5 bloques mas lejos y el 9 % de "sombra" podia ser geometria.
    #
    # El barrido de aire va en losetas de 12 en Z (93 x 21 x 12 = 23.436 < 32.768).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    for ($z = -14; $z -le 82; $z += 12) {
        $z1 = [Math]::Min($z + 11, 82)
        $Cmds += "fill -46 194 $z 46 214 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -44 199 -12 44 199 80 minecraft:smooth_stone;wait 6;' +
        'fill -40 199 -10 40 199 -2 minecraft:lava;wait 4;' +
        'fill -10 200 22 10 205 24 minecraft:smooth_stone;wait 2;' +
        'fill -10 200 42 10 205 44 minecraft:smooth_stone;wait 2;' +
        # la escalera barre el mundo a 4 chunks/frame: 1500 frames = 50 s a 30 fps (pasada completa)
        'tp @s 0 213 40 180 45;wait 1500;organellium shot s0-muro-a;' +
        'tp @s 0 213 60 180 45;wait 40;organellium shot s0-muro-b')
    Write-Host '[captura] escena=escalon-caja (muros a 25 y 45 bloques de la MISMA lava: dos fotos, el escalon de la sombra)'
}
elseif ($Escena -eq 'charco-lago') {
    # ================== D1/D2: LA FORMA DEL CHARCO LEJANO (2026-11-20) ==================
    # EL REPORTE DEL GENERAL: en su mundo, un lago de lava deja "un cuadro de oscuridad raro y un campo
    # de irradiancia cuadrado feo"; pide que "si es intencional la irradiancia, debe ser esferico como
    # la luz".
    #
    # DOS CAUSAS EN EL CODIGO (leidas, no supuestas):
    #   1. `orgTransmitencia255(ep, center)` arranca DENTRO del bloque emisor: en un lago, el rayo de una
    #      lava del fondo cruza las otras lavas del propio lago => solo iluminan las del BORDE. De ahi
    #      la banda oscura y el charco descentrado.
    #   2. el composito lee el atlas del far tier con `imageLoad` (vecino mas proximo): una celda de 8
    #      bloques se pinta como un CUADRADO de 8x8. De ahi el escalon cuadrado.
    #
    # LA ESCENA: lago de 9x9 en el CENTRO de una plataforma lisa, camara al sur mirando al lago. El
    # instrumento es un PERFIL RADIAL: la luma del suelo a r = 20, 30 y 40 en 12 direcciones. Un charco
    # de verdad da max/min ~1,1; un cuadrado da 2-3, y el lado oscuro sale < 0,5 del lado claro.
    # El barrido de aire va en losetas de 20 en Z (69 x 21 x 20 = 28.980 < 32.768): el de antes
    # (`fill -34 194 -34 34 214 34` = 92.480) lo rechaza /fill EN SILENCIO (`EscenasFillTest`).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    for ($z = -34; $z -le 34; $z += 20) {
        $z1 = [Math]::Min($z + 19, 34)
        $Cmds += "fill -34 194 $z 34 214 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -30 199 -30 30 199 30 minecraft:smooth_stone;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:lava;wait 4;' +
        'tp @s 0 205 20 180 25;wait 1500')
    Write-Host '[captura] escena=charco-lago (lago 9x9 centrado, camara al sur: el perfil radial del charco)'
}
elseif ($Escena -eq 'charco-cenital') {
    # ================== EL INSTRUMENTO DE LA FORMA: VISTA CENITAL (2026-11-20) ==================
    # POR QUE EXISTE: el perfil radial de `charco-lago` mide sobre una foto en PERSPECTIVA, y ahi un
    # pixel de radio no es un bloque (el suelo se aleja con la profundidad) y el semicirculo de arriba
    # cae sobre el CIELO. MEDIDO el 20-11: `max/min` salia 6-10 sin que la luz tuviera nada que ver.
    #
    # CON LA CAMARA MIRANDO HACIA ABAJO, un circulo de pixeles alrededor del centro ES un circulo de
    # bloques: el mismo radio en pantalla es el mismo radio en el mundo en las 12 direcciones. Eso es
    # lo que convierte "esferico o cuadrado" en un numero (foto_radio.py: max/min por radio).
    #
    # OJO CON LA ALTURA DE LA CAMARA (medido el 20-11, primer intento fallido): la caja del near tier
    # son 8x4x8 SECCIONES centradas en el jugador, o sea +-32 bloques en Y. Con la camara a y=250 el
    # suelo (y=199) queda FUERA de la caja y el mapa que sale es solo el campo lejano: una meseta plana
    # de 0,148 en toda la plataforma, sin el charco del near tier. La camara va a y=230 (31 bloques
    # sobre el suelo, dentro de la caja): FOV 70 cubre +-21 bloques en vertical y +-38 en horizontal,
    # que es todo lo que hace falta para un charco de lava.

    # [DELTA] S5-P1b: LA HORA Y EL TIEMPO SE FIJAN EN LA ESCENA.
    #
    # MEDIDO el 22-11 (A/B del canal aditivo por SHA): sin `time set` los dos brazos caian en DIAS
    # distintos (el mundo se juega unos minutos entre corridas) => fase de LUNA distinta => el termino
    # de cielo del lightmap cambiaba en TODA la plataforma y el A/B medía eso, no la luz. El cielo es
    # un confounder de primer orden cuando se compara por SHA (landmine 138). (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'time set 18000;weather clear;gamemode spectator;wait 20;')
    # [DELTA] S5-P1 (2026-11-23): LA COLUMNA SE VACIA DESDE y=150, NO DESDE 194.
    #
    # MEDIDO esta noche: al reusar un mundo caliente (-KeepSaves) la escena dejaba lava de una corrida
    # anterior a y192-193 (por DEBAJO de 194), y esa lava de abajo iluminaba la plataforma a nivel ~9 y
    # ANAGABA el charco cercano: el borde del lago medía 9 donde tocaba 14. Un instrumento que no limpia
    # su columna mide el mundo anterior, no el suyo. Se barre 150..214 en bandas de 18 capas para NO
    # pasar de 32768 bloques por /fill (landmine 178: los /fill grandes se rechazan EN SILENCIO). (x_x)
    for ($y = 150; $y -le 214; $y += 18) {
        $y1 = [Math]::Min($y + 17, 214)
        for ($z = -34; $z -le 34; $z += 20) {
            $z1 = [Math]::Min($z + 19, 34)
            $Cmds += "fill -34 $y $z 34 $y1 $z1 minecraft:air;wait 2;"
        }
    }
    $Cmds += ('fill -30 199 -30 30 199 30 minecraft:smooth_stone;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:lava;wait 4;' +
        'tp @s 0 230 0 180 90;wait 1500')
    Write-Host '[captura] escena=charco-cenital (lago 9x9, camara CENITAL a 51 bloques: la forma en numeros)'
}
# [DELTA] S5-P0-bis (2026-11-22): EL TECHO DE LA CAJA, EN UNA FOTO. Esta escena es
# `charco-cenital` con la camara a 47 bloques sobre el suelo (y=246). Con la caja de 4 secciones
# (+-32) el suelo quedaba FUERA y la foto no tenia charco; con la de 8 (sesgada) entra. Es la
# medida del "a partir de una altura muy corta se pierde detalle": si el delta entre los dos
# brazos es grande, el techo era el problema y no la ley. (⌒‿⌒)
elseif ($Escena -eq 'charco-alto') {
    # ================== EL INSTRUMENTO DE LA FORMA: VISTA CENITAL (2026-11-20) ==================
    # POR QUE EXISTE: el perfil radial de `charco-lago` mide sobre una foto en PERSPECTIVA, y ahi un
    # pixel de radio no es un bloque (el suelo se aleja con la profundidad) y el semicirculo de arriba
    # cae sobre el CIELO. MEDIDO el 20-11: `max/min` salia 6-10 sin que la luz tuviera nada que ver.
    #
    # CON LA CAMARA MIRANDO HACIA ABAJO, un circulo de pixeles alrededor del centro ES un circulo de
    # bloques: el mismo radio en pantalla es el mismo radio en el mundo en las 12 direcciones. Eso es
    # lo que convierte "esferico o cuadrado" en un numero (foto_radio.py: max/min por radio).
    #
    # OJO CON LA ALTURA DE LA CAMARA (medido el 20-11, primer intento fallido): la caja del near tier
    # son 8x4x8 SECCIONES centradas en el jugador, o sea +-32 bloques en Y. Con la camara a y=250 el
    # suelo (y=199) queda FUERA de la caja y el mapa que sale es solo el campo lejano: una meseta plana
    # de 0,148 en toda la plataforma, sin el charco del near tier. La camara va a y=230 (31 bloques
    # sobre el suelo, dentro de la caja): FOV 70 cubre +-21 bloques en vertical y +-38 en horizontal,
    # que es todo lo que hace falta para un charco de lava.

    # [DELTA] S5-P1b: LA HORA Y EL TIEMPO SE FIJAN EN LA ESCENA.
    #
    # MEDIDO el 22-11 (A/B del canal aditivo por SHA): sin `time set` los dos brazos caian en DIAS
    # distintos (el mundo se juega unos minutos entre corridas) => fase de LUNA distinta => el termino
    # de cielo del lightmap cambiaba en TODA la plataforma y el A/B medía eso, no la luz. El cielo es
    # un confounder de primer orden cuando se compara por SHA (landmine 138). (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'time set 18000;weather clear;gamemode spectator;wait 20;')
    for ($z = -34; $z -le 34; $z += 20) {
        $z1 = [Math]::Min($z + 19, 34)
        $Cmds += "fill -34 194 $z 34 214 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -30 199 -30 30 199 30 minecraft:smooth_stone;wait 6;' +
        'fill -4 199 -4 4 199 4 minecraft:lava;wait 4;' +
        'tp @s 0 246 0 180 90;wait 1500')
    Write-Host '[captura] escena=charco-cenital (lago 9x9, camara CENITAL a 51 bloques: la forma en numeros)'
}
elseif ($Escena -eq 'halos') {
    # ================== LA COSTURA POZO/COLA EN DOS EMISORES DEBILES (2026-11-21) ==================
    # POR QUE EXISTE: reporte del General jugando -"estos 2 bloques iluminan poco, sin embargo tienen
    # como un area alrededor suyo que ilumina demasiado... en el caso de la redstone se hace como un
    # circulo y luego la luminancia extra". Es la COSTURA entre el pozo del near tier y la cola del far
    # tier, y se mide con los DOS emisores SOLOS: una antorcha de REDSTONE (nivel 7, pozo de 7 bloques)
    # y una de ALMA (nivel 10), separadas 28 bloques (el alcance de la cola es `level*2`, 20 para el
    # alma: no se tocan), sobre una plataforma LISA a medianoche.
    #
    # LA CAMARA VA CENITAL (y=230, 31 bloques sobre el suelo, DENTRO de la caja del near tier: mas
    # arriba el suelo queda fuera y la foto es solo el campo lejano -medido el 20-11-). Con el pitch a
    # 90 un radio en pantalla ES un radio en bloques, asi que `luz_perfil.py --centro pico` da el
    # perfil radial del pozo y de la cola como numeros. FOV 70 a 31 bloques cubre +-21 en vertical y
    # +-38 en horizontal: los dos emisores entran con margen.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set midnight;' +
        'gamemode spectator;wait 20;')
    for ($z = -34; $z -le 34; $z += 20) {
        $z1 = [Math]::Min($z + 19, 34)
        $Cmds += "fill -34 194 $z 34 214 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -30 199 -30 30 199 30 minecraft:smooth_stone;wait 6;' +
        'setblock -14 200 0 minecraft:redstone_torch;wait 3;' +
        'setblock 14 200 0 minecraft:soul_torch;wait 3;' +
        'tp @s 0 230 0 180 90;wait 1500')
    Write-Host '[captura] escena=halos (redstone nivel 7 y alma nivel 10, separadas 28, cenital a medianoche)'
}
elseif ($Escena -eq 'visita') {
    # ============ EL CACHE, MEDIDO EN UNA SOLA SESION (2026-11-22) ============
    # POR QUE EXISTE: G12 compara DOS corridas y eso mete una varianza que hoy resulto ser el mensaje
    # entero (el frio anclo la caja en sy 12..15 y el caliente en sy 10..13 => el caliente pedia
    # secciones que el frio nunca horneo, 0 % de escenario). Aqui se mide lo que el jugador HACE:
    # entrar, salir y VOLVER, todo en la misma sesion y con el mismo mundo => la caja del regreso es
    # la misma por construccion.
    #
    # LA SECUENCIA: se asienta en el origen (el campo hornea y el barrido guarda la caja en disco),
    # se sube 300 bloques (el anillo rota: las secciones de abajo salen, sus slots pasan a otras), y
    # se vuelve. En el regreso `servidas=` tiene que CRECER: si no crece, el cache no sirve de nada y
    # "ya esta en caché" es mentira.
    #
    # 300 BLOQUES HACIA ARRIBA Y NO HACIA EL LADO: subir no genera chunks nuevos, asi que la medida no
    # se contamina con worldgen (un `tp` de 300 bloques en horizontal carga decenas de chunks).
    # [DELTA] S5-A2: UNA PLATAFORMA PARA QUE EL ANCLA NO DEPENDA DE SI EL JUGADOR CAE.
    #
    # MEDIDO el 22-11 en la segunda corrida: el `tp` de vuelta a y=202 dejo al jugador en el aire y
    # cayo 64 bloques en 4 s (la caja bajo de sy 10 a 6 con 256 secciones sucias por salto) => la
    # revision midio OTRA caja y el cliente se fue antes de la foto. Con suelo, el ancla es la misma
    # en las tres visitas. La caja sigue siendo sy 10..13 (y 160..223): 5x5 no la cambia. (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set noon;' +
        'gamemode spectator;wait 20;' +
        'fill -2 199 -2 2 199 2 minecraft:smooth_stone;wait 10;' +
        'tp @s 0 200 0 0 0;wait 900;' +
        'tp @s 0 502 0 0 0;wait 400;' +
        'tp @s 0 200 0 0 0;wait 700')
    Write-Host '[captura] escena=visita (ir, salir 300 bloques arriba y volver: el cache en UNA sesion)'
}
elseif ($Escena -eq 'pilar') {
    # ================== EL PILAR DE LAVA: LA MASA QUE ATASCA (2026-11-22) ==================
    # Reporte del General jugando, con la foto del pilar: "me da muchísimo lag intentando cargarlo, y
    # eso que ya está en caché". Es una columna de 5x5x55 (1.375 bloques de lava = 1.375 emisores de
    # nivel 15), o sea el caso peor de ENTRADA de luz: secciones enteras llenas de emisores.
    #
    # PARA QUE SIRVE: (a) atribuir el lag -se corre con `organellium.lumina.enabled=false` en el otro
    # brazo y se comparan `[rebuild]` y `[perfil]`-, y (b) juzgar el ALCANCE del far tier con la
    # columna entera (el defecto que queda: a mas de ~32-48 bloques de un emisor no hay luz propia).
    #
    # EL AIRE VA EN LOSETAS DE 12: 41x12x41 = 20.172 bloques por fill (el tope es 32.768 y lo que
    # pasa se rechaza EN SILENCIO, landmine 178).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set noon;' +
        'gamemode spectator;wait 20;')
    for ($y = 196; $y -lt 262; $y += 12) {
        $y1 = [Math]::Min($y + 11, 261)
        $Cmds += "fill -20 $y -20 20 $y1 20 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -14 199 -14 14 199 14 minecraft:smooth_stone;wait 4;' +
        'fill -2 200 -2 2 254 2 minecraft:lava;wait 6;' +
        'tp @s 0 201 16 180 -25;wait 1500')
    Write-Host '[captura] escena=pilar (columna de lava 5x5x55: el caso peor de entrada de luz)'
}
elseif ($Escena -eq 'lava') {
    # ============ UNA MASA DE EMISORES: LA PISCINA DE LAVA (2026-11-22) ============
    # POR QUE EXISTE: reporte del General jugando -"en masas de luz como la lava se ven estos orbes
    # de bloom muy pedorros"-, con la foto de una piscina. Cada bloque de lava es un emisor de nivel
    # 15, asi que un halo POR BLOQUE con el radio en texeles (medio bloque) daba una cuspide por
    # bloque: una cuadricula de orbes. Esta escena es la MISMA foto (piscina 17x17, camara 15
    # bloques encima mirando abajo) para juzgar la forma: la meta no es "mas brillo", es UNA meseta
    # con el borde redondeado y sin cuspides dentro.
    #
    # Se juzga con A/B sobre el MISMO mundo (`-KeepSaves`) y bloom ON/OFF, o con dos radios
    # (`organellium.bloom.radioBloques`): el orbe no se ve en un delta global, se ve en la FORMA.
    # OJO CON EL VOLUMEN DE LOS `fill`: topa en 32.768 bloques y lo que pasa de ahi se RECHAZA EN
    # SILENCIO (landmine 178). La primera version de esta escena limpiaba 49x15x49 = 36.015 => el aire
    # NO se limpio y la foto salio con el terreno de delante tapando media piscina (medido). Ahora
    # 33x21x33 = 22.869 y la camara baja a 212 (13 bloques sobre el suelo): el vertical de FOV 70 ve
    # +-9 bloques y la piscina mide +-7,5. (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set midnight;' +
        'gamemode spectator;wait 20;' +
        'fill -16 196 -16 16 216 16 minecraft:air;wait 4;' +
        'fill -14 199 -14 14 199 14 minecraft:smooth_stone;wait 4;' +
        'fill -7 199 -7 7 199 7 minecraft:lava;wait 6;' +
        'tp @s 0 212 0 180 89;wait 1500')
    Write-Host '[captura] escena=lava (piscina 17x17 de lava: masa de emisores, sin orbes)'
}
elseif ($Escena -eq 'halos-tapado') {
    # ============== LA OCLUSION DEL BLOOM, CON UNA LOSA EN MEDIO (2026-11-22) ==============
    # La MISMA escena que `halos` (dos emisores debiles separados 28, cenital a medianoche) mas una
    # LOSA de 15x1x15 a y=205 sobre la antorcha de REDSTONE. La camara (0,230,0) ya NO ve esa
    # antorcha (el rayo pasa por x=-11,7 en y=205) y sigue viendo la de ALMA (x=+14, fuera de la
    # losa) => si la oclusion del bloom funciona, el halo de la redstone DESAPARECE y el del alma se
    # queda. Con la oclusion rota salen los dos y no hay ni un error en el log: por eso la escena
    # es un A/B (bloom ON contra bloom OFF sobre ESTE mundo) y se juzga el delta, no la foto sola.
    #
    # La losa va POR ENCIMA de la antorcha (y=205 contra y=200) y por debajo de la camara: no le
    # quita luz al suelo (el pozo del campo se queda igual), solo tapa la LINEA DE VISTA, que es
    # justo lo que el bloom tiene que respetar.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;time set midnight;' +
        'gamemode spectator;wait 20;')
    for ($z = -34; $z -le 34; $z += 20) {
        $z1 = [Math]::Min($z + 19, 34)
        $Cmds += "fill -34 194 $z 34 214 $z1 minecraft:air;wait 3;"
    }
    $Cmds += ('fill -30 199 -30 30 199 30 minecraft:smooth_stone;wait 6;' +
        'setblock -14 200 0 minecraft:redstone_torch;wait 3;' +
        'setblock 14 200 0 minecraft:soul_torch;wait 3;' +
        'fill -20 205 -7 -6 205 7 minecraft:smooth_stone;wait 6;' +
        'tp @s 0 230 0 180 90;wait 1500')
    Write-Host '[captura] escena=halos-tapado (losa sobre la redstone: el halo tiene que desaparecer)'
}
elseif ($Escena -eq 'reemplazo') {
    # =========== R0: QUE CUBRE EL CAMPO CUANDO VANILLA SE APAGA (2026-11-24) ===========
    #
    # Con `organellium.light.sinVanilla=true` (u_OrgField.w = 9) la pata de BLOQUE de vanilla vale
    # CERO en el pixel: un charco que se vea es NUESTRO. Es la medida que dimensiona el trabajo del
    # dueno unico (plan `docs/plans/luz-estado-unico.md` 8, paso 1 del orden).
    #
    # OJO AL MONTAJE (la primera version de esta escena estaba MAL y se tiro): mirando A LO LARGO de
    # una fila de antorchas, todos los charcos caen en el MISMO rayo de la camara y se pisan (un
    # charco de 15 bloques a 40 bloques son 290 px: tapa el de 60). Por eso:
    #   - CONTROL POSITIVO: cuatro antorchas a 8/40/80/120 en una fila a z=40, y UNA FOTO POR
    #     ANTORCHA con la camara 6 bloques al sur: el charco llena la ventana y no hay otra fuente.
    #   - CONTROL NEGATIVO: un pasillo largo hacia +X con UNA sola antorcha a 176. Con la camara en
    #     el origen la caja cubre las secciones -10..9 (bloques -160..159), asi que esa antorcha
    #     queda FUERA, y a 175 bloques su charco serian 66 px: si se enciende, la composicion no
    #     esta apagando vanilla. Nada mas en ese rayo (la fila de z=40 queda a 40 bloques del eje).
    #
    # A MEDIANOCHE: de dia el cielo tapa el hueco y la medida miente (8.3 del plan). La niebla se
    # corre a 0,95 con `-ExtraD "-Dorganellium.fog.inicio=0.95"` para que los 175 bloques no
    # caigan en la banda de niebla (0,70 x 256 = 179).
    #
    # El verificador mide la MEDIANA de una ventana de +-20 px sobre el punto proyectado (robusta a
    # las estrellas, que son pixeles sueltos). (o_-)
    # [DELTA] D0 (2026-11-24): el RELOJ ES UN PARAMETRO (`-Daytime`, 18000 por defecto = medianoche).
    # El par `d0-extrema`/`d0-vanilla` se mide a medianoche, pero la puerta "el dia no se toca" usa LA
    # MISMA escena con `-Daytime 6000`, que es la unica forma de comparar lo mismo. (o_-)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doMobSpawning false;' +
        "time set $Daytime;weather clear;gamemode spectator;wait 20;")
    # [DELTA] R0 (2026-11-24) **LA PLATAFORMA VA EN EL AIRE (y=298), NO DENTRO DE LA COLINA.**
    # MEDIDO: a y=198 el mundo genera una cueva con LAVA 4-6 bloques por debajo y el vertice ya trae
    # nivel de bloque 14,6 / 13,5 / 11,5 / 9,4 SIN ninguna antorcha: el suelo salia plano, la antorcha
    # no podia anadir nada (la lava ya saturaba el maximo) y el 'control sin emisores' no era un
    # control. A 100 bloques mas arriba no hay terreno debajo. (x_x)
    # Pasillo del control negativo: 299 x 8 x 11 = 17.512 bloques (el tope de /fill es 32.768 y lo
    # rechaza EN SILENCIO: landmine 178). La plataforma va en 298, la superficie es y=299 (AL AIRE: abajo hay lava).
    # [DELTA] R0 (2026-11-24) **EL JUGADOR VA AL SITIO ANTES DE LOS `fill`, NO DESPUES.**
    #
    # MEDIDO (r0t, mundo reusado con `-KeepSaves`): la foto de `control` seguia teniendo la antorcha
    # aunque ya habia `wait 20` tras el shot. La antorcha era la de la CORRIDA ANTERIOR: `fill`
    # sobre un chunk que no esta cargado FALLA EN SILENCIO (y `sendCommandFeedback false` lo
    # esconde), y el jugador seguia en el spawn, a 40 bloques de la escena. Con el mundo fresco no
    # se notaba porque no habia nada que borrar.
    # Regla: primero el `tp` (carga los chunks), despues se construye, despues se mide. (x_x)
    $Cmds += 'tp @s 8.5 299 46 180 8;wait 40;'
    $Cmds += 'fill -8 299 -5 190 306 5 minecraft:air;wait 2;'
    $Cmds += 'fill -8 298 -5 190 298 5 minecraft:smooth_stone;wait 3;'
    # La fila del control positivo: 139 x 8 x 11 = 12.232 bloques.
    $Cmds += 'fill -8 299 35 130 306 45 minecraft:air;wait 2;'
    $Cmds += 'fill -8 298 35 130 298 45 minecraft:smooth_stone;wait 3;'
    # LA FOTO DE CONTROL: la MISMA camara que `dentro8` con la plataforma VACIA (se toma ANTES de
    # poner las antorchas). Da el SUELO SIN LUZ de esta escena, asi que el charco se juzga por
    # COCIENTE y no por un umbral absoluto (landmine 16: sin control, una sonda compara cero con
    # cero). Coste: una foto. (o_-)
    # [DELTA] R0 (2026-11-24) **LA CAPTURA ES ASINCRONA: DESPUES DEL SHOT VA UN `wait`.**
    # MEDIDO (7 corridas): `organellium shot X;` vuelve en el acto y la foto se toma unos
    # frames despues, asi que el `setblock` que venia 1 tick mas tarde ENTRO EN LA FOTO DE
    # CONTROL. Resultado: control == dentro8 en TODAS las corridas y se persiguio un
    # 'ambiente plano' que era la antorcha de la foto siguiente (y antes de eso se culpo a
    # una lava del mundo que tampoco era). La foto de control es el unico cero del banco:
    # si entra el emisor, no hay control. (x_x)
    # [DELTA] R0 (2026-11-24) **EL CONTROL SE GANA, NO SE ESPERA.** Dos cosas a la vez, porque las dos
    # son ciertas y cada una sola no basta:
    #  (1) BORRADO EXPLICITO de las celdas de las 4 antorchas: con la cantera (`-KeepSaves`) el mundo
    #      trae las de la corrida anterior y no queremos depender de que el `fill` de aire las pille.
    #  (2) `wait 120` DESPUES del disparo: los ficheros se escriben ~2,5-3 s despues de la peticion
    #      (medido por sus fechas: control :14, dentro8 :17, fuera :27), asi que un `wait 20` (1 s)
    #      dejaba que el `setblock` siguiente entrara en la foto. 20 s de escena por 6 s de espera
    #      es barato comparado con siete corridas persiguiendo un fantasma. (x_x)
    foreach ($x in @(8, 40, 80, 120)) { $Cmds += ('setblock ' + $x + ' 299 40 minecraft:air;wait 1;') }
    $Cmds += 'setblock 176 299 0 minecraft:air;wait 1;'
    $Cmds += 'tp @s 8.5 299 46 180 8;wait 40;organellium shot control;wait 120;'
    # [DELTA] R0 (2026-11-24): el CONTROL NEGATIVO (antorcha a 176 bloques, fuera de la caja) tambien
    # necesita su chunk cargado: `setblock` en un chunk sin cargar falla EN SILENCIO y entonces la
    # foto `fuera` mide "no hay antorcha" creyendo que mide "la caja no llega". Primero al sitio. (x_x)
    # el tp tiene que caer DENTRO de la distancia de carga: a 0.5 el chunk de x=176 no existe y el
    # `setblock` fallaba en silencio (medido: la sonda de `fuera` daba 11,4 = sin antorcha)
    $Cmds += 'tp @s 170.5 299 0.5 -90 3;wait 40;'
    $Cmds += 'setblock 176 299 0 minecraft:torch;wait 20;'
    $Cmds += 'tp @s 0.5 299 0.5 -90 3;wait 20;'
    $dentro = @(8, 40, 80, 120)
    foreach ($x in $dentro) { $Cmds += ('setblock ' + $x + ' 299 40 minecraft:torch;wait 1;') }
    # La sonda lee el ATLAS (independiente del shader): a 3 bloques de cada antorcha.
    $sondas = @()
    foreach ($x in $dentro) {
        $Cmds += ('organellium lumina sonda ' + $x + ' 299 43 6;wait 20;')
        $sondas += [ordered]@{ x = $x; y = 299; z = 43; emisor = $x }
    }
    $Cmds += 'organellium lumina sonda 179 299 0 6;wait 20;'
    $sondas += [ordered]@{ x = 179; y = 299; z = 0; emisor = 176 }
    # EL CORTE DE LA SIMETRIA: la MISMA distancia a los dos lados de la antorcha de x=8 (z=36 y
    # z=44, la antorcha esta en z=40). Si el ATLAS ya viene asimetrico, el fallo es del HORNEADO; si
    # el atlas es simetrico y la foto no, es del MUESTREO del vertice. Dos comandos y se cierra. (o_-)
    $Cmds += 'organellium lumina sonda 8 299 36 6;wait 20;'
    $Cmds += 'organellium lumina sonda 8 299 44 6;wait 20;'
    $sondas += [ordered]@{ x = 8; y = 299; z = 36; emisor = 8 }
    $sondas += [ordered]@{ x = 8; y = 299; z = 44; emisor = 8 }
    # Las fotos: una por antorcha de dentro (6 bloques al sur, mirando al norte) y la de fuera.
    $vistas = @()
    $vistas += [ordered]@{ nombre = 'control'; x = 8.5; y = 299.0; z = 46.0; yaw = 180; pitch = 8 }
    foreach ($x in $dentro) {
        $vistas += [ordered]@{ nombre = ('dentro' + $x); x = ($x + 0.5); y = 299.0; z = 46.0;
            yaw = 180; pitch = 8 }
    }
    $vistas += [ordered]@{ nombre = 'fuera'; x = 0.5; y = 299.0; z = 0.5; yaw = -90; pitch = 3 }
    foreach ($v in $vistas) {
        # [DELTA] R0 (2026-11-24) **`control` NO SE FOTOGRAFIA EN EL BUCLE.** La lista `$vistas` lleva
        # la vista `control` (misma camara que `dentro8`) porque el analisis la necesita para
        # proyectar, pero si el bucle la dispara DESPUES de encender las antorchas, el fichero
        # `control.png` se SOBRESCRIBE con la antorcha dentro y el cero del banco desaparece.
        # MEDIDO en la linea de tiempo del log: `[Shot] control` a las 16:10:35 (el bueno) y otra vez
        # a las 16:10:55 (el del bucle) => `control == dentro8` hasta el ultimo decimal en las SIETE
        # corridas anteriores. El control se toma UNA vez, antes de encender nada. (x_x)
        if ($v.nombre -eq 'control') { continue }
        $Cmds += ('tp @s ' + $v.x + ' 299 ' + $v.z + ' ' + $v.yaw + ' ' + $v.pitch +
            ';wait 40;organellium shot ' + $v.nombre + ';wait 60;')   # el wait de la captura (3 s)
    }
    $medidas = @()
    # el SUELO SIN LUZ: misma camara y mismo punto que `dentro8`, sin la antorcha
    $medidas += [ordered]@{ vista = 'control'; x = 8.5; y = 299; z = 42.0; espera = 'control' }
    foreach ($x in $dentro) {
        $medidas += [ordered]@{ vista = ('dentro' + $x); x = ($x + 0.5); y = 299; z = 42.0;
            espera = 'charco' }
    }
    $medidas += [ordered]@{ vista = 'fuera'; x = 176.5; y = 299; z = 2.5; espera = 'oscuro' }

    $ticksEscena = 0
    foreach ($paso in $Cmds.Split(';')) {
        if ([string]::IsNullOrWhiteSpace($paso)) { continue }
        if ($paso.Trim() -match '^wait (\d+)$') { $ticksEscena += [int]$Matches[1] }
        else { $ticksEscena += 1 }
    }
    $segEscena = [Math]::Round($ticksEscena / 20.0, 1)
    Write-Host ('[captura] escena=reemplazo: ' + $ticksEscena + ' ticks = ' + $segEscena +
        ' s a 20 tps (sin contar la carga)')

    $listaEmisores = @()
    foreach ($x in $dentro) { $listaEmisores += [ordered]@{ x = $x; y = 299; z = 40 } }
    $listaEmisores += [ordered]@{ x = 176; y = 299; z = 0 }
    $layout = [ordered]@{
        fov = 70.0
        foto = 1920
        fila = 1080
        vistas = $vistas
        medidas = $medidas
        emisores = $listaEmisores
        sondas = $sondas
        ticks = $ticksEscena
    }
    $rutaJson = Join-Path $outdir 'escena.json'
    [System.IO.File]::WriteAllText($rutaJson, ($layout | ConvertTo-Json -Depth 8),
        (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ('[captura] layout -> ' + $rutaJson)
    Write-Host ('[captura] escena=reemplazo (4 antorchas dentro con una foto cada una, 1 fuera)')
}
elseif ($Escena -eq 'noche') {
    # Meseta de 25x25 a medianoche. Cuatro antorchas (union de charcos), alma azul y linterna blanca,
    # agua y hierba (tintes), un muro para la penumbra y dos bichos (sombra de entidad y N.L).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode creative;wait 20;' +
        'fill -16 196 -16 16 207 16 minecraft:air;wait 6;' +
        'fill -12 199 -12 12 199 12 minecraft:smooth_stone;wait 5;' +
        'fill -3 199 8 3 199 10 minecraft:water;wait 3;' +
        'fill -8 199 8 -4 199 10 minecraft:grass_block;wait 3;' +
        'fill -6 200 0 -4 203 0 minecraft:smooth_stone;wait 3;' +
        'setblock -5 200 -5 minecraft:torch;wait 2;' +
        'setblock 5 200 -5 minecraft:torch;wait 2;' +
        'setblock -5 200 5 minecraft:torch;wait 2;' +
        'setblock 5 200 5 minecraft:torch;wait 2;' +
        'setblock 0 200 -8 minecraft:soul_torch;wait 2;' +
        'setblock 0 200 8 minecraft:sea_lantern;wait 2;' +
        # LOS BICHOS, CERCA de una antorcha: el que se juzga es la SOMBRA que proyectan y el N.L de su
        # cara iluminada. Lejos de toda fuente salen negros y no dicen nada.
        'summon minecraft:sheep 2.5 200 -4.5 {NoAI:1b,Silent:1b};wait 3;' +
        'summon minecraft:zombie -2.5 200 -3.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b};wait 3;' +
        'gamemode spectator;wait 5;' +
        'tp @s 0 203 -9 0 13;wait 140')
    Write-Host '[captura] escena=noche (meseta 25x25 a medianoche: entidades, tintes, horizonte)'
}
elseif ($Escena -eq 'cueva') {
    # ================== G17: LA CUEVA SELLADA ==================
    # UNA CAMARA DE ROCA enterrada 38 bloques BAJO UNA COSTRA DE CESPED, con LAVA dentro y SIN
    # ninguna abertura. Tres fotos en UNA sesion (mismo mundo, mismo horneado):
    #   cueva-tunel     dentro: el tunel tiene que estar iluminado y calido, no muerto
    #   cueva-sup-con   en la superficie, mirando la costra: la lava de abajo NO puede pintarla
    #   cueva-sup-sin   la misma camara con la lava RETIRADA: la costra no puede haber cambiado
    # La tercera foto es el CONTROL del efecto: sin ella, "la superficie no cambia" puede ser que no
    # cambie nada en toda la escena (landmine 16: una sonda sin gate compara cero con cero).
    #
    # LA PROFUNDIDAD NO ES LIBRE: la caja del campo son 4 secciones en Y (64 bloques) CENTRADAS en la
    # seccion de la camara => desde la superficie (y=203) el fondo de la caja es y=160. La lava va a
    # y=165: dentro. Con la lava a 40+ bloques por debajo de eso, la caja no la veria y la puerta no
    # mediria nada.
    # [DELTA] T12 (2026-11-19): el barrido de aire en LOSETAS por Y. El de antes
    # (`fill -20 150 -20 20 214 20 air` = 109.265 bloques) pasaba del tope de /fill (32.768) y se
    # rechazaba en silencio: la camara de la cueva se construia DENTRO del terreno de la corrida
    # anterior. 41 x 10 x 41 = 16.810 por loseta. (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;')
    for ($y = 150; $y -le 214; $y += 10) {
        $y1 = [Math]::Min($y + 9, 214)
        $Cmds += "fill -20 $y -20 20 $y1 20 minecraft:air;wait 2;"
    }
    $Cmds += ('fill -12 200 -12 12 202 12 minecraft:smooth_stone;wait 5;' +
        'fill -12 203 -12 12 203 12 minecraft:grass_block;wait 5;' +
        'fill -6 164 -6 6 170 6 minecraft:smooth_stone;wait 5;' +
        'fill -4 165 -4 4 169 4 minecraft:air;wait 4;' +
        'fill -3 165 -3 3 165 3 minecraft:lava;wait 4;' +
        'tp @s 0 166.6 -4 0 0;wait 160;organellium shot cueva-tunel;' +
        'tp @s 0 206 -10 0 62;wait 180;organellium shot cueva-sup-con;' +
        'fill -3 165 -3 3 165 3 minecraft:air;wait 180;organellium shot cueva-sup-sin;' +
        'tp @s 0 206 -10 0 62;wait 20')
    Write-Host '[captura] escena=cueva (camara de roca sellada 38 bloques bajo cesped, lava dentro: G17 3 fotos)'
}
elseif ($Escena -eq 'material') {
    # ================== G7b: EL MATERIAL NO COLOREA ==================
    # DOS MITADES IDENTICAS de una sala, separadas por el eje x: PIEDRA a la izquierda, HIERBA a la
    # derecha, y UNA ANTORCHA en cada mitad puesta en espejo. La luz que cae en una mitad tiene que ser
    # la MISMA que en la otra: si el material coloreara el indirecto, el charco de la hierba saldria
    # verde o mas oscuro y la puerta lo ve.
    #
    # LA CAMARA VA DENTRO de la sala (y=204) mirando el suelo: a y=207 quedaba ENCIMA del techo
    # (y=206) y la foto era una cara de bloque a un bloque de distancia. MEDIDO el 19-11: un campo
    # rojo uniforme, sin dos mitades que comparar.
    #
    # SE MIDE CON EL INSTRUMENTO `niveldebug` (w=4), no con la foto compuesta: la hierba y la piedra
    # tienen TEXTURAS distintas y en la foto normal la diferencia de albedo tapa la de la luz. El
    # instrumento pinta el valor CRUDO del campo => las dos mitades tienen que dar el MISMO numero.
    # (Correr con -ExtraCfg "organellium.light.field.niveldebug=true".)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamemode spectator;wait 20;' +
        'fill -16 194 -16 16 208 16 minecraft:air;wait 8;' +
        'fill -7 199 -7 -1 199 7 minecraft:smooth_stone;wait 4;' +
        'fill 1 199 -7 7 199 7 minecraft:grass_block;wait 4;' +
        'fill -7 200 -7 7 205 7 minecraft:air;wait 4;' +
        'fill -7 206 -7 7 206 7 minecraft:smooth_stone;wait 4;' +
        'fill -8 199 -7 -8 205 7 minecraft:smooth_stone;wait 3;' +
        'fill 8 199 -7 8 205 7 minecraft:smooth_stone;wait 3;' +
        'fill -7 199 -8 7 205 -8 minecraft:smooth_stone;wait 3;' +
        'fill -7 199 8 7 205 8 minecraft:smooth_stone;wait 3;' +
        'setblock -4 200 0 minecraft:torch;wait 2;' +
        'setblock 4 200 0 minecraft:torch;wait 2;' +
        'tp @s 0 204 0 0 90;wait 160')
    Write-Host '[captura] escena=material (sala simetrica piedra|hierba, antorchas en espejo: G7b con niveldebug)'
}
elseif ($Escena -eq 'gate128') {
    # ============ EL GATE DE LANZAMIENTO: LA CALIDAD A 128 BLOQUES (2026-11-23) ============
    # QUE MIDE: si el volumen de ALTA calidad (el near tier) CUBRE +-128 bloques en X, Y y Z. Ese
    # volumen es el unico que aporta oclusion de bloque, color de la fuente, sombra y bloom; fuera de
    # el manda el far tier (celdas de 8) o el lightmap de vanilla. Es la META de lanzamiento
    # (`docs/plans/lanzamiento-lumina.md`).
    #
    # POR QUE HAY QUE MEDIRLO: la caja se ancla a la SECCION del jugador (`anchoredOrigin` /
    # `stickyAnchored`) y su borde tiene un FADE de 8 bloques, asi que el radio de calidad NO es un
    # numero fijo: depende del alineamiento. Aqui se mide.
    #
    # EL INSTRUMENTO (w=4, `organellium.light.field.niveldebug=true`):
    #   R = alfa del campo = cobertura * fade   -> 1 = manda el near tier (calidad completa)
    #   G = luma del rgb del campo
    #   B = nivel de bloque de VANILLA / 15
    # R=1 => calidad completa; R=0 con B>0 => SOLO vanilla (sin sombra/color/bloom). OJO: el alfa YA
    # lleva el fade de 8 bloques, asi que R=1 exige estar 8 bloques DENTRO del borde de la caja.
    #
    # DOS ESCENAS, DOS CORRIDAS (el tope del arnes son ~211 s de reloj y el horneado se come ~90):
    #   gate128  => h   : camara (0,265,0) mirando +X, faroles en el suelo a 96..152 => el RADIO en X
    #   gate128v => dn  : camara (0,184,-60) ABAJO, farol a -128 (la caja Y baja a -136 => DENTRO)
    #              up  : misma camara ARRIBA, farol a +128 (la caja Y sube a +119 => FUERA)
    #
    # TRES TRAMPAS QUE SE PAGARON MIDIENDO ESTA ESCENA (23-11):
    #  1) VACIAR HASTA ARRIBA. Con aire solo a 197..233 el `fill` cavo un TUNEL dentro de una montana
    #     y desde la camara a y=265 no se veia el suelo. Ahora se barre 197..319 (hasta el techo del
    #     mundo): nada puede tapar la linea de vista.
    #  2) EL TECHO NO PUEDE PASAR DE y=319 (limite del mundo en 1.21). Con el farol de `up` a y=327
    #     el `setblock` se RECHAZO EN SILENCIO y la foto salio con la LUNA en el cenit.
    #  3) EL HORNEADO TERMINA TARDE: el log dio `tilesValidos=2240/4096` en la foto y `4096/4096`
    #     nueve segundos DESPUES. Un `wait` corto mide un campo a medio hornear (los charcos salen
    #     AZULES = solo vanilla) y se lee como si la caja no llegara. De ahi `wait 1900` (95 s).
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'time set 23000;weather clear;gamemode spectator;wait 20;')
    # SUELO, no pared: el campo se muestrea en el BLOQUE DE DETRAS de la cara, y en una pared de
    # piedra ese bloque es SOLIDO (la cobertura sale 0, medido). En un suelo el bloque de la cara
    # superior es el propio farol o el aire de encima: cobertura 1. (x_x)
    #
    # OJO CON LA FOV: la de estas capturas es **105** (vertical), no 70. Con 70 la proyeccion cae en
    # otro pixel y se lee la luna, el cielo o el charco de al lado. Medido: tres corridas leyendo el
    # pixel equivocado.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'time set 23000;weather clear;gamemode spectator;wait 20;' +
        # [DELTA] S5-L128 (medido): los `fill` de una escena corren en los primeros ticks y si el chunk
        # no esta cargado NO HACEN NADA, EN SILENCIO. Con el aire hasta x=164 el primer intento con
        # BOX=20 dejo el mundo INTACTO (`emisores=1`, la foto salio la montana). Se va al fondo y se
        # vuelve: los chunks de la punta quedan cargados antes de construir. (x_x)
        'tp @s 160 265 0 -90 40;wait 120;tp @s 0 265 0 -90 40;wait 120;')
    # Aire hasta el techo del mundo (197..319) en el corredor: nada puede tapar la vista.
    for ($z = -12; $z -le 12; $z += 1) {
        $Cmds += "fill -8 197 $z 164 319 $z minecraft:air;wait 2;"
    }
    $Cmds += 'fill 80 199 -12 164 199 12 minecraft:smooth_stone;wait 4;'
    foreach ($x in @(96, 112, 120, 124, 128, 136, 144, 152)) {
        $Cmds += "setblock $x 199 0 minecraft:sea_lantern;wait 1;"
    }
    $Cmds += ('tp @s 0 265 0 -90 40;wait 250;organellium shot h;wait 120')
    Write-Host '[captura] escena=gate128 (faroles 96..152 en un SUELO: el radio del near tier en X)'
}
elseif ($Escena -eq 'gate128v') {
    # ============ EL GATE DE LANZAMIENTO, EJE VERTICAL (2026-11-23) ============
    # Ver el comentario de `gate128`. Aqui solo cambia el eje: una columna despejada en z=-60 con
    # suelo a y=55 (farol a -128 de la camara a y=184) y techo a y=313 (farol a +128).
    # El farol de arriba queda FUERA de la caja por construccion (la caja sube a 127-local), y el de
    # abajo DENTRO (baja a -128-local): la foto dice si eso se ve en la luz.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'time set 23000;weather clear;gamemode spectator;wait 20;')
    for ($z = -76; $z -le -44; $z += 1) {
        $Cmds += "fill -16 56 $z 16 312 $z minecraft:air;wait 2;"
    }
    $Cmds += ('fill -16 55 -76 16 55 -44 minecraft:smooth_stone;wait 3;' +
        'setblock 0 56 -60 minecraft:sea_lantern;wait 1;' +
        'fill -16 313 -76 16 313 -44 minecraft:smooth_stone;wait 3;' +
        'setblock 0 312 -60 minecraft:sea_lantern;wait 2;')
    $Cmds += ('tp @s 0 184 -60 0 90;wait 250;organellium shot dn;wait 100;' +
        'tp @s 0 184 -60 0 -90;wait 150;organellium shot up;wait 120')
    Write-Host '[captura] escena=gate128v (faroles a -128 y +128 de la camara: el borde vertical medido)'
}
elseif ($Escena -eq 'estres') {
    # ============== ESTRES: 32 LUCES DE COLOR, PILARES Y ACTUALIZACIONES (2026-11-24) ==============
    #
    # QUE MIDE, en UNA corrida de ~38 s de escena (el presupuesto se SUMA y se publica al final):
    #   1. COLOR: 32 emisores de 10 bloques distintos (antorcha, antorcha de alma, glowstone, linterna
    #      marina, los tres froglight, amatista de NIVEL 5, obsidiana llorosa y `end_rod` BLANCO como
    #      CONTROL). La familia de cada uno se comprueba en el CAMPO, leyendo el texel crudo
    #      (`v=0xBBGGRR` de la sonda): no depende de la foto ni del albedo.
    #   2. SOMBRA: 22 pilares deterministicos entre las luces para el OJO, mas un banco dedicado
    #      (luz -> pilar -> punto) donde la sombra se MIDE: se pone el pilar y el punto se oscurece,
    #      se quita y vuelve.
    #   3. ACTUALIZACION: romper una antorcha (el charco se apaga), volver a ponerla, CAMBIAR EL
    #      BLOQUE en el mismo sitio SIN moverlo (verde -> rosa, mismo nivel 15: si el tile no se
    #      rehornea el color se queda verde) y tapar/destapar la luz del banco de sombra.
    #   4. RENDIMIENTO (DATO, no gate): `organellium.perfil` en tres ventanas (quieto, moviendo la
    #      caja en pasos de 8 bloques ida y vuelta, y durante las actualizaciones). La linea PEOR del
    #      perfil da el reparto por PIEZA: si al moverse sube `campo`, el lag es del horneado; si
    #      sube `resto`, es el mesher (track del render, ajeno).
    #   5. CUATRO VISTAS: el jugador en el aire en el centro del anillo, 90 grados entre foto y foto.
    #      El ojo juzga color y sombras; cada giro es ademas el caso D2 (el cono trasero difiere).
    #
    # LO QUE NO ES: no hay lava ni fuego (FLUYEN: escena no reproducible, landmine 109) y los pilares
    # salen de una semilla FIJA (un "aleatorio" que cambia de corrida no se puede repetir ni juzgar).
    #
    # TODAS las coordenadas del montaje se escriben en `escena.json` junto a las fotos: el verificador
    # (`scripts/estres_check.py`) lee ESE archivo, no una copia a mano que se desincroniza. (x_x)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doFireTick false;gamerule doMobSpawning false;' +
        'time set midnight;weather clear;gamemode spectator;wait 20;')

    # --- la plataforma. `/fill` topa en 32.768 bloques y lo RECHAZA EN SILENCIO (landmine 178): el
    # --- lado es 177 (31.329 bloques por capa), una capa por fill. 177 y no 145 porque el anillo de
    # --- 66 necesita su charco (15) hasta 81 y el borde no puede cortar el agua del pozo. (o_-)
    $lado = 88
    for ($y = 190; $y -le 199; $y++) {
        $Cmds += "fill -$lado $y -$lado $lado $y $lado minecraft:stone;wait 1;"
    }
    $Cmds += "fill -$lado 200 -$lado $lado 200 $lado minecraft:smooth_stone;wait 3;"

    # --- LA PALETA: 10 bloques, 5 niveles. `b` es el id, `n` el nivel de luz, `f` la familia de color
    # --- esperada (la del promedio de la textura, que es lo que usa `EmitterColor.of`). (o_-)
    $paleta = @(
        @{ b = 'minecraft:torch';                 n = 14; f = 'calido'  },
        @{ b = 'minecraft:soul_torch';            n = 10; f = 'frio'    },
        @{ b = 'minecraft:glowstone';             n = 15; f = 'calido'  },
        @{ b = 'minecraft:sea_lantern';           n = 15; f = 'frio'    },
        @{ b = 'minecraft:verdant_froglight';     n = 15; f = 'verde'   },
        @{ b = 'minecraft:ochre_froglight';       n = 15; f = 'calido'  },
        @{ b = 'minecraft:pearlescent_froglight'; n = 15; f = 'rosa'    },
        @{ b = 'minecraft:amethyst_cluster';      n = 5;  f = 'violeta' },
        @{ b = 'minecraft:crying_obsidian';       n = 10; f = 'violeta' },
        @{ b = 'minecraft:end_rod';               n = 14; f = 'blanco'  }
    )
    # --- TRES ANILLOS de 8, 12 y 12: entre anillo y anillo hay 18 y 18 bloques, asi que los charcos
    # --- (15) se tocan justo en la mitad y el conjunto parece continuo visto desde el centro, pero
    # --- cada emisor sigue teniendo su pozo propio. (o_-)
    $anillos = @(
        @{ r = 30; n = 8;  desfase = 0; angulo0 = 0 },
        @{ r = 48; n = 12; desfase = 3; angulo0 = 15 },
        @{ r = 66; n = 12; desfase = 6; angulo0 = 0 }
    )
    $emisores = @()
    $elevados = @{}
    foreach ($k in @(0, 3, 6, 9)) { $elevados["1:$k"] = $true }   # 4 del anillo 2 van en un pilar
    for ($ai = 0; $ai -lt $anillos.Count; $ai++) {
        $an = $anillos[$ai]
        for ($k = 0; $k -lt $an.n; $k++) {
            $grados = $an.angulo0 + 360.0 * $k / $an.n
            $rad = $grados * [Math]::PI / 180.0
            $ex = [int][Math]::Round($an.r * [Math]::Sin($rad))
            $ez = [int][Math]::Round($an.r * [Math]::Cos($rad))
            $pa = $paleta[($k + $an.desfase) % $paleta.Count]
            $enPilar = ($ai -eq 1 -and $elevados.ContainsKey("$ai`:$k"))
            $emisores += @{
                x = $ex; y = $(if ($enPilar) { 206 } else { 201 }); z = $ez
                bloque = $pa.b; nivel = $pa.n; familia = $pa.f; elevado = $enPilar
            }
        }
    }

    # --- EL BANCO DE SOMBRA: una luz aislada (nada mas la alcanza: el anillo 1 esta a 17,7) y un
    # --- punto a 6 bloques. El pilar NO se pone ahora: se pone y se quita en la fase de actualizacion,
    # --- asi el MISMO punto sirve de antes/despues sin depender de otra luz. (o_-)
    $banco = @{ lx = 5; ly = 201; lz = 13; px = 8; pz = 13; sx = 11; sz = 13 }
    $emisores += @{
        x = $banco.lx; y = $banco.ly; z = $banco.lz
        bloque = 'minecraft:glowstone'; nivel = 15; familia = 'calido'; elevado = $false
    }

    # --- LOS PILARES: 22, semilla fija, 1x1 y de 3 a 7 de alto. Se RECHAZA el sitio si tapa un
    # --- emisor, el punto de sombra o el propio jugador (los primeros 8 bloques). (o_-)
    $pilares = @()
    $semilla = [long]12345
    $intentos = 0
    $puntosClave = @($emisores | ForEach-Object { @{ x = $_.x; z = $_.z } })
    $puntosClave += @{ x = $banco.sx; z = $banco.sz }
    while ($pilares.Count -lt 22 -and $intentos -lt 6000) {
        $intentos++
        $semilla = ($semilla * 1103515245 + 12345) % 2147483648
        $px = [int]($semilla % 161) - 80
        $semilla = ($semilla * 1103515245 + 12345) % 2147483648
        $pz = [int]($semilla % 161) - 80
        $semilla = ($semilla * 1103515245 + 12345) % 2147483648
        $alto = 3 + [int]($semilla % 5)
        if ([Math]::Sqrt($px * $px + $pz * $pz) -lt 9) { continue }
        $choque = $false
        foreach ($p in $puntosClave) {
            if ([Math]::Sqrt([double](($px - $p.x) * ($px - $p.x) + ($pz - $p.z) * ($pz - $p.z))) -lt 3.5) {
                $choque = $true; break
            }
        }
        if ($choque) { continue }
        foreach ($q in $pilares) {
            if ([Math]::Abs($q.x0 - $px) -lt 3 -and [Math]::Abs($q.z0 - $pz) -lt 3) { $choque = $true; break }
        }
        if ($choque) { continue }
        $pilares += @{ x0 = $px; y0 = 201; z0 = $pz; x1 = $px; y1 = 200 + $alto; z1 = $pz }
    }

    # --- MONTAJE: pilares, columnas de los 4 elevados, y los 32 emisores. (o_-)
    foreach ($p in $pilares) {
        $Cmds += "fill $($p.x0) $($p.y0) $($p.z0) $($p.x1) $($p.y1) $($p.z1) minecraft:stone_bricks;wait 1;"
    }
    foreach ($e in $emisores) {
        if ($e.elevado) {
            $Cmds += "fill $($e.x) 201 $($e.z) $($e.x) 205 $($e.z) minecraft:stone_bricks;wait 1;"
        }
        $Cmds += "setblock $($e.x) $($e.y) $($e.z) $($e.bloque);wait 1;"
    }
    # la camara, 9 bloques sobre el suelo de la plataforma (y=201) y 25 grados hacia abajo: el borde
    # inferior del encuadre cae a 5,2 bloques, asi que el suelo y los pilares se ven de cerca.
    # [DELTA] S5-V37: el barrido de la grilla va a 64 slots/frame por -ExtraD (4 por defecto = 66 s de
    # espera SOLO para que el registro de emisores llegue a las 8.000 secciones). (o_-)
    $Cmds += 'tp @s 0.5 210 0.5 0 25;wait 260;'

    # --- LAS SONDAS. La cadencia va como 4o argumento (S5-V37): 3 lecturas en 18 frames en vez de 60.
    # --- Cada punto se vuelve a leer DESPUES de cada cambio, asi el verificador compara la serie. (o_-)
    $punto = {
        param($ex, $ez)
        $d = [Math]::Sqrt([double]($ex * $ex + $ez * $ez))
        if ($d -lt 0.01) { return @{ x = $ex; z = $ez + 3 } }
        $f = ($d - 3.0) / $d
        return @{ x = [int][Math]::Round($ex * $f); z = [int][Math]::Round($ez * $f) }
    }
    function BuscarEmisor($bloque) {
        foreach ($e in $emisores) {
            if ($e.bloque -eq $bloque -and -not $e.elevado) { return $e }
        }
        return $null
    }
    $eTorch = BuscarEmisor 'minecraft:torch'
    $eVerdant = BuscarEmisor 'minecraft:verdant_froglight'
    $ePearl = BuscarEmisor 'minecraft:pearlescent_froglight'
    $eAme = BuscarEmisor 'minecraft:amethyst_cluster'
    $eGlow = BuscarEmisor 'minecraft:glowstone'
    $pA = & $punto $eTorch.x $eTorch.z
    $pC = & $punto $eVerdant.x $eVerdant.z
    $pD = & $punto $ePearl.x $ePearl.z
    $sondas = @(
        @{ nombre = 'A'; x = $pA.x; y = 201; z = $pA.z; espera = @('calido', 'apagada', 'calido');
            nota = 'charco de la antorcha: se apaga al romperla y vuelve al reponerla (M1)' },
        @{ nombre = 'C'; x = $pC.x; y = 201; z = $pC.z; espera = @('verde', 'no-verde');
            nota = 'charco del froglight verde: mismo nivel 15, cambio de bloque en el sitio (M2). La segunda lectura NO puede seguir siendo verde' },
        @{ nombre = 'D'; x = $pD.x; y = 201; z = $pD.z; espera = @('blanco');
            nota = 'charco del pearlescent: a croma 0,8 (el default) su rosa llega casi neutro; se espera PALIDO, no rosa, y lo que se vigila es que no sea el verde ni el cian de otro' },
        @{ nombre = 'E'; x = $eAme.x; y = 201; z = $eAme.z; espera = @('encendida'); sobreEmisor = $true;
            nivelEsperado = 5; nota = 'el BLOQUE de la amatista (nivel 5): el emisor debil tambien entra' },
        @{ nombre = 'N'; x = $eGlow.x; y = 201; z = $eGlow.z; espera = @('encendida'); sobreEmisor = $true;
            nivelEsperado = 15; nota = 'el BLOQUE del glowstone (nivel 15)' },
        @{ nombre = 'F'; x = $eTorch.x; y = 201; z = $eTorch.z; espera = @('encendida'); sobreEmisor = $true;
            nivelEsperado = 14; nota = 'el BLOQUE de la antorcha: valida la proyeccion de la vista sur' },
        @{ nombre = 'G'; x = $eVerdant.x; y = 201; z = $eVerdant.z; espera = @('encendida'); sobreEmisor = $true;
            nivelEsperado = 15; nota = 'el BLOQUE del froglight verde: valida la vista norte' },
        @{ nombre = 'S'; x = $banco.sx; y = 201; z = $banco.sz; espera = @('encendida', 'apagada', 'encendida');
            nota = 'el banco de sombra: luz, se le pone el pilar delante, se le quita (M3)' }
    )
    $Cmds += 'wait 60;'                                    # ventana QUIETA del perfil
    foreach ($s in $sondas) {
        $Cmds += ('organellium lumina sonda ' + $s.x + ' 201 ' + $s.z + ' 6;wait 20;')
    }
    # --- LAS CUATRO VISTAS (90 grados entre foto y foto). (o_-)
    $vistas = @(
        @{ nombre = 'sur';   yaw = 0 },
        @{ nombre = 'oeste'; yaw = 90 },
        @{ nombre = 'norte'; yaw = 180 },
        @{ nombre = 'este';  yaw = 270 }
    )
    foreach ($v in $vistas) {
        $Cmds += ('tp @s 0.5 210 0.5 ' + $v.yaw + ' 25;wait 30;organellium shot ' + $v.nombre + ';')
    }
    # --- VENTANA DE MOVIMIENTO: 4 pasos de 8 bloques (la caja se mueve 2 secciones) y vuelta. Es el
    # --- caso del reporte "lag al moverme", con el reparto por pieza del perfil. (o_-)
    $Cmds += 'wait 20;'
    # (se mueve la POSICION, no el yaw: `tp <x> <y> <z> <yaw> <pitch>`) (x_x)
    foreach ($dx in @(8, 16, 24, 32, 24, 16, 8, 0)) {
        $Cmds += ('tp @s ' + $dx + '.5 210 0.5 0 25;wait 6;')
    }
    $Cmds += 'tp @s 0.5 210 0.5 0 25;wait 30;'
    # --- LAS ACTUALIZACIONES (M1, M2, M3). (o_-)
    $Cmds += ('setblock ' + $eTorch.x + ' 201 ' + $eTorch.z + ' minecraft:air;wait 20;' +
        'organellium lumina sonda ' + $pA.x + ' 201 ' + $pA.z + ' 6;wait 20;' +
        'setblock ' + $eTorch.x + ' 201 ' + $eTorch.z + ' minecraft:torch;wait 20;' +
        'organellium lumina sonda ' + $pA.x + ' 201 ' + $pA.z + ' 6;wait 20;')
    $Cmds += ('setblock ' + $eVerdant.x + ' 201 ' + $eVerdant.z + ' minecraft:pearlescent_froglight;wait 20;' +
        'organellium lumina sonda ' + $pC.x + ' 201 ' + $pC.z + ' 6;wait 20;')
    $Cmds += ('fill ' + $banco.px + ' 201 ' + $banco.pz + ' ' + $banco.px + ' 206 ' + $banco.pz +
        ' minecraft:stone_bricks;wait 20;' +
        'organellium lumina sonda ' + $banco.sx + ' 201 ' + $banco.sz + ' 6;wait 20;' +
        'fill ' + $banco.px + ' 201 ' + $banco.pz + ' ' + $banco.px + ' 206 ' + $banco.pz + ' minecraft:air;wait 20;' +
        'organellium lumina sonda ' + $banco.sx + ' 201 ' + $banco.sz + ' 6;wait 20;')

    # --- EL PRESUPUESTO, sumado de los `wait` que de verdad se van a enviar. (x_x)
    # OJO: el arnes manda UN COMANDO POR TICK y `wait N` son N ticks SIN mandar nada (20 tps, no
    # 30 fps: `BenchmarkAutoPilot`, estado 2). Asi que el presupuesto es comandos + waits. (x_x)
    $ticksEscena = 0
    foreach ($paso in $Cmds.Split(';')) {
        if ([string]::IsNullOrWhiteSpace($paso)) { continue }
        if ($paso.Trim() -match '^wait (\d+)$') { $ticksEscena += [int]$Matches[1] }
        else { $ticksEscena += 1 }
    }
    $segEscena = [Math]::Round($ticksEscena / 20.0, 1)
    if ($ticksEscena -gt 1200) {
        Write-Host ('[captura] OJO: la escena son ' + $ticksEscena + ' ticks = ' + $segEscena +
            ' s a 20 tps, POR ENCIMA del tope de 60 s') -ForegroundColor Red
    } else {
        Write-Host ('[captura] escena=estres: ' + $ticksEscena + ' ticks = ' + $segEscena +
            ' s a 20 tps (sin contar la carga)')
    }

    # --- EL LAYOUT, para el verificador: nada de coordenadas duplicadas a mano. (o_-)
    $layout = [ordered]@{
        camara = [ordered]@{ x = 0.5; y = 210.0; z = 0.5; pitch = 25.0; fov = 70.0; lado = $lado;
            foto = 1920; fila = 1080 }
        vistas = $vistas
        emisores = $emisores
        pilares = $pilares
        banco = $banco
        sondas = $sondas
        ticks = $ticksEscena
    }
    $rutaJson = Join-Path $outdir 'escena.json'
    [System.IO.File]::WriteAllText($rutaJson, ($layout | ConvertTo-Json -Depth 8),
        (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ('[captura] layout -> ' + $rutaJson)
    Write-Host ('[captura] escena=estres (32 emisores, 22 pilares, 4 vistas, sonda de sombra; ' +
        $emisores.Count + ' luces)')
}
elseif ($Escena -eq 'mob') {
    # ============ R3b: LA ENTIDAD OBEDECE LA MISMA LEY QUE EL SUELO (2026-11-24) ============
    #
    # QUE MIDE (gate 7 del plan `docs/plans/luz-estado-unico.md`): un mob junto a una antorcha tiene
    # que apagarse con el preset de oscuridad IGUAL que el suelo que pisa. Antes de R3b los 11 shaders
    # de entidad no llevaban el bloque de D0, asi que con `extrema` el SUELO se hundia y el mob se
    # quedaba con la luz de siempre: el desacuerdo que `Oscuridad.java` declaraba.
    #
    # EL MONTAJE ES UNA SALA SELLADA EN EL AIRE (piso y=298, techo y=303): el CIELO dentro vale 0 y la
    # UNICA fuente es la antorcha. Sin eso `noche` y `cuevas` se mezclan con el cielo y el cociente se
    # diluye. El suelo va en el aire (no en la colina: landmine 242) y la columna 290..310 se limpia
    # para que no quede la plataforma de otra escena delante de la camara.
    #
    # LA MEDIDA ES UN COCIENTE ENTRE DOS CORRIDAS (preset `vanilla` contra `extrema`, mundo fresco en
    # cada brazo, misma camara, mismo sha): k = luma_extrema / luma_vanilla. El albedo de cada
    # superficie se CANCELA en el cociente, asi que lo que queda es la LEY. Se mide el cuerpo del mob
    # (oveja blanca, `NoAI` para que no se mueva) y un trozo de suelo a la MISMA distancia de la
    # antorcha; las dos `sonda` del layout lo comprueban en el log (nivel del atlas, no del shader).
    # La antorcha va a la derecha del encuadre: su humo sube lejos de la columna del mob (landmine 243).
    # (o_-)
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doMobSpawning false;' +
        "time set $Daytime;weather clear;gamemode spectator;wait 20;")
    # [DELTA] R3b (2026-11-24) **PRIMERO EL `tp`, DESPUES LOS `fill`**: un `fill` sobre un chunk sin
    # cargar falla EN SILENCIO (landmine 178/241). La camara entra a la sala antes de construirla.
    $Cmds += 'tp @s 0.5 299 6.5 180 20;wait 40;'
    $Cmds += 'fill -7 290 -7 7 310 7 minecraft:air;wait 3;'
    $Cmds += 'fill -7 298 -7 7 298 7 minecraft:smooth_stone;wait 3;'
    $Cmds += 'fill -7 299 -7 7 302 -7 minecraft:smooth_stone;wait 2;'
    $Cmds += 'fill -7 299 7 7 302 7 minecraft:smooth_stone;wait 2;'
    $Cmds += 'fill -7 299 -7 -7 302 7 minecraft:smooth_stone;wait 2;'
    $Cmds += 'fill 7 299 -7 7 302 7 minecraft:smooth_stone;wait 2;'
    $Cmds += 'fill -7 303 -7 7 303 7 minecraft:smooth_stone;wait 3;'
    $Cmds += 'setblock 3 299 2 minecraft:torch;wait 10;'
    # La oveja: blanca, quieta y sin sonido. Se mata la de una corrida anterior (mundo reusado): sin
    # esto la sala podria tener DOS ovejas y la ventana de medida caeria en la de detras. (x_x)
    $Cmds += 'kill @e[type=minecraft:sheep];wait 2;'
    $Cmds += 'summon minecraft:sheep 1.5 299 0.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b,Color:0b};wait 10;'
    # Las dos sondas: el bloque del mob y el del suelo que se mide. Si los dos niveles no coinciden,
    # el cociente esta comparando dos puntos con distinta luz y la puerta lo tiene que decir.
    $Cmds += 'organellium lumina sonda 1 299 0 6;wait 20;'
    $Cmds += 'organellium lumina sonda 0 299 3 6;wait 20;'
    # [DELTA] R3b (2026-11-24) **EL CONTROL DURO: un punto del suelo en la ZONA OSCURA.**
    # MEDIDO en la primera corrida de la puerta: junto a la antorcha el suelo solo pierde 4,9 % con
    # `extrema` (esta a nivel 11 y ahi la ley apenas muerde), y eso es demasiado fino para decir "la
    # ley esta entrando en esta sala". El sitio lejos de la antorcha es donde `cuevas = 0` tiene que
    # hundir el ambiente: si k_oscuro no baja, la puerta no da veredicto sobre el mob.
    $Cmds += 'organellium lumina sonda -3 299 -4 6;wait 20;'
    $Cmds += 'tp @s 0.5 299 6.5 180 20;wait 60;organellium shot mob;wait 120;'

    $vistas = @([ordered]@{ nombre = 'mob'; x = 0.5; y = 299.0; z = 6.5; yaw = 180; pitch = 20 })
    $medidas = @(
        [ordered]@{ nombre = 'mob'; x = 1.5; y = 299.6; z = 0.5; radio = 12; que = 'la entidad' },
        [ordered]@{ nombre = 'suelo'; x = 0.5; y = 299.0; z = 3.0; radio = 12; que = 'el suelo al lado' },
        [ordered]@{ nombre = 'oscuro'; x = -3.0; y = 299.0; z = -4.0; radio = 8; que = 'el suelo lejos de la antorcha' })
    $sondas = @(
        [ordered]@{ x = 1; y = 299; z = 0; que = 'bloque del mob' },
        [ordered]@{ x = 0; y = 299; z = 3; que = 'bloque del suelo medido' },
        [ordered]@{ x = -3; y = 299; z = -4; que = 'bloque oscuro' })

    $ticksEscena = 0
    foreach ($paso in $Cmds.Split(';')) {
        if ([string]::IsNullOrWhiteSpace($paso)) { continue }
        if ($paso.Trim() -match '^wait (\d+)$') { $ticksEscena += [int]$Matches[1] }
        else { $ticksEscena += 1 }
    }
    Write-Host ('[captura] escena=mob: ' + $ticksEscena + ' ticks = ' +
        [Math]::Round($ticksEscena / 20.0, 1) + ' s a 20 tps (sin contar la carga)')

    # [DELTA] R3b (2026-11-24) **EL CONTROL DURO ES LA PARED DEL FONDO, NO LA ZONA OSCURA.**
    # MEDIDO: el suelo de la zona oscura ya vale 3/255 en `vanilla` (el acabado del campo aplasta el
    # fondo) => alli se compara cero con cero. La PARED del fondo, en cambio, esta en 28..58 y con
    # `extrema` se hunde a 0.64..0.74: es terreno (la ley de D0, ya existente) y por eso es el control
    # bueno de "la perilla entro en esta sala". Se mide en PIXELES porque es un plano fijo: la camara
    # y la ventana no cambian entre las dos corridas del par.
    $regiones = @(
        [ordered]@{ nombre = 'pared'; x = 1240; y = 200; ancho = 120; alto = 120
            que = 'la pared del fondo (terreno): el control de que la ley entro en la sala' })

    $layout = [ordered]@{
        fov = 70.0
        foto = 1920
        fila = 1080
        vistas = $vistas
        medidas = $medidas
        regiones = $regiones
        sondas = $sondas
        ticks = $ticksEscena
    }
    $rutaJson = Join-Path $outdir 'escena.json'
    [System.IO.File]::WriteAllText($rutaJson, ($layout | ConvertTo-Json -Depth 8),
        (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ('[captura] layout -> ' + $rutaJson)
    Write-Host '[captura] escena=mob (sala sellada: una oveja junto a una antorcha; R3b por cociente entre presets)'
}
elseif ($Escena -eq 'particula') {
    # ============ R3-particulas: LA PARTICULA OBEDECE LA MISMA LEY (2026-11-30) ============
    #
    # QUE MIDE (el ultimo cabo de R3): `particle.vsh` leia SOLO el lightmap de vanilla
    # (`Color * texelFetch(Sampler2, UV2/16, 0)`), asi que una particula en una zona oscura con el preset
    # `extrema` seguia brillando mientras el suelo ya estaba a negro. Ahora compone como el terreno y las
    # entidades: cielo + (nuestro campo si manda, vanilla de bloque si no) y el bloque de oscuridad de D0.
    #
    # **EN AIRE ABIERTO, NO EN UNA SALA SELLADA** (medido el 30-11, seis corridas): dentro de una sala
    # cerrada las particulas NO SE DIBUJAN. No es el shader: la MISMA escena en el SHA ANTERIOR al cambio
    # (`e1988f709`) tampoco las dibuja (`max 7` en la ventana, contra `max 44` en aire abierto con el mismo
    # codigo). El vendor reescribe `SingleQuadParticle.render` y descarta la particula cuando la seccion de
    # su posicion no se visito el frame anterior (`SingleQuadParticleM:123-125`); en la sala sellada ni la
    # seccion de la camara entra en ese recorrido. En aire abierto si. Ver landmine 248.
    #
    # EL FONDO ES NEGRO A PROPOSITO (`black_concrete`) para que la particula sea lo unico claro; el CONTROL
    # de la ley es un PARCHE de `smooth_stone` en esa misma pared con una antorcha de redstone (nivel 7):
    # su charco es de medio tono y con `extrema` se hunde (es TERRENO: la ley de D0, ya medida en `mob`).
    # El grupo cae a 7,4 bloques de la antorcha => nivel de bloque 0 en vanilla.
    #
    # LAS PARTICULAS: `minecraft:dust` BLANCO (`scale:2`, sprite opaco, color 1,1,1 => el pixel mide la
    # LUZ y no la textura) y `speed 0`. OJO: `flame` NO sirve (su `getLightColor` SUMA hasta 15 niveles
    # con la edad, `FlameParticle:37-40`). Y 60 en total, en dos grupos de 30: el culling del vendor deja
    # **64 por clase** (`particleCulling=2`, landmine 247); un chorro mas grande se descarta en silencio.
    $Cmds = ('gamerule sendCommandFeedback false;gamerule doDaylightCycle false;' +
        'gamerule randomTickSpeed 0;gamerule doMobSpawning false;' +
        "time set $Daytime;weather clear;gamemode spectator;wait 20;")
    $Cmds += 'tp @s -3 210 -1 180 0;wait 40;'
    $Cmds += 'fill -6 204 -8 6 214 -8 minecraft:black_concrete;wait 5;'
    $Cmds += 'fill 2 206 -8 6 212 -8 minecraft:smooth_stone;wait 5;'
    $Cmds += 'setblock 4 210 -7 minecraft:redstone_wall_torch[facing=south];wait 10;'
    # La sonda del sitio del grupo: publica el nivel y la autoridad del CAMPO ahi (la premisa).
    $Cmds += 'organellium lumina sonda -3 211 -5 6;wait 20;'
    $tanda = 'particle minecraft:dust{color:[1.0,1.0,1.0],scale:2.0} -3 211 -5 0.5 0.5 0.5 0 15;wait 1;'
    $Cmds += ($tanda * 2) + 'wait 10;' + ($tanda * 2)
    $Cmds += 'organellium shot particula;wait 20;'

    $vistas = @([ordered]@{ nombre = 'particula'; x = -3.0; y = 210.0; z = -1.0; yaw = 180; pitch = 0 })
    # La ventana del grupo: 45 px de radio a 4 bloques (58 px por bloque con FOV 70 y 1080 de alto).
    $medidas = @(
        [ordered]@{ nombre = 'rafaga'; x = -3.0; y = 211.0; z = -5.0; radio = 45; que = 'el grupo de particulas' })
    # El control: el charco de la antorcha de redstone sobre el parche de piedra (TERRENO).
    $regiones = @(
        [ordered]@{ nombre = 'pared'; x = 1700; y = 640; ancho = 160; alto = 160
            que = 'el charco de la redstone en el parche (terreno): el control de que la ley entro' })
    $sondas = @([ordered]@{ x = -3; y = 211; z = -5; que = 'bloque del grupo' })

    $ticksEscena = 0
    foreach ($paso in $Cmds.Split(';')) {
        if ([string]::IsNullOrWhiteSpace($paso)) { continue }
        if ($paso.Trim() -match '^wait (\d+)$') { $ticksEscena += [int]$Matches[1] }
        else { $ticksEscena += 1 }
    }
    Write-Host ('[captura] escena=particula: ' + $ticksEscena + ' ticks = ' +
        [Math]::Round($ticksEscena / 20.0, 1) + ' s a 20 tps (sin contar la carga)')

    $layout = [ordered]@{
        fov = 70.0
        foto = 1920
        fila = 1080
        vistas = $vistas
        medidas = $medidas
        regiones = $regiones
        sondas = $sondas
        ticks = $ticksEscena
    }
    $rutaJson = Join-Path $outdir 'escena.json'
    [System.IO.File]::WriteAllText($rutaJson, ($layout | ConvertTo-Json -Depth 8),
        (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ('[captura] layout -> ' + $rutaJson)
    Write-Host '[captura] escena=particula (aire abierto: grupo de dust sobre pared negra; parche de piedra + antorcha de redstone como control)'
}
elseif ($Escena -ne 'ninguna') {
    throw ("escena desconocida: '" + $Escena + "' (sala|pasillo|dinamica|dinamica64|noche|dimension|cristal|cueva|material|planicie|l128|gate128|estres|reemplazo|mob|particula|ninguna)")
}

# 4-ter-bis) LAS CUATRO MAGNITUDES, EN LA MISMA SESION. El equilibrio fisico de una sala de piedra es
#            100 (1,79x la luz directa); 40 es 1,32x. Con las cuatro fotos se elige el preset mirando.
if ($AbEscala) {
    # esc0 ES LA PRUEBA DECISIVA: la GI encendida con la MAGNITUD a cero. Si esc0 no vuelve a la
    # referencia (`ab1-gi-off`), la luz que entra no viene de la escala y hay que buscar el termino
    # (paso el 18-11: se atribuyo a la difusion lo que venia de otro sitio).
    $Cmds = $Cmds + ';' + ('organellium lumina gi on;organellium lumina salto on;' +
        'organellium lumina escala 0;wait 140;organellium shot esc0;' +
        'organellium lumina escala 20;wait 140;organellium shot esc20;' +
        'organellium lumina escala 40;wait 140;organellium shot esc40;' +
        'organellium lumina escala 60;wait 140;organellium shot esc60;' +
        'organellium lumina escala 100;wait 140;organellium shot esc100;' +
        'organellium lumina escala 60;organellium lumina gi off;wait 60')
    Write-Host '[captura] + las magnitudes de la GI (0 / 20 / 40 / 60 / 100 %; 0 = control del termino)'
}

# 4-quater) EL A/B DE LA GI, EN CUALQUIER ESCENA. Cuatro fotos con el MISMO cliente, el MISMO mundo y
#           el MISMO horneado: lo unico que cambia es el interruptor (landmine 138).
if ($AbGi) {
    $Cmds = $Cmds + ';' + ('organellium lumina gi off;wait 140;organellium shot ab1-gi-off;' +
        'organellium lumina gi on;organellium lumina salto off;wait 160;organellium shot ab2-gi1b;' +
        'organellium lumina salto on;wait 160;organellium shot ab3-gi4b;' +
        'organellium lumina gi off;wait 140;organellium shot ab4-control')
    Write-Host '[captura] + A/B de la GI en la misma sesion (4 fotos: off / 1 bloque / 4 bloques / control)'
}

# [DELTA] S2 (2026-11-20) **LAS SONDAS DE LA ESCENA, AL FINAL Y EN BLOQUES DEL MUNDO.**
#
# POR QUE AL FINAL: la escena ya ha construido y asentado el mundo (el ultimo `wait 1500` de las
# escenas de luz); una sonda antes mediria la plataforma a medio construir. Y NO se anade ningun `tp`:
# el `cam=` del request se extrae del ULTIMO `tp @s`, y meter otro cambiaria la camara de la foto.
#
# 60 frames entre sondas: la cadencia de la sonda es 20 frames, asi que cada posicion deja ~3 lecturas
# (si una sale rara, las otras dos lo dicen).
if (-not [string]::IsNullOrWhiteSpace($Sonda)) {
    $Cmds += 'wait 20;'
    foreach ($p in $Sonda.Split(';')) {
        if ([string]::IsNullOrWhiteSpace($p)) { continue }
        # [DELTA] S5-V7c (2026-11-23): LAS COMAS NO SON SEPARADORES DE ARGUMENTOS. El comando pide
        # TRES enteros (`sonda <x> <y> <z>`), asi que `-48,201,16` se parseaba como `-48` y el resto
        # era "trailing data": el error salia en el CHAT del cliente y la sonda NUNCA corria (por eso
        # `luz_check.ps1` llevaba diciendo "sin lineas de sonda"). Se acepta la coma y el espacio. (x_x)
        $xyz = ($p.Trim() -replace ',', ' ')
        $Cmds += ('organellium lumina sonda ' + $xyz + ';wait 60;')
    }
    Write-Host ('[captura] sonda fija en ' + $Sonda + ' (lineas [sonda fija] en el log)')
}


# trae `cam`, la calcula como SUPERFICIE + 30 con pitch 89: para una sala CERRADA eso es mirar el
# TECHO desde arriba, y el cristal de la escena `cristal` no esta en el camino de la luz desde ahi.
# El `tp` que cada escena pone al final NUNCA se aplicaba: el arnes lo pisaba en el estado 2.
# MEDIDO el 19-11: las cuatro fotos del cristal salian como un degradado liso sobre el techo, y por
# eso el tinte parecia "sutil" en todas las corridas anteriores.
# Se extrae el ULTIMO `tp @s` de la escena y se pasa tal cual (posicion y, si los lleva, yaw/pitch).
$camEscena = ''
$tp = [regex]::Matches($Cmds, 'tp @s (-?\d+(?:\.\d+)? -?\d+(?:\.\d+)? -?\d+(?:\.\d+)?(?: -?\d+(?:\.\d+)?){0,2})')
if ($tp.Count -gt 0) {
    $camEscena = $tp[$tp.Count - 1].Groups[1].Value
    Write-Host ('[captura] camara de la escena: ' + $camEscena)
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
if (-not [string]::IsNullOrWhiteSpace($camEscena)) {
    $lineas += ('cam=' + $camEscena)
}
Set-Content -Path $req -Value $lineas -Encoding ASCII

# 5) LOS SAVES: se APARTAN (nunca se borran): el mundo de la escena se regenera de la seed y mover el
#    viejo evita que el arnes "recuerde" la plataforma de la corrida anterior.
if ((Test-Path $saves) -and -not $KeepSaves) {
    Move-Item $saves ($saves + '.bak-' + (Get-Date -Format 'HHmmss')) -Force
}
if ($KeepSaves) {
    # [DELTA] (2026-11-24) **LA CANTERA: `-KeepSaves` NO PUEDE DEPENDER DE QUE EL MUNDO YA ESTE.**
    #
    # POR QUE: generar el spawn de un mundo FRESCO es la unica fase del arranque que se cuelga
    # (`Preparing spawn area` al 87 %, todos los hilos en park y `getTickingGenerated()` clavado:
    # el server espera 529 chunks ticking que nadie produce). El banco NO la necesita: sus escenas se
    # construyen en el aire. Con un mundo ya generado (cantera) el arranque lee de disco y no pasa
    # por el pipeline de generacion, asi que ese cuelgue no puede tocar una corrida del banco.
    #
    # Uso: `run/saves.cantera/<nombre-del-mundo>/` es el molde; si el mundo no esta en `saves`, se
    # copia de ahi. La cantera se crea UNA vez a partir de un mundo que ya cargo bien.
    $mundoCantera = Join-Path (Join-Path $run 'saves.cantera') 'organellium-bench-' 
    $hay = $false
    if (Test-Path $saves) {
        $hay = (Get-ChildItem $saves -Directory -ErrorAction SilentlyContinue | Measure-Object).Count -gt 0
    }
    if (-not $hay) {
        $molde = Get-ChildItem (Join-Path $run 'saves.cantera') -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($molde) {
            if (-not (Test-Path $saves)) { New-Item -ItemType Directory -Force -Path $saves | Out-Null }
            Copy-Item -Recurse -Force $molde.FullName (Join-Path $saves $molde.Name)
            Remove-Item -Force (Join-Path (Join-Path $saves $molde.Name) 'session.lock') -ErrorAction SilentlyContinue
            Write-Host ('[captura] mundo COPIADO de la cantera: ' + $molde.Name + ' (arranque sin generar spawn)')
        } else {
            Write-Host '[captura] AVISO: no hay cantera y no hay mundo; esta corrida GENERA el spawn (puede colgarse)'
        }
    }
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
# [DELTA] (2026-11-20) **EL ARNES NO PUEDE COLGARSE EN SILENCIO: TOPE DE 12 MIN Y UN REINTENTO.**
#
# MEDIDO dos veces en la misma sesion: el cliente se queda en "Preparing spawn area: 91 %" y NO avanza.
# El `jstack` muestra todos los hilos esperando (Render en el `sleep` de `doWorldLoad`, Server en
# `prepareLevels.waitForTasks`, los workers del pastor en la cola vacia) con ~1 s de CPU acumulada en
# 30 minutos: no es un deadlock declarado, es el pipeline de generacion sin proveedor (coral). Antes el
# script se quedaba esperando para siempre y el `SIN CAPTURA` llegaba media hora despues.
#
# Ahora: tope de 12 min (una corrida normal tarda ~2), y si expira se mata el ARBOL POR PID
# (`taskkill /T /F /PID`; nunca `killall`) y se reintenta UNA vez. Si la segunda tambien se cuelga, se
# dice y se sale: no se finge que hubo medida.
# [DELTA] S4-duodecies (2026-11-22) **EL VIGILANTE DE LA CARGA.** El cuelgue de `Preparing spawn
# area` (landmine 188) se comio 2 x 12 min hoy: el cliente queda en `doWorldLoad` durmiendo y el
# servidor parkeado en `prepareLevels.waitForNextTick` con TODOS los workers ociosos (jstack con
# `cpu=1,9 s` acumulada). El tope de 12 min lo cazaba, pero tarde. Un cliente colgado no escribe log
# NI gasta CPU: esas dos senales juntas en 90 s son el sintoma, y matar+reintentar en 90 s convierte
# una corrida perdida en una corrida.
$limiteMin = 12
$paradaSeg = 90
$intento = 0
while ($true) {
    $intento++
    $proc = Start-Process -FilePath 'cmd.exe' -PassThru -WindowStyle Hidden `
        -ArgumentList ('/c gradlew.bat ' + $gargs + ' > "' + $log + '" 2>&1')
    $t0 = Get-Date
    $cliLog = Join-Path $Wt 'organellium-neoforge/run/logs/latest.log'
    $ultimoTam = -1
    $ultimoAvance = $t0
    $cpuPrevia = 0.0
    while (-not $proc.HasExited) {
        if (((Get-Date) - $t0).TotalMinutes -ge $limiteMin) {
            break
        }
        $tam = if (Test-Path $cliLog) { (Get-Item $cliLog).Length } else { 0 }
        $cpu = 0.0
        $j = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
            Where-Object { $_.CommandLine -match [regex]::Escape($Wt) } | Select-Object -First 1
        if ($j) {
            try { $cpu = (Get-Process -Id $j.ProcessId).TotalProcessorTime.TotalSeconds } catch { $cpu = $cpuPrevia }
        }
        if ($tam -ne $ultimoTam -or [math]::Abs($cpu - $cpuPrevia) -gt 0.05) {
            $ultimoAvance = Get-Date
        }
        $ultimoTam = $tam
        $cpuPrevia = $cpu
        # [DELTA] (2026-11-30) **EL WATCHDOG DEL MOD VENCE AL DETECTOR DE "AVANZA".**
        # MEDIDO hoy: la corrida se quedo en `Preparing spawn area: 69 %` con el pool de chunks a cero y
        # el arnes NO corto: el watchdog del mod (`[Watchdog] ATASCO EN EL SPAWN`) escribe una linea cada
        # 30 s, asi que "el log crecio" y "gastamos CPU" seguian siendo ciertos y los dos heuristicos de
        # arriba decian que avanzabamos. Espero los 12 minutos y hubo que matarlo a mano.
        # La senal fiable la publica el propio mod: `ATASCO EN EL SPAWN: N ms sin avanzar con tick`.
        # Con N >= 60 s no hay nada que esperar. (x_x)
        if (Test-Path $cliLog) {
            $atascoMod = $false
            foreach ($lineaCola in (Get-Content $cliLog -Tail 30 -Encoding UTF8 -ErrorAction SilentlyContinue)) {
                if ($lineaCola -match 'ATASCO EN EL SPAWN: (\d+) ms') {
                    if ([int]$Matches[1] -ge 60000) { $atascoMod = $true }
                }
            }
            if ($atascoMod) {
                Write-Host '[captura] COLGADO: el watchdog del mod dice ATASCO EN EL SPAWN >= 60 s' -ForegroundColor Yellow
                break
            }
        }
        if ($j -and $tam -gt 0 -and ((Get-Date) - $ultimoAvance).TotalSeconds -ge $paradaSeg) {
            Write-Host ("[captura] COLGADO: " + $paradaSeg + ' s sin escribir el log NI gastar CPU ' +
                '(carga inicial; landmine 188)') -ForegroundColor Yellow
            break
        }
        Start-Sleep -Seconds 5
    }
    if ($proc.HasExited) {
        break
    }
    & taskkill /T /F /PID $proc.Id 2>$null | Out-Null
    # [DELTA] (2026-11-30) EL MUNDO DE UNA CORRIDA COLGADA TAMBIEN SE APARTA. Un cliente que muere a
    # mitad de `Preparing spawn area` deja la region a medio escribir, y el reintento cargaria ESE mundo
    # (la landmine 241, que costo 10 corridas). El guard de `A fatal error` de abajo no lo ve porque aqui
    # no hay crash: el cliente esta vivo y dormido. (x_x)
    $savesColgado = Join-Path $run 'saves'
    if (Test-Path $savesColgado) {
        $cajaColgado = Join-Path $run 'saves-bak'
        New-Item -ItemType Directory -Force -Path $cajaColgado | Out-Null
        Get-ChildItem $savesColgado -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            Move-Item $_.FullName (Join-Path $cajaColgado ($_.Name + '.colgado-' + (Get-Date -Format 'HHmmss'))) -Force -ErrorAction SilentlyContinue
        }
        Write-Host '[captura] mundo a medias apartado en saves-bak' -ForegroundColor Yellow
    }
    Write-Host ("[captura] ATASCADO: arbol del PID " + $proc.Id + ' matado (intento ' +
        $intento + '/2)') -ForegroundColor Yellow
    if ($intento -ge 2) {
        Write-Host '[captura] DOS corridas colgadas: se aborta sin medida.' -ForegroundColor Red
        break
    }
    Start-Sleep -Seconds 3
}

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
        # [DELTA] (2026-11-19) SIN BOM (idem: el primer key del .properties se perderia).
        [System.IO.File]::WriteAllLines($tmp, [string[]]$lineasCfg, (New-Object System.Text.UTF8Encoding($false)))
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
# [DELTA] (2026-11-19) TODAS las fotos de la corrida, no solo `shot.png`: una escena puede sacar
# varias en la MISMA sesion (es lo que abarata el A/B a la mitad y quita el efecto de orden). El
# script solo imprimia `shot.png` y las demas se quedaban en la carpeta sin que nadie las viera. (o_-)
$carpeta = Join-Path $Wt ('build/shots/' + $Tag + '/screenshots')
if (Test-Path $carpeta) {
    Get-ChildItem $carpeta -Filter *.png | Sort-Object LastWriteTime |
        ForEach-Object { Write-Host ('png: ' + $_.FullName) -ForegroundColor Green }
}

# [DELTA] (2026-11-24) **SI EL CLIENTE MURIO, EL MUNDO SE TIRA: LA CORRIDA SIGUIENTE ARRANCA DE LA CANTERA.**
#
# POR QUE ESTO VIVE AQUI Y NO EN LA CABEZA DE QUIEN LANZA LA CORRIDA: cuando un cliente muere a mitad de
# partida (crash del driver, `-1`, `-1073740791`) el mundo de `run/saves` queda ESCRITO A MEDIAS, y
# `-KeepSaves` lo recicla tal cual. Medido el 24-11: con el mundo heredado de clientes muertos, TODAS las
# escenas morian en `nvoglv64` en sitios distintos (`buildDrawBatchesInternal`, `transitionImageLayout`) y
# parecia que el renderer estaba roto; con copia FRESCA de la cantera, CINCO corridas seguidas terminaron
# (landmine 241). Automatizarlo quita el pie de la trampa.
# OJO CON LA SENAL: el codigo de salida NO sirve (`exit value -1073740791` = 0xC0000409 lo dan TAMBIEN
# las corridas buenas: el arnes mata al cliente a proposito, landmine 207). El marcador fiable es
# `A fatal error`, que salio en 2 de 7 corridas y en esas 2 NO hubo foto. (x_x)
$murio = Select-String -Path $log -Pattern 'A fatal error' -Quiet
if ($murio -and $KeepSaves) {
    $savesRun = Join-Path $run 'saves'
    $caja = Join-Path $run 'saves-bak'
    if (Test-Path $savesRun) {
        New-Item -ItemType Directory -Force -Path $caja | Out-Null
        Get-ChildItem $savesRun -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            Move-Item $_.FullName (Join-Path $caja ($_.Name + '.' + (Get-Date -Format 'HHmmss'))) -Force -ErrorAction SilentlyContinue
        }
    }
    Write-Host '[captura] el cliente MURIO: mundo apartado en saves-bak (la proxima copia la cantera)' -ForegroundColor Yellow
}
