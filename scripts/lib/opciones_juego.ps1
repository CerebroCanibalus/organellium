# [DELTA] LUMINA 2.0 (2026-11-19) - LAS OPCIONES DE UN CLIENTE DE PRUEBA, EN UN SOLO SITIO.
#
# POR QUE EXISTE (pedido del General, 19-11): "el test se pone en pausa cuando minimizo... ponle que
# solo corra a 30 FPS, no necesita tantos, y sin sonido". Las tres cosas son de `options.txt`, y
# escribirlas en dos scripts por separado es la forma de que un dia uno se quede atras (la mitad de
# los A/B de este proyecto se perdieron por eso).
#
# CUANDO SE ESCRIBE: antes de lanzar. El juego REESCRIBE `options.txt` al salir, asi que tocarlo con
# el cliente vivo no sirve de nada.
#
#   - `pauseOnLostFocus:false`: sin foco el juego NO se pausa (y el servidor integrado sigue).
#   - `enableVsync:false`: con vsync, presentar una ventana minimizada puede BLOQUEAR el frame.
#   - `maxFps:30`: el arnes cuenta en FRAMES (`wait=340`), asi que a 30 fps tarda mas; se acepta.
#   - `soundCategory_master:0.0`: sin sonido.
#
# Si el archivo no existe (primer arranque de un worktree) se crea con SOLO estas claves: el juego lee
# lo que hay y el resto son sus defaults. ASCII puro. (o_-)

function Set-OpcionesPrueba {
    param([Parameter(Mandatory = $true)][string]$RunDir)

    $deseadas = [ordered]@{
        'pauseOnLostFocus'     = 'false'
        'enableVsync'          = 'false'
        'maxFps'               = '30'
        'soundCategory_master' = '0.0'
    }
    if (-not (Test-Path $RunDir)) { New-Item -ItemType Directory -Force -Path $RunDir | Out-Null }
    $opts = Join-Path $RunDir 'options.txt'
    $lineas = @()
    if (Test-Path $opts) { $lineas = @(Get-Content $opts -Encoding UTF8) }
    foreach ($k in $deseadas.Keys) {
        $patron = '^' + [regex]::Escape($k) + ':'
        $pos = -1
        for ($j = 0; $j -lt $lineas.Count; $j++) {
            if ($lineas[$j] -match $patron) { $pos = $j; break }
        }
        if ($pos -ge 0) { $lineas[$pos] = $k + ':' + $deseadas[$k] }
        else { $lineas += ($k + ':' + $deseadas[$k]) }
    }
    Set-Content -Path $opts -Value $lineas -Encoding UTF8
    Write-Host ('[opciones] ' + $opts + ' -> maxFps=30 vsync=off pauseOnLostFocus=false sonido=0')
}
