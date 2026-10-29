# [DELTA] (2026-10-29)
#
# CAPTURA AUTOMATICA DEL LOD: arranca el cliente, deja generar, y hace LA foto.
#
# QUE HACE (y nada mas):
#   1. escribe `benchmark-request.txt` en el dir del juego con el modo `screenshot`
#      (hora y camara fijas => dos corridas son COMPARABLES);
#   2. arranca el cliente con el LOD encendido o apagado;
#   3. espera a que el cliente salga solo (el modo screenshot corta el juego al terminar);
#   4. dice donde quedaron las capturas.
#
# POR QUE ES COMPARABLE: la seed es fija y la camara se calcula sobre la SUPERFICIE real de la
# columna del spawn. Dos corridas con la misma seed y el mismo `-Vista` miran exactamente lo mismo,
# asi que la diferencia entre la foto con LOD y sin LOD es el LOD.
#
# LA CAMARA: el modo screenshot pone la camara en la superficie + `organellium.shot.altura` y con
# `organellium.shot.pitch` de picado. Para ver el HORIZONTE (que es lo que se quiere comprobar:
# si hay terreno mas alla de la distancia de render) hay que usar pitch ~0 y subir.
#
# USO:
#   powershell -NoProfile -File scripts\lod_shot.ps1 -Lod on
#   powershell -NoProfile -File scripts\lod_shot.ps1 -Lod off
#   powershell -NoProfile -File scripts\lod_shot.ps1 -Lod on -Vista 32 -Altura 90 -Pitch 0
#
# LUEGO, para comparar:
#   powershell -NoProfile -File scripts\png_diff.ps1 -A <off>\screenshots\x.png -B <on>\screenshots\x.png
param(
    [ValidateSet("on", "off")][string]$Lod = "on",
    [int]$Vista = 32,
    [int]$Espera = 240,
    [int]$Altura = 90,
    [int]$Pitch = 0,
    [int]$Hora = 6000,
    [int]$TimeoutMin = 12,
    [string]$Etiqueta = ""
)

$ErrorActionPreference = "Stop"

$raiz = Split-Path -Parent $PSScriptRoot
$dirJuego = Join-Path $raiz "organellium-neoforge\run"
$nombre = if ($Etiqueta) { $Etiqueta } else { "lod_$Lod" }
$salida = Join-Path $raiz "build\lod-shots\$nombre"

if (-not (Test-Path $dirJuego)) {
    throw "No existe el dir de juego: $dirJuego (¿se ha corrido alguna vez el cliente?)"
}

New-Item -ItemType Directory -Force -Path $salida | Out-Null

# El modo screenshot escribe en <outdir>\screenshots\ (lo agrega vanilla).
$request = @(
    "mode=screenshot",
    "view=$Vista",
    "daytime=$Hora",
    "wait=$Espera",
    "shots=1",
    "shotstep=20",
    "person=1",
    "outdir=$salida",
    # Espectador: el jugador no colisiona ni se cae mientras se genera, y ve a traves del terreno
    # si hiciera falta. Es lo que pidio el General: mirar el horizonte, no jugar. (o_-)
    "cmds=gamemode spectator"
)

$reqPath = Join-Path $dirJuego "benchmark-request.txt"
Set-Content -Path $reqPath -Value ($request -join "`r`n") -Encoding ASCII

# [DELTA] (2026-10-29) EL MISMO REQUEST EN LA RAIZ, PORQUE `gameDirectory` NO SIEMPRE ES EL MISMO.
# Medido 29/10: el autopilot contesto "no hay benchmark-request.txt en ." mientras el archivo estaba
# en `organellium-neoforge\run` => en esta configuracion el dir de juego resuelve a la RAIZ del repo.
# Se escribe en los dos y se pasa `-Dorganellium.benchmark.expected=true`: asi, si ninguno se lee, el
# juego HALTEA con el motivo en vez de quedarse en el menu tomando capturas de nada. (x_x)
$reqRaiz = Join-Path $raiz "benchmark-request.txt"
Set-Content -Path $reqRaiz -Value ($request -join "`r`n") -Encoding ASCII

Write-Host "[lod-shot] request escrito en $reqPath y en $reqRaiz"
Write-Host "[lod-shot] salida: $salida"
Write-Host "[lod-shot] LOD=$Lod vista=$Vista altura=$Altura pitch=$Pitch espera=$Espera ticks"

$lodProp = if ($Lod -eq "on") { "true" } else { "false" }

# Las tres claves van por -D y viajan al JVM DEL JUEGO: las tres estan en la lista blanca del kts.
$argumentos = @(
    "--offline", "--no-daemon",
    ":organellium-neoforge:runClient",
    "-Dorganellium.benchmark.expected=true",
    "-Dorganellium.lod.enabled=$lodProp",
    "-Dorganellium.lod.sonda=true",
    "-Dorganellium.shot.altura=$Altura",
    "-Dorganellium.shot.pitch=$Pitch"
)

Write-Host "[lod-shot] arrancando el cliente (timeout ${TimeoutMin} min)..."

$proc = Start-Process -FilePath ".\gradlew.bat" -ArgumentList $argumentos -WorkingDirectory $raiz `
    -PassThru -NoNewWindow

$limite = (Get-Date).AddMinutes($TimeoutMin)

while (-not $proc.HasExited -and (Get-Date) -lt $limite) {
    Start-Sleep -Seconds 5
}

if (-not $proc.HasExited) {
    Write-Warning "[lod-shot] timeout: matando SOLO el arbol de este proceso ($($proc.Id))"
    & taskkill /T /F /PID $proc.Id | Out-Null
}

Write-Host "[lod-shot] cliente terminado (exit=$($proc.ExitCode))"

$shots = Join-Path $salida "screenshots"

if (Test-Path $shots) {
    Get-ChildItem $shots -Filter *.png | ForEach-Object {
        Write-Host "[lod-shot] captura: $($_.FullName)"
    }
} else {
    Write-Warning "[lod-shot] no hay capturas en $shots (mira organellium-neoforge\run\logs\latest.log)"
}

# La linea del motor dice si el LOD llego a producir: sin esto, "no se ve" y "no corrio" son iguales.
$log = Join-Path $dirJuego "logs\latest.log"
if (Test-Path $log) {
    Write-Host ""
    Write-Host "[lod-shot] lineas [lod] del log:"
    Select-String -Path $log -Pattern "\[lod\]|\[PregenPace\]" | Select-Object -Last 12 |
        ForEach-Object { Write-Host ("  " + $_.Line.Trim()) }
}
