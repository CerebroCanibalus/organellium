# [DELTA] Organellium (2026-10-26) - Module: scripts
# MONITOR DE CPU Y GPU POR PROCESO, PARA LAS CORRIDAS.
#
# POR QUE EXISTE: la tanda `concurrencia` se tiro entera porque el device lo tenia otro proceso
# (el General jugando): `nvidia-smi` al 99,6 % con Minecraft al 2-3 % de CPU. Sin medir el proceso
# DEL JUEGO no se puede distinguir "el coral espera un candado" de "la GPU es de otro".
#
# QUE MIDE (todo por PID, no global):
#   cpu_pct    CPU del proceso normalizado a la MAQUINA (como el Administrador de tareas):
#              delta(TotalProcessorTime) / (dt * nucleos) * 100
#   cpu_cores  lo mismo en nucleos ocupados (util para Little: cuantos nucleos pide el juego)
#   gpu_pct    suma de motores del proceso (cap 100), como el Administrador de tareas
#   gpu_3d     solo el motor 3D (el que usa el renderer; separa render de compute)
#   vram_mb    memoria dedicada del proceso
#
# NO usa `Get-Counter`: los nombres de contador estan TRADUCIDOS en Windows no-ingles y el script
# moriria en silencio. Las clases WMI/CIM (`Win32_PerfFormattedData_...`) no se traducen.
#
# USO:
#   # acompanando a una corrida (busca el java del juego por marcador):
#   .\scripts\monitor_proceso.ps1 -Marcador concurrencia_B -Salida build\_mon_b.csv
#   # o contra un PID concreto durante N segundos:
#   .\scripts\monitor_proceso.ps1 -Proceso 1234 -Segundos 120 -Salida build\_mon.csv

param(
    [int]$Proceso = 0,
    [string]$Marcador = "",
    [string]$Salida = "build\_monitor.csv",
    [int]$Segundos = 0,
    [int]$Intervalo = 1,
    # Descarta los primeros N muestreos de la media (carga de mundo, compilacion de shaders).
    [int]$Calentamiento = 5
)

$ErrorActionPreference = "Stop"

