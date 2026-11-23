# [DELTA] LUMINA 2.0 P2b-1 (2026-11-19) - LA PUERTA G12 EN UN COMANDO (dos corridas + veredicto).
#
# POR QUE EXISTE: G12 no es UNA foto, son DOS sobre el MISMO mundo. La primera escribe el cache
# (`servidas` debe ser ~0: no hay nada que servir) y la segunda lo lee (`hit` alto). Eso eran dos
# invocaciones de `luz_captura.ps1` con `-KeepSaves` en la segunda, mas `cache_hit.py` a mano; y el
# 19-11 se publico "G12 medido" con una sola corrida, que no mide el acierto sino el arranque.
#
# LO QUE PUBLICA, y en este orden: el `servidas/horneadas/indecidibles` de la corrida FRIA (control)
# y el de la CALIENTE (el acierto), y el GATE. Un `indecidibles` grande en la caliente significa que
# la clave no se pudo decidir (el staging no tenia el halo): eso NO es el disco, es el momento.
#
# USO:
#   scripts\lumina_g12.ps1                       <- HEAD del repo principal, worktree de medidas
#   scripts\lumina_g12.ps1 -Sha 5072be4e0 -Tag p2b1
#   scripts\lumina_g12.ps1 -Gate 90              <- criterio mas laxo (el de G12 es 95)
#
# OJO: el worktree por defecto es `organellium-luz2` justamente para NO pisar la sesion del jugador
# (que corre en `organellium-luz`). `luz_captura.ps1` aborta si hay un java de organellium vivo.
#
# ASCII puro. (o_-)

param(
    [string]$Sha = 'HEAD',
    [string]$Tag = 'g12',
    [double]$Gate = 95,
    # OJO (medido el 19-11): NO se pasa `organellium.light.cache=true` por defecto. Es el default del
    # codigo, y en un worktree NUEVO el archivo del motor todavia no existe (lo escribe el juego en su
    # primer arranque) => `luz_captura.ps1` intentaba editarlo y abortaba con "no existe". Para un
    # brazo de A/B (p.ej. `organellium.light.cache=false`) se pasa a mano. (x_x)
    [string]$ExtraCfg = '',
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz2'
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($Sha) -or $Sha -eq 'HEAD') {
    Push-Location $Pri
    $Sha = (git rev-parse --short HEAD).Trim()
    Pop-Location
}
Write-Host ("[g12] sha=" + $Sha + " tag=" + $Tag + " gate=" + $Gate + "%") -ForegroundColor Cyan

$cap = Join-Path $Pri 'scripts/luz_captura.ps1'
if (-not (Test-Path $cap)) { throw ("no encuentro " + $cap) }
if (-not (Test-Path $Wt)) { throw ("no existe el worktree " + $Wt + " (git worktree add --detach " + $Wt + " HEAD)") }

$fria = $Tag + '-h1'
$caliente = $Tag + '-h3'
# OJO (medido el 19-11): `@array` splatea POSICIONALES, no nombres => el `-ExtraCfg` se comia el
# siguiente parametro y PowerShell intentaba meter "organellium.light.cache=true" en `-Altura`.
# Para pasar parametros con nombre desde una variable hace falta un HASHTABLE. (x_x)
$extra = @{}
if (-not [string]::IsNullOrWhiteSpace($ExtraCfg)) { $extra['ExtraCfg'] = $ExtraCfg }

# (1) LA FRIA: mundo nuevo (los saves se apartan) => el cache esta vacio y `servidas` es el control.
Write-Host ''
Write-Host ('[g12] 1/2 corrida FRIA (' + $fria + '): escribe el cache') -ForegroundColor Yellow
& $cap -Tag $fria -Sha $Sha -Wt $Wt -Pri $Pri @extra
# OJO (medido el 19-11): **NO se juzga por `$LASTEXITCODE`**. Gradle devuelve != 0 aunque la corrida
# haya hecho la foto y cerrado bien (`Saved screenshot` + `rotos=0` en el log); una corrida de 3
# minutos se tiraba por el codigo de salida del proceso, no por su resultado. El veredicto se lee del
# LOG, que es donde esta la verdad de la corrida. (x_x)

# [DELTA] S4-terdecies (2026-11-22) **DEJAR MORIR AL PRIMER CLIENTE ANTES DE LANZAR EL SEGUNDO.**
#
# MEDIDO hoy, tres veces: el brazo CALIENTE muere a los ~11 s de arrancar con
# `finished with non-zero exit value -805306369` (0xCFFFFFFF) y su log se corta en LWJGL, o sea en el
# init NATIVO. Dos clientes Vulkan lanzados pegados dejan el device del primero sin soltar. Cuando
# pasa, el log del caliente no tiene NI UNA linea de telemetria y el veredicto sale `peor=-1.0%`
# (que no es "0 % de acierto": es "no hubo medida"), y eso se confunde con un fallo del cache.
#
# Se espera a que no quede NINGUN java de ESE worktree (censo por PID, nunca `killall`) y se dejan 15 s
# de respiro al driver. Es un peaje del banco, no del juego.
Write-Host ''
Write-Host '[g12] esperando a que el cliente frio suelte el device...' -ForegroundColor DarkGray
$esperaHasta = (Get-Date).AddSeconds(90)
while ((Get-Date) -lt $esperaHasta) {
    $vivos = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -match [regex]::Escape($Wt) })
    if ($vivos.Count -eq 0) { break }
    Start-Sleep -Seconds 3
}
Start-Sleep -Seconds 15

