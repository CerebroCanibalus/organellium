# worldgen_supervisor.ps1 - Supervisor de CPU/GPU para el worldgen de Organellium (2026-10-17)
#
# POR QUE EXISTE: el ciclo G0/slice-1/memo dejo un denominador sin medir -- CUANTOS cores trabajan
# mientras los chunks esperan. Ningun instrumento del proyecto lo mide: `parallelism` es un cociente
# de nanos de fase (no uso de CPU, y con las fases async excluyendo su trabajo) y `workerTime` solo
# cubre lo que el motor offloadea. Se midio desde el SO una vez, a mano, y el resultado quedaba
# efimero. Esto lo vuelve repetible: cuantO, cada cuAnto y cOmo.
#
# TRES FUENTES (ninguna requiere tocar el mod):
#   1) jcmd <pid> Thread.print  -> CPU POR HILO con su NOMBRE y ESTADO (cpu=1234.56ms, nid=0x...,
#      RUNNABLE/WAITING/TIMED_WAITING/BLOCKED). Es lo que permite AGRUPAR: server, workers, GC, render.
#   2) JFR (jcmd <pid> JFR.start) -> los STACKS: donde se va la CPU (jdk.ExecutionSample) y de que se
#      espera (jdk.ThreadPark / jdk.JavaMonitorEnter). Se engancha a un JVM YA CORRIENDO.
#   3) nvidia-smi -> GPU: utilization, memoria, potencia y memoria por proceso.
#
# USO:
#   powershell -NoProfile -File scripts\worldgen_supervisor.ps1                 # auto-detecta el JVM del juego
#   powershell -NoProfile -File scripts\worldgen_supervisor.ps1 -IntervalMs 1000 -ThreadEverySec 5
#   powershell -NoProfile -File scripts\worldgen_supervisor.ps1 -Jfr             # ademas graba JFR
#   powershell -NoProfile -File scripts\worldgen_supervisor.ps1 -Pid 1234 -MaxSec 120
#
# SALIDA: build\supervisor\<timestamp>\  con samples.csv (serie), threads.csv (por hilo) y
# summary.txt (tabla por grupo + GPU). ASCII puro en codigo; los nombres de hilo son de Java.

param(
    [int]    $Pid_ = 0,
    [int]    $IntervalMs = 1000,
    [int]    $ThreadEverySec = 5,
    [int]    $MaxSec = 0,                # 0 = hasta que el JVM muera
    [switch] $Jfr,
    [int]    $JfrDurationSec = 300,
    [string] $OutDir = ""
)

$ErrorActionPreference = "Continue"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$cores = [Environment]::ProcessorCount

function Write-Line([string]$s) { Write-Host $s }

# ==== localizar el JVM del juego ================================================================
# El JVM del juego lleva los flags -Dorganellium.* en su linea de comandos; el daemon de Gradle no.
function Find-GameJvm {
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match 'organellium\.' -and $_.CommandLine -notmatch 'GradleDaemon' } |
        Select-Object -First 1
}

# jcmd/jfr se derivan del propio ejecutable del JVM (a prueba de JAVA_HOME raro).
function Tool-Path([string]$cmdLine, [string]$tool) {
    $m = [regex]::Match($cmdLine, '^"([^"]*java\.exe)"')
    if (-not $m.Success) { $m = [regex]::Match($cmdLine, '^(\S*java\.exe)') }
    if (-not $m.Success) { return $null }
    $p = Join-Path (Split-Path -Parent $m.Groups[1].Value) ($tool + ".exe")
    if (Test-Path $p) { return $p }
    return $null
}

# ==== parser de Thread.print ====================================================================
# Linea tipica (JDK 21, OJO: nid en DECIMAL; los JDK viejos lo imprimian en hex):
#   "Render thread" #1 [1692] prio=10 os_prio=2 cpu=14796.88ms elapsed=37.48s tid=0x0000... nid=1692 runnable
# Se extrae: nombre, cpu_ms, nid (tid NATIVO -> enlaza con el hilo del SO), y el estado de la linea.
function Parse-ThreadDump([string[]]$lines) {
    $out = New-Object System.Collections.Generic.List[object]
    $cur = $null
    foreach ($ln in $lines) {
        $m = [regex]::Match($ln, '^\s*"([^"]+)"\s+#\d+\s+\[(\d+)\].*?cpu=([0-9.]+)ms.*?nid=(\d+)')
        if ($m.Success) {
            if ($cur) { $out.Add($cur) }
            $cur = [pscustomobject]@{
                name = $m.Groups[1].Value
                osTid = $m.Groups[2].Value
                cpuMs = [double]$m.Groups[3].Value
                nid = $m.Groups[4].Value
                state = ""
            }
            continue
        }
        if ($cur -and $ln -match '^\s*java\.lang\.Thread\.State:\s*(\S+)') { $cur.state = $Matches[1] }
    }
    if ($cur) { $out.Add($cur) }
    return $out
}