# [DELTA] (2026-10-28) el diagnostico de seleccion tambien va a fichero: si el monitor elige mal,
# el motivo tiene que quedar. (o_-)
$script:diagRuta = "build\_mon_diag.txt"
function mon-diag { param([string]$t)
    $linea = "[mon] $t"
    Write-Host $linea
    try {
        $d = Split-Path -Parent $script:diagRuta
        if ($d -and -not (Test-Path $d)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
        Add-Content -Path $script:diagRuta -Value $linea -Encoding ASCII
    } catch { }
}
$nucleos = [Environment]::ProcessorCount

function Probar-Consumo {
    # El juego consume CPU; un lanzador/worker ocioso no. Devuelve el primer PID que la mueva.
    param($candidatos)
    foreach ($c in $candidatos) {
        $p1 = Get-Process -Id $c.ProcessId -ErrorAction SilentlyContinue
        if (-not $p1) { continue }
        $antes = $p1.TotalProcessorTime
        Start-Sleep -Milliseconds 700
        $p2 = Get-Process -Id $c.ProcessId -ErrorAction SilentlyContinue
        if (-not $p2) { continue }
        $movido = ($p2.TotalProcessorTime - $antes).TotalSeconds
        mon-diag ("  pid {0} ({1}MB): +{2:N2}s CPU en 0.7s" -f $c.ProcessId,
            [math]::Round($c.WorkingSetSize / 1MB), $movido)
        if ($movido -gt 0.05) { return $c.ProcessId }
    }
    return 0
}

function Buscar-Proceso {
    param([string]$patron)
    # [DELTA] (2026-10-28) SELECCION EN CASCADA + PRUEBA VIVA.
    #
    # Medido hoy: el monitor midio 0,01-0,03 % de CPU durante corridas que generaban 441 chunks en
    # 8 s, con GPU 0 % y VRAM 0 MB: estaba midiendo un proceso OCIOSO. El marcador no basta
    # (el lanzador/worker de Gradle puede llevarlo, o el juego no llevarlo en su cmdline: los -D
    # viajan en un ARGFILE @...txt).
    #
    # Cascada:
    #   1. java con VENTANA "Minecraft" (solo el juego abre ventana; el lanzador no).
    #   2. java cuyo cmdline lleva el marcador de la corrida.
    #   3. todos los java.exe.
    # En cada nivel se elige por CONSUMO REAL de CPU (0.7 s de prueba), no por tamano ni por nombre.
    $todos = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'")
    mon-diag ("java.exe vivos: {0}" -f $todos.Count)
    if ($todos.Count -eq 0) { return 0 }

    $conVentana = @($todos | Where-Object {
        $pr = Get-Process -Id $_.ProcessId -ErrorAction SilentlyContinue
        $pr -and $pr.MainWindowTitle -and $pr.MainWindowTitle -like "*Minecraft*"
    })
    $conMarcador = @($todos | Where-Object { $_.CommandLine -and $_.CommandLine -like "*$patron*" })

    foreach ($nivel in @(
            @{ nombre = "ventana Minecraft"; lista = $conVentana },
            @{ nombre = "marcador $patron"; lista = $conMarcador },
            @{ nombre = "todos los java"; lista = $todos })) {
        $lista = @($nivel.lista | Sort-Object -Property WorkingSetSize -Descending)
        if ($lista.Count -eq 0) { continue }
        mon-diag ("nivel '{0}': {1} candidato(s)" -f $nivel.nombre, $lista.Count)
        $pid_ = Probar-Consumo -candidatos $lista
        if ($pid_ -ne 0) {
            mon-diag ("ELEGIDO pid {0} por nivel '{1}'" -f $pid_, $nivel.nombre)
            return $pid_
        }
    }
    mon-diag "AVISO: ningun java consumio CPU; devuelvo el de mayor memoria (puede mentir)."
    return ($todos | Sort-Object -Property WorkingSetSize -Descending | Select-Object -First 1).ProcessId
}

function Leer-Gpu {
    param([int]$pid_)
    $suma = 0.0
    $tresD = 0.0
    $vram = 0.0
    try {
        # El -Filter WQL evita traerse TODAS las instancias del sistema (300 ms vs 400+ y mucha
        # menos basura en el recolector); la memoria dedicada ya viene filtrada en 13 ms.
        $motores = Get-CimInstance Win32_PerfFormattedData_GPUPerformanceCounters_GPUEngine `
            -Filter "Name LIKE '%pid_${pid_}_%'" -ErrorAction Stop
        foreach ($m in $motores) {
            $u = [double]$m.UtilizationPercentage
            $suma += $u
            if ($m.Name -like "*engtype_3D*") { $tresD += $u }
        }
        $mem = Get-CimInstance Win32_PerfFormattedData_GPUPerformanceCounters_GPUProcessMemory `
            -Filter "Name LIKE '%pid_${pid_}_%'" -ErrorAction SilentlyContinue
        foreach ($m in $mem) { $vram += [double]$m.DedicatedUsage }
    } catch {
        return @(-1.0, -1.0, -1.0)
    }
    if ($suma -gt 100.0) { $suma = 100.0 }
    return @([math]::Round($suma, 1), [math]::Round($tresD, 1), [math]::Round($vram / 1MB, 0))
}

if ($Proceso -eq 0) {
    if ($Marcador -eq "") { $Marcador = "fml.modFolders" }
    # [DELTA] (2026-10-28) La ventana del juego es el criterio FUERTE: el lanzador de Gradle tambien
    # es un java.exe y tambien consume CPU (mientras compila), pero NO abre ventana. El juego si.
    # Medido: con el marcador se eligio un java de 56 MB con 0,92 s de CPU en 0,7 s (el lanzador) y
    # el CSV salio a 0,05 % porque ese proceso se queda ocioso en cuanto arranca el juego.
    mon-diag "esperando la VENTANA del juego (hasta 90 s)..."
    $porVentana = 0
    for ($i = 0; $i -lt 180; $i++) {
        $c = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object {
            $pr = Get-Process -Id $_.ProcessId -ErrorAction SilentlyContinue
            $pr -and $pr.MainWindowTitle -and $pr.MainWindowTitle -like "*Minecraft*"
        })
        if ($c.Count -gt 0) {
            $porVentana = ($c | Sort-Object -Property WorkingSetSize -Descending |
                Select-Object -First 1).ProcessId
            break
        }
        Start-Sleep -Milliseconds 500
    }
    if ($porVentana -ne 0) {
        $Proceso = $porVentana
        mon-diag "ELEGIDO pid $Proceso por VENTANA Minecraft"
    } else {
        mon-diag "sin ventana (servidor dedicado?): cascada por marcador/prueba viva"
        for ($i = 0; $i -lt 300; $i++) {
            $Proceso = Buscar-Proceso -patron $Marcador
            if ($Proceso -ne 0) { break }
            Start-Sleep -Milliseconds 500
        }
    }
    if ($Proceso -eq 0) {
        Write-Host "[mon] no aparecio ningun proceso; nada que medir."
        exit 1
    }
}

