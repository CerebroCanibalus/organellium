# [DELTA] LUMINA 2.0 (2026-11-19) - LAS OPCIONES DE UN CLIENTE, EN UN SOLO SITIO.
#
# POR QUE EXISTE (pedido del General, 19-11): "el test se pone en pausa cuando minimizo... solo 30 FPS,
# sin sonido" y despues la aclaracion: **eso es para los TESTS AUTOMATIZADOS**; el cliente que el usa
# para JUGAR va "a 120 FPS normal". Son dos clientes con opciones opuestas, y escribirlas en dos
# scripts por separado es la forma de que un dia uno se quede atras (la mitad de los A/B de este
# proyecto se perdieron por eso).
#
# CUANDO SE ESCRIBE: antes de lanzar. El juego REESCRIBE `options.txt` al salir, asi que tocarlo con
# el cliente vivo no sirve de nada.
#
# ASCII puro. (o_-)

function Set-Opciones {
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [Parameter(Mandatory = $true)]$Valores,
        [string]$Etiqueta = ''
    )
    if (-not (Test-Path $RunDir)) { New-Item -ItemType Directory -Force -Path $RunDir | Out-Null }
    $opts = Join-Path $RunDir 'options.txt'
    $lineas = @()
    if (Test-Path $opts) { $lineas = @(Get-Content $opts -Encoding UTF8) }
    foreach ($k in $Valores.Keys) {
        $patron = '^' + [regex]::Escape($k) + ':'
        $pos = -1
        for ($j = 0; $j -lt $lineas.Count; $j++) {
            if ($lineas[$j] -match $patron) { $pos = $j; break }
        }
        if ($pos -ge 0) { $lineas[$pos] = $k + ':' + $Valores[$k] }
        else { $lineas += ($k + ':' + $Valores[$k]) }
    }
    # [DELTA] LUMINA 2.0 (2026-11-19) **SIN BOM, O EL JUEGO TIRA EL ARCHIVO ENTERO.**
    #
    # MEDIDO el 19-11: `Set-Content -Encoding UTF8` de PowerShell 5.1 escribe los tres bytes EF BB BF
    # al principio. El juego lee la primera linea como `\ufeffversion:3955`, no reconoce la version del
    # archivo y **descarta TODAS las opciones** (se queda con los defaults: 120 FPS, vsync on, pausa al
    # perder el foco y sonido a 1.0). Por eso "los tests se ponian en pausa al minimizar y salian con
    # musica": el archivo estaba bien escrito y el juego no lo estaba leyendo. Se comprobo con los
    # bytes: `ef bb bf 76 65 72 73 69` = BOM + "versio".
    #
    # `.NET UTF8Encoding($false)` no escribe BOM y el archivo queda como el que escribe el propio juego.
    # (x_x)
    $utf8SinBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($opts, [string[]]$lineas, $utf8SinBom)
    Write-Host ('[opciones] ' + $opts + ' -> ' + $Etiqueta)
}