# Grupo funcional de un hilo de Minecraft/Organellium. Es lo que hace legible la atribucion.
function Thread-Group([string]$name) {
    if ($name -match '^Server thread')            { return "server" }
    if ($name -match '^Render thread')            { return "render" }
    if ($name -match '^organellium-')             { return "organellium-pool" }
    if ($name -match '^Worker-Main')              { return "vanilla-workers" }
    if ($name -match '^Worker-')                  { return "workers*" }
    if ($name -match '^GC|^G1|^ZGC|^Sweeper|^Refine|^Concurrent') { return "gc" }
    if ($name -match 'Compiler|^C1|^C2|^JIT')     { return "jit" }
    if ($name -match '^Netty|^nioEventLoop|^IO-') { return "net-io" }
    if ($name -match 'Signal Dispatcher|Reference Handler|Finalizer|Common-Cleaner|Attach Listener') { return "jvm-housekeeping" }
    return "otros"
}

function Gpu-Sample {
    if (-not (Get-Command nvidia-smi -ErrorAction SilentlyContinue)) { return $null }
    $q = & nvidia-smi --query-gpu=utilization.gpu,utilization.memory,memory.used,power.draw,temperature.gpu --format=csv,noheader,nounits 2>$null
    if (-not $q) { return $null }
    $f = ($q | Select-Object -First 1) -split ','
    if ($f.Count -lt 5) { return $null }
    $apps = & nvidia-smi --query-compute-apps=pid,used_memory --format=csv,noheader,nounits 2>$null
    return [pscustomobject]@{
        gpuUtil = [double]$f[0].Trim()
        memUtil = [double]$f[1].Trim()
        memUsed = [double]$f[2].Trim()
        power   = [double]$f[3].Trim()
        temp    = [double]$f[4].Trim()
        apps    = (($apps | Where-Object { $_ }) -join ' | ')
    }
}

# ==== arranque ==================================================================================
$proc = if ($Pid_ -gt 0) { Get-CimInstance Win32_Process -Filter "ProcessId=$Pid_" } else { $null }
if (-not $proc) { $proc = Find-GameJvm }
if (-not $proc) {
    Write-Line "  [ERROR] no hay JVM del juego. Lanza el worldgen primero (organellium ab / run)."
    exit 1
}
$gamePid = $proc.ProcessId
$jcmd = Tool-Path $proc.CommandLine "jcmd"
$psProc = Get-Process -Id $gamePid -ErrorAction Stop

