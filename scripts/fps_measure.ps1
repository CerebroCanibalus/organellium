# fps_measure.ps1 - MEDIR EL FPS DEL CLIENTE (y el coste de GPU por frame). AUTOMATICO.
#
# POR QUE EXISTE (2026-10-21, pedido del General: "FPS primero que de paso nos sirve para futuros
# tests"): hace falta un instrumento REUTILIZABLE que de el coste de una feature en FPS, sin que
# nadie tenga que abrir el F3 ni mover nada.
#
# QUE MIDE (todo sale del `FrameTimer` del vendor, que se activa con `-Dvulkanmod.perf=true`):
#   FPS           = frames por segundo del hilo de render (el "FPS" del F3)
#   frame         = ms por frame (wall del hilo de render)
#   CPU-busy      = ms de CPU REAL del hilo de render (lo que calcula, no lo que espera)
#   GPU           = ms de GPU del frame (los timestamp queries de Vulkan) <= EL DATO CLAVE
#
# POR QUE EL "GPU ms" es la metrica MAS SOLIDA: el FPS depende de si el cuello es la CPU o la GPU
# (con la escena vacia el render es barato => el FPS se va a 300+ y una feature de 0,2 ms se
# "esconde" en el ruido del cap). El GPU ms por frame NO depende del cap: si la feature cuesta
# 0,2 ms de GPU, el GPU ms sube 0,2 ms y el FPS baja lo que corresponda. => se reportan LOS DOS.
#
# EL INSTRUMENTO Y SU COSTE (regla del General: avisar de lo que baja el FPS):
#   `-Dvulkanmod.perf=true` -> el `FrameTimer` escribe 2 timestamp queries de Vulkan por frame y
#   loguea una linea cada 2 s. El overhead es de PORCENTOS (<1%): lo que importa es que es IGUAL
#   en las dos ramas del A/B => la COMPARACION sigue siendo valida (lo que se mide de mas, se
#   mide de menos en las dos).
#
# USO:
#   .\scripts\fps_measure.ps1 -Label base -Mobs 30
#   .\scripts\fps_measure.ps1 -Label con-sombra -Mobs 30 -Extra @('-Dorganellium.light.entityShadow=true')
#   .\scripts\fps_measure.ps1 -Compare                      (compara los JSON de build\fps\)
#
# SALIDA: un resumen por stdout + `build\fps\<label>.json` (para el A/B).
# CODIGO DE SALIDA: 0 = medido; 2 = no se pudo medir (no hay lineas "Perf:" en el log).

param(
    # [DELTA] 2026-10-21: la etiqueta de la corrida (el nombre del JSON y del log).
    [string]$Label = 'fps',
    # Flags extra del juego (para el A/B).
    [string[]]$Extra = @(),
    # [DELTA] 2026-10-21: cuantos mobs hay en la escena. 0 = la escena del test de sombra (1 zombie
    # en la jaula de barriers). >0 = una rejilla de zombies (el coste de la sombra de las entidades
    # es PROPORCIONAL al numero de entidades => con 1 mob el coste es invisible).
    [int]$Mobs = 0,
    # La ventana de medicion (segundos DESPUES del calentamiento).
    [int]$Seconds = 30,
    # Los primeros N segundos de la ventana se descartan (la luz se hornea y el mundo se asienta).
    [int]$Warmup = 8,
    # El directorio de juego (el del arnes de worldgen: el mundo limpio de la semilla 1024).
    [string]$GameDir = 'run-light',
    # El timeout de la corrida.
    [int]$TimeoutSec = 900,
    # No mata el cliente que haya vivo.
    [switch]$KeepAlive,
    # [DELTA] 2026-10-21: MODO COMPARAR: no corre nada, solo compara los JSON de build\fps\.
    [switch]$Compare
)

$ErrorActionPreference = 'Stop'
$ScriptRoot = $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
$FpsDir     = Join-Path $RepoRoot 'build\fps'