# (2) LA CALIENTE: MISMO mundo (no se toca saves) => lo que se sirve viene del disco.
Write-Host ''
Write-Host ('[g12] 2/2 corrida CALIENTE (' + $caliente + '): lo lee') -ForegroundColor Yellow
& $cap -Tag $caliente -Sha $Sha -Wt $Wt -Pri $Pri -KeepSaves @extra

# (3) EL VEREDICTO, del LOG (no de la memoria). El hit es servidas/(servidas+horneadas).
$logFrio = Join-Path $Wt ('build/' + $fria + '.log')
$logCal = Join-Path $Wt ('build/' + $caliente + '.log')
foreach ($lg in @($logFrio, $logCal)) {
    if (-not (Test-Path $lg)) { throw ('no hay log de la corrida: ' + $lg) }
    $roto = Select-String -Path $lg -Pattern 'rotos=([1-9]\d*)' | Select-Object -Last 1
    if ($roto) { throw ('la corrida tiene shaders ROTOS: ' + $roto.Line.Trim()) }
    $foto = Select-String -Path $lg -Pattern 'Saved screenshot' | Select-Object -Last 1
    if (-not $foto) { throw ('la corrida no hizo foto (el arnes no llego al final): ' + $lg) }
}

# [DELTA] S4-quaterdecies (2026-11-22) **LAS DOS CAJAS TIENEN QUE SER LA MISMA, O EL HIT NO MIDE
# EL CACHE.**
#
# MEDIDO hoy: el frio anclo la caja en `(-8, 12, -8)` (secciones sy 12..15) y el caliente en
# `(-8, 10, -8)` (sy 10..13). El caliente pedia secciones que el frio NUNCA horneo => 0 % de acierto
# por construccion, y el numero parecia un fallo del cache. La caja sigue al jugador, asi que dos
# corridas solo son comparables si el jugador esta en la misma seccion cuando el campo se ancla.
function CajaDe([string]$ruta) {
    $m = Select-String -Path $ruta -Pattern 'caja en secciones \((-?\d+), (-?\d+), (-?\d+)\)' |
        Select-Object -Last 1
    if (-not $m) { return '' }
    return ($m.Matches[0].Groups[1].Value + ',' + $m.Matches[0].Groups[2].Value + ',' +
        $m.Matches[0].Groups[3].Value)
}
$cajaFria = CajaDe $logFrio
$cajaCal = CajaDe $logCal
Write-Host ''
Write-Host ('[g12] caja del frio: ' + $cajaFria + '   caja del caliente: ' + $cajaCal) -ForegroundColor DarkGray
if ($cajaFria -ne '' -and $cajaCal -ne '' -and $cajaFria -ne $cajaCal) {
    Write-Host ('[g12] ESCENARIO DISTINTO: las cajas no coinciden (' + $cajaFria + ' vs ' + $cajaCal + ')' +
        ' => las dos corridas piden secciones distintas y el acierto NO mide el cache. NO VALE.' ) `
        -ForegroundColor Red
    exit 3
}

Write-Host ''
Write-Host '== G12: HIT DEL CACHE (las dos corridas) ==' -ForegroundColor Cyan
python (Join-Path $Pri 'scripts/cache_hit.py') $logFrio $logCal

# [DELTA] (2026-11-19) **LA PUERTA SE JUZGA CON LA CORRIDA CALIENTE, NO CON LA PEOR DE LAS DOS.**
# La fria es el CONTROL: su hit DEBE ser ~0 (no hay nada que servir) y si la metieramos en el gate,
# G12 no podria pasar nunca por muy bien que funcione el cache. Se ve en la corrida del 19-11:
# 3,1 % / 59,9 % y el gate salia "NO PASA" con el 3,1 %.
Write-Host ''
Write-Host ('== G12: LA PUERTA (solo la caliente, ' + $caliente + ') ==') -ForegroundColor Cyan
python (Join-Path $Pri 'scripts/cache_hit.py') $logCal '--gate' $Gate
$veredicto = $LASTEXITCODE
if ($veredicto -eq 0) {
    Write-Host '[g12] PASA' -ForegroundColor Green
} else {
    Write-Host '[g12] NO PASA (o sin linea de cache)' -ForegroundColor Red
}
# El segundo criterio de G12 (0 frames de convergencia en secciones ya visitadas) NO se mide aqui:
# necesita el reloj por seccion (P4), que todavia no existe. Se dice, no se calla. (x_x)
Write-Host '[g12] convergencia (0 frames en secciones visitadas): SIN MEDIR (necesita el reloj por seccion, P4)'
exit $veredicto
