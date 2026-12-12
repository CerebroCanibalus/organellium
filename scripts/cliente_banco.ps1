# [DELTA] MEMORIA (2026-12-12): el cliente de BANCO, con las opciones de prueba ya escritas.
#
# Por que existe: lanzar `gradlew runClient` a pelo usa el `options.txt` que haya (musica, onboarding
# de accesibilidad, pausa al perder foco, vsync...). Este lanzador escribe SIEMPRE las opciones de
# banco (30 fps, vsync off, sin pausa, mudo, chat invisible, sin pantalla de narrador) y despues
# arranca el cliente. Las opciones se escriben ANTES porque el juego reescribe el archivo al salir
# (ver scripts/lib/opciones_juego.ps1).
#
# Uso:  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\cliente_banco.ps1
#       -ExtraGradle "-Dorganellium.jvm.extra=-XX:StartFlightRecording=..."
#       (se inyecta ANTES de la tarea, que es donde Gradle lee las propiedades)
#
# ASCII puro. (o_-)
param([string]$ExtraGradle = '')

$root = Split-Path $PSScriptRoot -Parent
. (Join-Path $PSScriptRoot 'lib\opciones_juego.ps1')
Set-OpcionesPrueba -RunDir (Join-Path $root 'organellium-neoforge\run')

Set-Location $root
# [DELTA] (2026-12-12): ventana PEQUENA por defecto (854x480). A 1920x1080 el cliente tapa la
# pantalla entera y da la impresion de llevarse por delante lo demas; con esto corre discreto.
# Se puede pisar: -Dorganellium.window.width=... en $ExtraGradle.
if ($ExtraGradle -notmatch 'organellium\.window\.width') {
    $ExtraGradle = "$ExtraGradle -Dorganellium.window.width=854 -Dorganellium.window.height=480".Trim()
}
cmd /c ".\gradlew.bat --offline --no-daemon $ExtraGradle :organellium-neoforge:runClient"
