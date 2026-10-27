# thread_attribution.ps1 - atribucion de CPU por ROL de hilo, en una VENTANA de tiempo.
#
# POR QUE EXISTE (2026-10-17): el "82% de CPU" del pregen resulto ser una mezcla (JIT + cliente +
# pool + luz) y no se podia afirmar cuanto era worldgen. Un `Thread.print` da CPU ACUMULADA desde el
# arranque del JVM -> no atribuye la ventana. La solucion barata y sin JFR: **DOS dumps separados N
# segundos y diff por hilo**. Esto es el mismo truco de deltas aplicado por hilo.
#
# LANDMINE MEDIDO (y por eso el regex esta asi): en JDK 21 `Thread.print` imprime **nid=1692 en
# DECIMAL** (los JDK viejos lo imprimian en hex) -> un regex con `0x` da **0 hilos parseados** y el
# script seguia como si nada. Aca el parseo se VALIDA (si no ve hilos, GRITA y muestra lineas crudas).
#
# USO:
#   powershell -NoProfile -File scripts\thread_attribution.ps1                     # auto-detecta el juego
#   powershell -NoProfile -File scripts\thread_attribution.ps1 -WindowSec 14
#   powershell -NoProfile -File scripts\thread_attribution.ps1 -Pid_ 1234
#
# SALE (stdout): cores del PROCESO en la ventana (fuente: el SO) | cores sumados por HILO |
# tabla por ROL estable (jit / gc-jvm / cliente-server-io / pool-tareas / otros) | top del pool.
# La comparacion proceso-vs-hilos es el control: si no cierran, el parseo tiene un agujero.

param(
    [int] $WindowSec = 14,
    [int] $Pid_ = 0,
    [string] $JdkBin = ""
)

$ErrorActionPreference = "Continue"
$cores = [Environment]::ProcessorCount

function Resolve-JdkBin {
    param([string]$Explicit)
    if ($Explicit -and (Test-Path (Join-Path $Explicit "jcmd.exe"))) { return $Explicit }
    foreach ($j in (Get-ChildItem "$env:USERPROFILE\.gradle\jdks" -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)) {
        $b = Join-Path $j.FullName "bin"
        if (Test-Path (Join-Path $b "jcmd.exe")) { return $b }
    }
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\jcmd.exe"))) { return (Join-Path $env:JAVA_HOME "bin") }
    return $null
}

# nid en DECIMAL (JDK 21). [os_tid] en corchetes es el mismo numero.
function Parse-Threads([string]$text) {
    $h = @{}
    foreach ($ln in ($text -split '\r?\n')) {
        $m = [regex]::Match($ln, '^\s*"([^"]+)"\s+#\d+\s+\[(\d+)\].*?cpu=([0-9.]+)ms.*?nid=(\d+)')
        if ($m.Success) {
            $h[$m.Groups[4].Value] = [pscustomobject]@{
                name = $m.Groups[1].Value; osTid = $m.Groups[2].Value; cpu = [double]$m.Groups[3].Value
            }
        }
    }
    return $h
}

# Roles ESTABLES: los jit/gc/render no cambian de nombre. Los del pool SI (se renombran por tarea
# -> van a UN bucket, porque el nombre puntual seria otro proxy). TODO nombre de tarea que aparezca
# y no este en la lista cae en 'otros', y 'otros' SIEMPRE se imprime con sus top nombres: asi el
# proximo nombre no clasificado (ej. `init_biomes`, que hoy cayeron 2.5 cores ahi) se ve al toque.
function Get-Role([string]$n) {
    if ($n -match 'Compiler') { return 'jit' }
    if ($n -match '^(GC|G1|Sweeper|Refine|Reference|Finalizer|Common-Cleaner|Cleaner|Signal|Attach|DestroyJavaVM|VM )') { return 'gc/jvm' }
    if ($n -match 'Render|Netty|nioEvent|^IO-|^Server thread|^main$') { return 'cliente/server/io' }
    if ($n -match '^(Worker-Main|worldgen|light|init_biomes|wgen_|protochunk|chunk|spawn|carvers|features|surface|noise|organellium|Cytoplasm|ribosome|FastNoise|net\.minecraft)') { return 'pool-tareas' }
    return 'otros'
}

$jdkBin = Resolve-JdkBin $JdkBin
if (-not $jdkBin) { Write-Host "  [ERROR FATAL] no encontre jcmd.exe (~/.gradle/jdks o JAVA_HOME). Aborto sin medir."; exit 1 }
$jcmd = Join-Path $jdkBin "jcmd.exe"
Write-Host ("  jcmd: {0}   cores logicos: {1}   ventana: {2}s" -f $jdkBin, $cores, $WindowSec)

# --- identificar el JVM del juego (el que MAS CPU quema: leccion del PID equivocado) ------------
function Snap { $h = @{}; Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { $h[[int]$_.Id] = $_.TotalProcessorTime.TotalSeconds }; return $h }
$gamePid = $Pid_
if ($gamePid -le 0) {
    $a = Snap; Start-Sleep -Seconds 2; $b = Snap; $best = -1
    foreach ($k in $b.Keys) { if ($a.ContainsKey($k)) { $dv = $b[$k] - $a[$k]; if ($dv -gt $best) { $best = $dv; $gamePid = $k } } }
    if ($gamePid -le 0) { Write-Host "  [ERROR] no hay JVM java con CPU. Lanza el worldgen primero."; exit 1 }
    Write-Host ("  juego: PID {0} (+{1:N2}s CPU en 2s)" -f $gamePid, $best)
}
if (-not (Get-Process -Id $gamePid -ErrorAction SilentlyContinue)) { Write-Host "  [ERROR] PID $gamePid no existe."; exit 1 }