# ============================================================================================
# MODO COMPARAR (no corre el cliente): la tabla del A/B.
# ============================================================================================
if ($Compare) {
    $rows = @()
    Get-ChildItem $FpsDir -Filter '*.json' -ErrorAction SilentlyContinue | ForEach-Object {
        $o = Get-Content $_.FullName -Raw | ConvertFrom-Json
        $rows += [pscustomobject]@{
            Label = $_.BaseName
            FPS   = [double]$o.fpsMedian
            GPU   = [double]$o.gpuMsMean
            CPU   = [double]$o.cpuBusyMsMean
            Frame = [double]$o.frameMsMean
            Mobs  = [int]$o.mobs
            N     = [int]$o.samples
        }
    }
    if ($rows.Count -eq 0) { Write-Host "[FAIL] no hay JSON en $FpsDir"; exit 2 }
    Write-Host ("{0,-22} {1,8} {2,9} {3,9} {4,9} {5,6} {6,6}" -f 'Label','FPS','GPU ms','CPU-busy','frame','mobs','N')
    foreach ($r in $rows) {
        Write-Host ("{0,-22} {1,8:N1} {2,9:N3} {3,9:N3} {4,9:N3} {5,6} {6,6}" -f `
            $r.Label, $r.FPS, $r.GPU, $r.CPU, $r.Frame, $r.Mobs, $r.N)
    }
    exit 0
}

# ============================================================================================
# 1) MATAR EL CLIENTE VIVO (si no, ese proceso se come el `benchmark-request.txt` y la corrida
#    no mide nada: fue lo que paso la primera vez).
# ============================================================================================
if (-not $KeepAlive) {
    $alive = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
    foreach ($p in $alive) {
        Write-Host "[INFO] fps_measure: matando el cliente vivo (PID $($p.ProcessId))"
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    }
    for ($i = 0; $i -lt 15; $i++) {
        $left = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -match 'devlaunch|net\.minecraft\.client\.main|MinecraftLauncher' }
        if (-not $left) { break }
        Start-Sleep -Seconds 1
    }
    # [DELTA] 2026-10-21: QUE NO QUEDE EL LOG BLOQUEADO por el cliente anterior (si no, el cliente
    # nuevo falla al escribirlo y la corrida mide una ventana corrupta).
    $logToOpen = Join-Path (Join-Path (Join-Path (Split-Path -Parent $PSScriptRoot) 'organellium-neoforge') $GameDir) 'logs\latest.log'
    for ($i = 0; $i -lt 10; $i++) {
        if (-not (Test-Path $logToOpen)) { break }
        try {
            $fs = [System.IO.File]::Open($logToOpen, 'Open', 'ReadWrite', 'None')
            $fs.Close()
            break
        } catch {
            Start-Sleep -Seconds 1
        }
    }
}

New-Item -ItemType Directory -Force -Path $FpsDir | Out-Null
$reqDir = Join-Path $RepoRoot ("organellium-neoforge\" + $GameDir)
if (-not (Test-Path $reqDir)) { New-Item -ItemType Directory -Path $reqDir -Force | Out-Null }

# ============================================================================================
# 2) DESCAPAR EL FPS (imprescindible: con el limite por defecto de 60 fps, una feature de 0,2 ms
#    NO se ve => el FPS se queda en 60 en las dos ramas del A/B => medicion inutil).
#    OJO: se restaura el valor original al terminar (el directorio de juego es compartido con los
#    tests de captura, y no quiero cambiarles el comportamiento).
# ============================================================================================
$OptsPath = Join-Path $reqDir 'options.txt'
$origFramerate = $null
if (Test-Path $OptsPath) {
    $lines = Get-Content $OptsPath
    foreach ($l in $lines) {
        if ($l -match '^framerateLimit:(.*)$') { $origFramerate = $Matches[1] }
    }
    $out = @()
    foreach ($l in $lines) {
        if ($l -match '^framerateLimit:') { $out += 'framerateLimit:0' } else { $out += $l }
    }
    if ($null -eq $origFramerate) { $out += 'framerateLimit:0' }
    if (-not ($out | Where-Object { $_ -match '^enableVsync:' })) { $out += 'enableVsync:false' }
    Set-Content -Path $OptsPath -Value $out -Encoding ASCII
    Write-Host "[INFO] fps_measure: framerateLimit -> 0 (descapado); el original era '$origFramerate'"
} else {
    Write-Host "[WARN] fps_measure: no hay options.txt en $reqDir (el limite de FPS no se pudo tocar)"
}

# ============================================================================================
# 3) LA ESCENA (la MISMA del test de sombra: `LightTestRunner.sendScene`).
# ============================================================================================
$base = 'tp @s 0 106 18 180 18;gamemode spectator;difficulty normal;gamerule doMobSpawning false;fill -10 99 -10 10 109 10 stone;fill -10 100 -10 10 109 10 air;fill 10 99 -10 10 103 10 stone;fill -5 100 0 -5 103 0 stone;setblock 0 100 2 minecraft:torch;time set midnight;gamerule doDaylightCycle false'
$jaula = 'fill -1 100 3 1 100 5 barrier;fill -1 101 3 -1 102 5 barrier;fill 1 101 3 1 102 5 barrier;fill -1 101 5 1 102 5 barrier'
$cmds = "kill @e[type=zombie];$base"
if ($Mobs -le 0) {
    # La escena del test de sombra: 1 zombie encerrado en barriers.
    $cmds += ";$jaula;summon minecraft:zombie 0 101 4"
} else {
    # Una rejilla de zombies en el suelo de la sala (la antorcha los ilumina a todos).
    for ($i = 0; $i -lt $Mobs; $i++) {
        $x = -4 + ($i % 5)
        $z = 3 + [math]::Floor($i / 5)
        $cmds += ";summon minecraft:zombie $x 101 $z"
    }
}
$cam = '0 106 18 180 18'

# ============================================================================================
# 4) EL REQUEST (el modo `screenshot` del autopilot: aplica la escena, asienta y toma UNA foto
#    al final => el cliente sale solo y el log queda con la ventana de medicion completa).
#    `settle` = el calentamiento + la ventana de medicion (en ticks).
# ============================================================================================
$ReqPath = Join-Path $reqDir 'benchmark-request.txt'
$settleTicks = ($Warmup + $Seconds) * 20
$lines = @(
    'mode=screenshot',
    'seed=1024',
    'regen=false',
    "outdir=$(Join-Path $RepoRoot 'build\light-shots')",
    "shot=fps-$Label",
    'daytime=18000',
    'wait=60',
    "settle=$settleTicks",
    'shots=1',
    'shotstep=20',
    'view=8',
    'person=1',
    "cam=$cam",
    "cmds=$cmds"
)
Set-Content -Path $ReqPath -Value $lines -Encoding ASCII

# ============================================================================================
# 5) CORRER EL CLIENTE con el `FrameTimer` encendido (`-Dvulkanmod.perf=true` via el gancho de
#    JVM args del build: `organellium.jvm.extra`).
# ============================================================================================
$flags = @(
    '-Dorganellium.render.backend=vulkan',
    '-Dorganellium.render.dynamicLight=true',
    '-Dorganellium.light.entityShadow=true',
    '-Dorganellium.benchmark.expected=true',
    '-Dorganellium.jvm.extra=-Dvulkanmod.perf=true',
    "-Dorg.gameDir=$($GameDir -replace '\\','/')",
    '-Dorg.world=organellium-bench-1024'
) + $Extra

Write-Host "[INFO] fps_measure: la corrida '$Label' (mobs=$Mobs, ventana=${Seconds}s + ${Warmup}s de calentamiento)"
Write-Host "[INFO] fps_measure: el limite de FPS esta DESCAPADO (framerateLimit:0)"

& "$ScriptRoot\lib\run_gradle_task.ps1" -Task runClient -TimeoutSec $TimeoutSec -ExtraArgs $flags

# ============================================================================================
# 6) RESTAURAR EL `options.txt` (el directorio de juego es compartido).
# ============================================================================================
if ($null -ne $origFramerate) {
    $lines2 = Get-Content $OptsPath
    $out2 = @()
    foreach ($l in $lines2) {
        if ($l -match '^framerateLimit:') { $out2 += "framerateLimit:$origFramerate" } else { $out2 += $l }
    }
    Set-Content -Path $OptsPath -Value $out2 -Encoding ASCII
}

# ============================================================================================
# 7) LEER EL LOG Y RESUMIR.
# ============================================================================================
$logPath = Join-Path $reqDir 'logs\latest.log'
if (-not (Test-Path $logPath)) { Write-Host "[FAIL] no hay log en $logPath"; exit 2 }
Copy-Item $logPath (Join-Path $FpsDir "$Label.log") -Force

$log = Get-Content $logPath
$marker = -1
for ($i = 0; $i -lt $log.Count; $i++) {
    if ($log[$i] -match '\[Shot\] escena aplicada') { $marker = $i }
}
if ($marker -lt 0) {
    Write-Host "[FAIL] no se vio '[Shot] escena aplicada' en el log (la escena no se aplico)"
    exit 2
}
Write-Host "[INFO] fps_measure: la escena se aplico en la linea $marker del log"

$rx = [regex]'Perf: FPS=(?<fps>[0-9.]+)\s+frame=(?<frame>[0-9.]+)ms\s+CPU-render\(wall\)=(?<wall>[0-9.]+)ms\s+CPU-busy=(?<busy>[0-9.]+)ms\s+GPU=(?<gpu>[0-9.]+ms|n/a)'
$samples = @()
foreach ($l in $log[($marker + 1)..($log.Count - 1)]) {
    $m = $rx.Match($l)
    if ($m.Success) {
        $gpu = -1.0
        if ($m.Groups['gpu'].Value -ne 'n/a') { $gpu = [double]($m.Groups['gpu'].Value -replace 'ms','') }
        $samples += [pscustomobject]@{
            fps   = [double]$m.Groups['fps'].Value
            frame = [double]$m.Groups['frame'].Value
            busy  = [double]$m.Groups['busy'].Value
            gpu   = $gpu
        }
    }
}
# Descartar el calentamiento (la luz se hornea y el mundo se asienta: los primeros frames NO
# son representativos).
if ($samples.Count -gt 0) {
    $skip = [math]::Min([math]::Ceiling($Warmup / 2.0), $samples.Count - 1)
    $samples = $samples[$skip..($samples.Count - 1)]
}
if ($samples.Count -eq 0) {
    Write-Host "[FAIL] no hay lineas 'Perf:' en el log (el FrameTimer no arranco: falta -Dvulkanmod.perf=true)"
    exit 2
}

$fpsSorted = @($samples | ForEach-Object { $_.fps } | Sort-Object)
$gpuVals   = @($samples | Where-Object { $_.gpu -ge 0 } | ForEach-Object { $_.gpu })
function Median($arr) {
    if ($arr.Count -eq 0) { return 0 }
    $s = @($arr | Sort-Object)
    $m = [math]::Floor($s.Count / 2)
    if ($s.Count % 2 -eq 1) { return [double]$s[$m] }
    return ([double]$s[$m - 1] + [double]$s[$m]) / 2.0
}
function Mean($arr) {
    if ($arr.Count -eq 0) { return 0 }
    $t = 0.0; foreach ($v in $arr) { $t += [double]$v }; return $t / $arr.Count
}

$fpsMedian = Median $fpsSorted
$gpuMean   = Mean $gpuVals
$obj = [pscustomobject]@{
    label         = $Label
    mobs          = $Mobs
    seconds       = $Seconds
    warmup        = $Warmup
    samples       = $samples.Count
    fpsMedian     = $fpsMedian
    fpsMin        = $fpsSorted[0]
    fpsMax        = $fpsSorted[-1]
    gpuMsMean     = $gpuMean
    gpuMsMedian   = (Median $gpuVals)
    cpuBusyMsMean = (Mean @($samples | ForEach-Object { $_.busy }))
    frameMsMean   = (Mean @($samples | ForEach-Object { $_.frame }))
    extra         = $Extra
}
$obj | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $FpsDir "$Label.json") -Encoding ASCII

Write-Host ""
Write-Host "[RESULT] ==== $Label (mobs=$Mobs, $($samples.Count) muestras de 2 s) ===="
Write-Host ("[RESULT] FPS      : mediana {0:N1}  (min {1:N0} / max {2:N0})" -f $obj.fpsMedian, $obj.fpsMin, $obj.fpsMax)
Write-Host ("[RESULT] GPU/frame: media {0:N3} ms  (mediana {1:N3} ms)" -f $obj.gpuMsMean, $obj.gpuMsMedian)
Write-Host ("[RESULT] CPU-busy : media {0:N3} ms" -f $obj.cpuBusyMsMean)
Write-Host ("[RESULT] frame    : media {0:N3} ms" -f $obj.frameMsMean)
Write-Host ("[RESULT] JSON     => {0}\{1}.json" -f $FpsDir, $Label)
exit 0
