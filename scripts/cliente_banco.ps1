# [DELTA] MEMORIA (2026-12-12): el cliente de BANCO, con las opciones de prueba ya escritas.
#
# Por que existe: lanzar `gradlew runClient` a pelo usa el `options.txt` que haya (musica, onboarding
# de accesibilidad, pausa al perder foco, vsync...). Este lanzador escribe SIEMPRE las opciones de
# banco (30 fps, vsync off, sin pausa, mudo, chat invisible, sin pantalla de narrador) y despues
# arranca el cliente. Las opciones se escriben ANTES porque el juego reescribe el archivo al salir
# (ver scripts/lib/opciones_juego.ps1).
#
# Uso:  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\cliente_banco.ps1
#       (los argumentos extra se pasan a gradle ANTES de la tarea: p. ej. -Dorganellium.memoria...=false)
#
# ASCII puro. (o_-)
param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Gradle)

$root = Split-Path $PSScriptRoot -Parent
. (Join-Path $PSScriptRoot 'lib\opciones_juego.ps1')
Set-OpcionesPrueba -RunDir (Join-Path $root 'organellium-neoforge\run')

Set-Location $root
$extra = if ($Gradle) { ($Gradle -join ' ') } else { '' }
cmd /c ".\gradlew.bat --offline --no-daemon $extra :organellium-neoforge:runClient"