# --- la ventana --------------------------------------------------------------------------------
$cpu1 = (Get-Process -Id $gamePid).TotalProcessorTime.TotalSeconds
$tp1 = (& $jcmd $gamePid "Thread.print" 2>&1 | Out-String)
$tA = Get-Date
Start-Sleep -Seconds $WindowSec
if (-not (Get-Process -Id $gamePid -ErrorAction SilentlyContinue)) {
    Write-Host "  [ERROR FATAL] el JVM $gamePid murio durante la ventana. NO hay medida (y no invento una)."
    exit 1
}
$tp2 = (& $jcmd $gamePid "Thread.print" 2>&1 | Out-String)
$tB = Get-Date
$cpu2 = (Get-Process -Id $gamePid).TotalProcessorTime.TotalSeconds
$wall = ($tB - $tA).TotalSeconds
if ($wall -le 0 -or ($cpu2 - $cpu1) -lt 0) {
    Write-Host ("  [ERROR FATAL] ventana invalida (wall={0:N1}s, dCPU={1:N1}s). NO reporto numeros." -f $wall, ($cpu2 - $cpu1))
    exit 1
}

$h1 = Parse-Threads $tp1
$h2 = Parse-Threads $tp2
if ($h1.Count -lt 5 -or $h2.Count -lt 5) {
    Write-Host ("  [ERROR FATAL] el parser no ve hilos (dump1={0}, dump2={1}). El formato cambio." -f $h1.Count, $h2.Count)
    Write-Host "  --- lineas crudas con cpu= (para ver el formato real) ---"
    ($tp1 -split '\r?\n') | Select-String -Pattern 'cpu=' | Select-Object -First 3 | ForEach-Object { Write-Host ("  |" + $_.Line.TrimEnd()) }
    exit 1
}

$procCores = ($cpu2 - $cpu1) / $wall
$byRole = @{}
$unmatched = 0
$unmatchedCpuMs = 0.0
foreach ($nid in $h2.Keys) {
    if (-not $h1.ContainsKey($nid)) {                       # nacio dentro de la ventana
        $unmatched++
        $unmatchedCpuMs += $h2[$nid].cpu                 # su CPU acumulada: cota inferior de lo perdido
        continue
    }
    $d = $h2[$nid].cpu - $h1[$nid].cpu
    if ($d -le 0) { continue }
    $r = Get-Role $h2[$nid].name
    if ($byRole.ContainsKey($r)) { $byRole[$r] += $d } else { $byRole[$r] = $d }
}
$died = @($h1.Keys | Where-Object { -not $h2.ContainsKey($_) }).Count
$sumCpu = ($byRole.Values | Measure-Object -Sum).Sum
$sumCores = $sumCpu / 1000.0 / $wall

Write-Host ""
Write-Host "=== ATRIBUCION EN LA VENTANA ==="
Write-Host ("  PROCESO (SO):   {0,5:N2} cores de {1}  ({2:N1}%)" -f $procCores, $cores, (100.0 * $procCores / $cores))
Write-Host ("  SUMA DE HILOS:  {0,5:N2} cores" -f $sumCores)
Write-Host ("  hilos nacidos DENTRO de la ventana: {0}  (CPU acumulada {1:N0} ms = cota de lo que el diff NO ve)" -f $unmatched, $unmatchedCpuMs)
Write-Host ("  hilos muertos DENTRO de la ventana: {0}" -f $died)
$gap = $procCores - $sumCores
if ($procCores -gt 0) {
    Write-Host ("  SIN ATRIBUIR:   {0,5:N2} cores  ({1:N1}% del proceso)  <- se imprime SIEMPRE: un hueco escondido es un instrumento que miente" -f $gap, (100.0 * $gap / $procCores))
}
if ($procCores -gt 0 -and [Math]::Abs($gap) / $procCores -gt 0.15) {
    Write-Host "  [WARN] el hueco pasa 15%: hay CPU que ningun par de hilos explica (hilos nacidos/muertos, o el propio dump)."
}
Write-Host ""
if ($sumCpu -gt 0) {
    Write-Host "  por ROL:"
    foreach ($e in ($byRole.GetEnumerator() | Sort-Object Value -Descending)) {
        Write-Host ("    {0,5:N2} cores ({1,5:N1}%)  {2}" -f ($e.Value / 1000.0 / $wall), (100.0 * $e.Value / $sumCpu), $e.Key)
    }
    Write-Host ""
    $rows = @()
    foreach ($nid in $h2.Keys) {
        if (-not $h1.ContainsKey($nid)) { continue }
        $d = $h2[$nid].cpu - $h1[$nid].cpu
        if ($d -le 0) { continue }
        $rows += [pscustomobject]@{ name = $h2[$nid].name; cores = $d / 1000.0 / $wall; role = (Get-Role $h2[$nid].name) }
    }
    Write-Host "  top 12 deltas (CUALQUIER rol: asi un nombre no clasificado no se esconde):"
    $rows | Sort-Object cores -Descending | Select-Object -First 12 | ForEach-Object { Write-Host ("    {0,6:N2} cores  [{1,-14}] {2}" -f $_.cores, $_.role, $_.name) }
    $gr = @($rows | Where-Object { $_.role -eq 'otros' })
    if ($gr.Count -gt 0) {
        Write-Host ""
        Write-Host ("  [OJO] 'otros' tiene {0} hilo(s) ({1:N2} cores) con nombres NO clasificados:" -f $gr.Count, (($gr | Measure-Object cores -Sum).Sum))
        $gr | Sort-Object cores -Descending | Select-Object -First 6 | ForEach-Object { Write-Host ("    {0,6:N2} cores  {1}" -f $_.cores, $_.name) }
    }
}