Write-Host "[mon] midiendo PID $Proceso cada $Intervalo s (nucleos=$nucleos)"
$dir = Split-Path -Parent $Salida
if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
"t,pid,cpu_pct,cpu_cores,gpu_pct,gpu_3d,vram_mb" | Set-Content -Path $Salida -Encoding ASCII

$proc = Get-Process -Id $Proceso -ErrorAction SilentlyContinue
if (-not $proc) { Write-Host "[mon] el PID no existe."; exit 1 }

# CALENTAMIENTO DEL PROVEEDOR: la primera consulta a la clase de motores GPU tarda segundos (el
# proveedor WMI se inicializa). Si no se hace aqui, se come las primeras muestras y falsea la media.
[void](Leer-Gpu -pid_ $Proceso)

$tPrev = $proc.TotalProcessorTime
$tPrevReloj = Get-Date
$t0 = Get-Date
$filas = New-Object System.Collections.ArrayList

while ($true) {
    Start-Sleep -Seconds $Intervalo
    $p = Get-Process -Id $Proceso -ErrorAction SilentlyContinue
    if (-not $p) { break }
    $ahora = Get-Date
    $tAct = $p.TotalProcessorTime
    $dt = ($ahora - $tPrevReloj).TotalSeconds
    if ($dt -le 0) { continue }
    $cores = ($tAct - $tPrev).TotalSeconds / $dt
    $cpuPct = [math]::Round(100.0 * $cores / $nucleos, 1)
    $tPrev = $tAct
    $tPrevReloj = $ahora

    $g = Leer-Gpu -pid_ $Proceso
    $t = [math]::Round(($ahora - $t0).TotalSeconds, 0)
    $fila = [pscustomobject]@{
        t = $t; pid = $Proceso; cpu_pct = $cpuPct
        cpu_cores = [math]::Round($cores, 2)
        gpu_pct = $g[0]; gpu_3d = $g[1]; vram_mb = $g[2]
    }
    [void]$filas.Add($fila)
    "$t,$Proceso,$($fila.cpu_pct),$($fila.cpu_cores),$($fila.gpu_pct),$($fila.gpu_3d),$($fila.vram_mb)" |
        Add-Content -Path $Salida -Encoding ASCII

    if ($Segundos -gt 0 -and $t -ge $Segundos) { break }
}

# ---------------- resumen ----------------
function Resumen {
    param($valores, [string]$nombre, [string]$unidad)
    $v = @($valores | Where-Object { $_ -ge 0 })
    if ($v.Count -eq 0) { return ("  {0,-10} sin datos" -f $nombre) }
    $med = ($v | Measure-Object -Average).Average
    $mn = ($v | Measure-Object -Minimum).Minimum
    $mx = ($v | Measure-Object -Maximum).Maximum
    return ("  {0,-10} media={1,6:N1}{2}  min={3,6:N1}  max={4,6:N1}" -f $nombre, $med, $unidad, $mn, $mx)
}

$todas = @($filas)
$estable = if ($todas.Count -gt $Calentamiento) { @($todas | Select-Object -Skip $Calentamiento) } else { @() }

Write-Host ""
Write-Host "[mon] ===== RESUMEN ($($todas.Count) muestras, $([math]::Round((Get-Date).Subtract($t0).TotalSeconds,0)) s) ====="
if ($estable.Count -ge 3) {
    Write-Host "[mon] -- ESTABLE (descartadas las primeras $Calentamiento muestras) --"
    Write-Host (Resumen ($estable | ForEach-Object { [double]$_.cpu_pct }) "CPU%" "%")
    Write-Host (Resumen ($estable | ForEach-Object { [double]$_.cpu_cores }) "cores" "")
    Write-Host (Resumen ($estable | ForEach-Object { [double]$_.gpu_pct }) "GPU%" "%")
    Write-Host (Resumen ($estable | ForEach-Object { [double]$_.gpu_3d }) "GPU-3D%" "%")
    Write-Host (Resumen ($estable | ForEach-Object { [double]$_.vram_mb }) "VRAM" "MB")
    $bajos = @($estable | Where-Object { [double]$_.gpu_pct -lt 5 }).Count
    $pctBajos = [math]::Round(100.0 * $bajos / $estable.Count, 0)
    Write-Host ("  {0,-10} {1}% de las muestras con GPU < 5 %" -f "ociosidad", $pctBajos)
} else {
    Write-Host "[mon] -- TODAS --"
    Write-Host (Resumen ($todas | ForEach-Object { [double]$_.cpu_pct }) "CPU%" "%")
    Write-Host (Resumen ($todas | ForEach-Object { [double]$_.gpu_pct }) "GPU%" "%")
}
Write-Host "[mon] CSV: $Salida"