# EL BANCO (tests automatizados): 30 FPS, sin vsync, sin pausa al perder el foco y sin sonido.
#   - `pauseOnLostFocus:false`: sin foco el juego NO se pausa (y el servidor integrado sigue); si se
#     pausa, el arnes se queda esperando frames que no llegan ("el test se pone en pausa").
#   - `enableVsync:false`: con vsync, presentar una ventana minimizada puede BLOQUEAR el frame.
#   - `maxFps:30`: el arnes cuenta en FRAMES (`wait=340`), asi que a 30 fps tarda mas; se acepta.
#   - `soundCategory_master:0.0`: sin sonido.
#   - `chatOpacity:0.0`: **EL CHAT NO SE PINTA EN LA FOTO.** MEDIDO el 24-11: la sonda contesta en el
#     chat y esas 16 lineas blancas se contaban como "PARCHES sin fuente" del gate de la planicie
#     (habia pixeles encendidos a 94 bloques de toda antorcha, el 5,07 % de los encendidos, todos
#     glifos del texto). Con la opacidad a 0 el texto sigue existiendo (los comandos no cambian) y
#     la foto solo tiene LUZ. (x_x)
function Set-OpcionesPrueba {
    param([Parameter(Mandatory = $true)][string]$RunDir)
    $v = [ordered]@{
        'pauseOnLostFocus'     = 'false'
        'enableVsync'          = 'false'
        'maxFps'               = '30'
        'soundCategory_master' = '0.0'
        # [DELTA] MEMORIA (2026-12-12, pedido del General): el banco tiene que ser MUDO y no
        # interrumpir. La musica se apaga por su categoria (el master solo no la silenciaba en las
        # corridas), el onboarding de accesibilidad (la pantalla del narrador) se SALTA con
        # `onboardAccessibility:false`, el narrador queda apagado y la ventana no se pone a
        # pantalla completa (es lo que se lleva por delante otras ventanas). (x_x)
        'soundCategory_music'  = '0.0'
        'onboardAccessibility' = 'false'
        'narrator'             = '0'
        'fullscreen'           = 'false'
        'chatOpacity'          = '0.0'
        # [DELTA] S5-V41 (2026-11-24, reportado por el General): `chatOpacity` apaga el TEXTO pero la
        # CAJA del chat se sigue pintando (`textBackgroundOpacity`, 0,5 por defecto) y es un
        # rectangulo semitransparente de ~1330x350 px FIJO en pantalla: oscurece el suelo que hay
        # detras y el verificador lo lee como emisores apagados. Se apaga el fondo tambien. (x_x)
        'textBackgroundOpacity' = '0.0'
    }
    Set-Opciones -RunDir $RunDir -Valores $v -Etiqueta 'maxFps=30 vsync=off pauseOnLostFocus=false sonido=0 chat invisible (BANCO)'
}

# EL CLIENTE DE JUEGO (el que prueba el General): 120 FPS y todo lo demas de vanilla.
#   - `maxFps:120`: "normal" para el ojo; 30 es solo del banco.
#   - sonido y vsync como vienen de fabrica (1.0 / true).
#   - `pauseOnLostFocus:true`: es el comportamiento normal de un cliente de juego.
function Set-OpcionesJuego {
    param([Parameter(Mandatory = $true)][string]$RunDir)
    $v = [ordered]@{
        'pauseOnLostFocus'     = 'true'
        'enableVsync'          = 'true'
        'maxFps'               = '120'
        'soundCategory_master' = '1.0'
    }
    Set-Opciones -RunDir $RunDir -Valores $v -Etiqueta 'maxFps=120 vsync=on sonido=on (JUEGO)'
}

# [DELTA] LUMINA PERF (2026-12-01) **EL BANCO SIN TOPE: PARA MEDIR CUANTO CUESTA UN FRAME.**
#
# POR QUE (pedido de la fase, P0): el A/B del 30-11 se hizo con el cliente a 120 fps y vsync on. Con
# tope, el p50 del frame mide EL TOPE, no el coste: si el campo cuesta 3 ms y el frame cabe en 8,33,
# los dos brazos salen identicos y se concluye "no cuesta" (o al reves: un pico se oculta). La tasa
# solo dice la verdad cuando el cliente NO esta limitado (L1: si W es espera, acelerar no sube tasa).
#
# LO QUE SE APAGA Y POR QUE:
#   - `maxFps:260`: techo alto pero FINITO. Sin tope el cliente puede ir a 1.500 fps, calentar la GPU
#     y cambiar la frecuencia del reloj a mitad del A/B (eso si falsea).
#   - `enableVsync:false`: vsync ata el frame a la pantalla (60/144 Hz) => mide el monitor.
#   - `pauseOnLostFocus:false`: sin foco el cliente no se pausa (el banco corre minimizado).
#   - sonido 0 y chat invisibles: los mismos motivos que en `Set-OpcionesPrueba` (nada de eso es luz).
function Set-OpcionesPerfil {
    param([Parameter(Mandatory = $true)][string]$RunDir)
    $v = [ordered]@{
        'pauseOnLostFocus'     = 'false'
        'enableVsync'          = 'false'
        'maxFps'               = '260'
        'soundCategory_master' = '0.0'
        'chatOpacity'          = '0.0'
        'textBackgroundOpacity' = '0.0'
    }
    Set-Opciones -RunDir $RunDir -Valores $v -Etiqueta 'maxFps=260 vsync=off sonido=0 chat invisible (BANCO SIN TOPE)'
}