if (-not $OutDir) { $OutDir = Join-Path $RepoRoot ("build\supervisor\" + (Get-Date -Format "yyyyMMdd_HHmmss")) }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$csv = Join-Path $OutDir "samples.csv"
$csvTh = Join-Path $OutDir "threads.csv"
$csvSum = Join-Path $OutDir "summary.txt"

Write-Line "=== worldgen_supervisor ==="
Write-Line ("  JVM del juego: PID {0}  | cores logicos: {1}  | intervalo: {2}ms  | hilos cada: {3}s" -f $gamePid, $cores, $IntervalMs, $ThreadEverySec)
Write-Line ("  jcmd: {0}" -f $(if ($jcmd) { $jcmd } else { "NO ENCONTRADO (sin atribucion por hilo)" }))
Write-Line ("  salida: {0}" -f $OutDir)

$jfrFile = $null
if ($Jfr -and $jcmd) {
    $jfrFile = Join-Path $OutDir "worldgen.jfr"
    & $jcmd $gamePid "JFR.start" ("name=wg,duration={0}s,filename={1},settings=profile" -f $JfrDurationSec, $jfrFile) 2>&1 | ForEach-Object { Write-Line ("  [JFR] " + $_) }
}

"t,sec,procCores,procCpuSec,rssMB,threads,gpuUtil,memUtil,gpuMemMB,power,temp,markers" | Set-Content $csv
"t,sec,thread,nid,group,state,cpuMs,deltaCpuMs,deltaCores" | Set-Content $csvTh

# ==== bucle principal ===========================================================================
$t0 = Get-Date
$lastCpu = $psProc.TotalProcessorTime.TotalSeconds
$lastT = Get-Date
$prevThreads = @{}
$nextThreadDump = 0.0
$markers = @()
$rows = 0
$threadRows = 0

while ($true) {
    $elapsed = ((Get-Date) - $t0).TotalSeconds
    if ($MaxSec -gt 0 -and $elapsed -gt $MaxSec) { break }
    if (-not (Get-Process -Id $gamePid -ErrorAction SilentlyContinue)) { Write-Line "  [fin] el JVM murio."; break }

    Start-Sleep -Milliseconds $IntervalMs
    $psProc.Refresh()
    $now = Get-Date
    $cpu = $psProc.TotalProcessorTime.TotalSeconds
    $dw = ($now - $lastT).TotalSeconds
    $dc = $cpu - $lastCpu
    $coresUsed = if ($dw -gt 0) { $dc / $dw } else { 0 }
    $lastCpu = $cpu; $lastT = $now

    $nThreads = ($psProc.Threads | Measure-Object).Count
    $g = Gpu-Sample

    # marcadores del log del juego: da el "cada cuanto" en el eje de fases.
    $fresh = @()
    $logDir = Join-Path $RepoRoot "build\ab"
    if (Test-Path $logDir) {
        $lg = Get-ChildItem $logDir -Directory -ErrorAction SilentlyContinue |
              Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($lg) {
            $cf = Get-ChildItem $lg.FullName -Filter "config_*.log" -ErrorAction SilentlyContinue
            if ($cf) {
                $hits = Select-String -Path ($cf | ForEach-Object { $_.FullName }) -Pattern '\[Pregen\] (START|DONE)|\[StepWork\]|\[MixinGate\]' -ErrorAction SilentlyContinue
                foreach ($h in $hits) { if ($markers -notcontains $h.Line.Trim()) { $markers += $h.Line.Trim(); $fresh += $h.Line.Trim() } }
            }
        }
    }

    $mk = (($fresh | ForEach-Object { ($_ -split '\] ')[-1] }) -join ' ; ')
    $gpuU = if ($g) { $g.gpuUtil } else { "" }
    $memU = if ($g) { $g.memUtil } else { "" }
    $gMem = if ($g) { $g.memUsed } else { "" }
    $pw   = if ($g) { $g.power } else { "" }
    $tp   = if ($g) { $g.temp } else { "" }
    ("{0},{1:N1},{2:N3},{3:N1},{4:N1},{5},{6},{7},{8},{9},{10},{11}" -f
        (Get-Date -Format "HH:mm:ss"), $elapsed, $coresUsed, $cpu, ($psProc.WorkingSet64/1MB), $nThreads,
        $gpuU, $memU, $gMem, $pw, $tp, ($mk -replace ',',';')) | Add-Content $csv
    $rows++

    $gpuTxt = if ($g) { ("GPU {0,3:N0}%  mem {1,5:N0}MB  {2,5:N0}W  {3,2:N0}C" -f $g.gpuUtil, $g.memUsed, $g.power, $g.temp) } else { "GPU n/a" }
    $live = ("  t+{0,4:N0}s  CPU {1,5:N2} cores ({2,5:N1}%)  RSS {3,5:N0}MB  hilos {4}  {5}{6}" -f
        $elapsed, $coresUsed, ($coresUsed / $cores * 100), ($psProc.WorkingSet64/1MB), $nThreads, $gpuTxt,
        $(if ($fresh.Count) { "   << " + $mk } else { "" }))
    Write-Line $live

    # ---- atribucion por HILO (jcmd) ------------------------------------------------------------
    if ($jcmd -and $elapsed -ge $nextThreadDump) {
        $nextThreadDump = $elapsed + $ThreadEverySec
        $dump = & $jcmd $gamePid "Thread.print" 2>$null
        $parsed = Parse-ThreadDump $dump
        foreach ($th in $parsed) {
            $d = 0.0
            if ($prevThreads.ContainsKey($th.nid)) { $d = $th.cpuMs - $prevThreads[$th.nid] }
            $prevThreads[$th.nid] = $th.cpuMs
            $dcCores = if ($ThreadEverySec -gt 0) { ($d / 1000.0) / $ThreadEverySec } else { 0 }
            ("{0},{1:N1},{2},{3},{4},{5},{6:N1},{7:N1},{8:N3}" -f
                (Get-Date -Format "HH:mm:ss"), $elapsed, $th.name, $th.nid, (Thread-Group $th.name),
                $th.state, $th.cpuMs, $d, $dcCores) | Add-Content $csvTh
            $threadRows++
        }
    }
}

# ==== resumen ===================================================================================
$S = Get-Content $csv | Where-Object { $_ -notmatch '^t,' } | ForEach-Object {
    $p = $_ -split ','
    [pscustomobject]@{ sec=[double]$p[1]; cores=[double]$p[2]; gpu=$(if ($p[6]) {[double]$p[6]} else {$null}); rss=[double]$p[4]; th=[int]$p[5] }
}
$avg = if ($S.Count -gt 0) { ($S | Measure-Object cores -Average).Average } else { 0 }
$mx  = if ($S.Count -gt 0) { ($S | Measure-Object cores -Maximum).Maximum } else { 0 }
$gAvg = if (($S | Where-Object { $null -ne $_.gpu }).Count -gt 0) { ($S | Where-Object { $null -ne $_.gpu } | Measure-Object gpu -Average).Average } else { $null }

$TG = Get-Content $csvTh | Where-Object { $_ -notmatch '^t,' } | ForEach-Object {
    $p = $_ -split ','
    [pscustomobject]@{ group=$p[4]; name=$p[2]; cores=[double]$p[8]; state=$p[5] }
}
$byGroup = $TG | Group-Object group | ForEach-Object {
    [pscustomobject]@{
        group = $_.Name
        cpuCores = [Math]::Round((($_.Group | Measure-Object cores -Average).Average), 3)
        threads = ($_.Group | Select-Object -ExpandProperty name -Unique | Measure-Object).Count
        states = (($_.Group | Group-Object state | ForEach-Object { $_.Name + ":" + $_.Count }) -join " ")
    }
} | Sort-Object cpuCores -Descending

$lines = @()
$lines += "=== worldgen_supervisor - resumen ==="
$lines += ("muestras: {0}  | intervalo: {1}ms  | ventana: {2:N0}s  | cores logicos: {3}" -f $rows, $IntervalMs, (($S | Measure-Object sec -Maximum).Maximum), $cores)
$lines += ""
$lines += "--- CPU del proceso (JVM del juego) ---"
$lines += ("  media: {0:N2} cores de {1}  ({2:N1}%)   |   max: {3:N2} cores" -f $avg, $cores, ($avg/$cores*100), $mx)
$lines += ""
if ($gAvg -ne $null) {
    $lines += "--- GPU (nvidia-smi) ---"
    $lines += ("  utilizacion media: {0:N1}%   |   memoria GPU al final: {1:N0}MB" -f $gAvg, ((Get-Content $csv | Select-Object -Last 1) -split ',')[8])
    $lines += ""
}
$lines += "--- CPU por GRUPO de hilo (atribucion via jcmd Thread.print) ---"
$lines += ("  {0,-20} {1,10} {2,8}   {3}" -f "grupo", "cores", "hilos", "estados")
foreach ($r in $byGroup) { $lines += ("  {0,-20} {1,10:N3} {2,8}   {3}" -f $r.group, $r.cpuCores, $r.threads, $r.states) }
$lines += ""
if ($jfrFile) {
    $lines += "--- JFR ---"
    $lines += ("  archivo: {0}" -f $jfrFile)
    $lines += "  para el 'como': jfr summary <archivo>"
    $lines += "                  jfr print --events jdk.ExecutionSample,jdk.ThreadPark,jdk.JavaMonitorEnter --stack-depth 12 <archivo>"
}
$lines | Set-Content $csvSum
$lines | ForEach-Object { Write-Line $_ }
Write-Line ""
Write-Line ("  series: {0}" -f $csv)
Write-Line ("          {0}" -f $csvTh)
Write-Line ("  resumen: {0}" -f $csvSum)
