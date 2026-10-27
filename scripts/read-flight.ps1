# read-flight.ps1 — Lector rápido de vuelos benchmark/profiling (W2.5)
#
# Uso:
#   powershell -File scripts\read-flight.ps1                              # último latest.log + CSV actual
#   powershell -File scripts\read-flight.ps1 -Log mi-run.log              # log concreto
#   powershell -File scripts\read-flight.ps1 -Log a.log -Csv tl-a.csv -Name "VERTIGO OFF"
#
# Extrae de un vuelo: telemetría [Threading], resumen [Timeline] CPU/GPU,
# chunk total p50 + fases, received->ready (p50/p95/p99), TPS (mediana/max),
# y el bloque [Vertigo] si está presente.
param(
    [string]$Log = "organellium-neoforge\run\logs\latest.log",
    [string]$Csv = "build\cpu-gpu-timeline.csv",
    [string]$Name = ""
)

if (-not (Test-Path $Log)) { Write-Output "LOG NO ENCONTRADO: $Log"; exit 1 }
$lines = Get-Content $Log

function Last-Match($pattern) {
    $m = $lines | Select-String -Pattern $pattern | Select-Object -Last 1
    if ($m) { $m.Line.Trim() } else { $null }
}

function Clip($s, $n = 200) {
    if ($s) { $s.Substring(0, [Math]::Min($n, $s.Length)) } else { "(no presente)" }
}

Write-Output "========== VUELO $(if ($Name) { $Name } else { Split-Path $Log -Leaf }) =========="

# 1. Última línea [Harness]: threading + timeline summary
$harness = Last-Match "\[Harness\]"
if ($harness) {
    $thr = if ($harness -match "\[Threading\].*?(?=\[Timeline\]| \||$)") { $Matches[0].Trim() } else { "" }
    $tl  = if ($harness -match "\[Timeline\].*?(?= \||$)") { $Matches[0].Trim() } else { "" }
    if ($thr) { Write-Output "$thr" }
    if ($tl)  { Write-Output "$tl" }
} else { Write-Output "[Harness] (no presente)" }

# 2. Fases por chunk (chunk total p50 + breakdown)
$phases = Last-Match "chunk total p50="
if ($phases) {
    $short = if ($phases -match "chunk total p50=[\d.]+ms \| phases: ([^|]+)") { $Matches[1].Trim() } else { $phases }
    Write-Output "Fases: $(Clip $short 160)"
}

# 3. received->ready (última ventana del cliente)
$life = Last-Match "received->ready"
if ($life) {
    $r = if ($life -match "received->ready: (.+?) \|") { $Matches[1].Trim() } else { Clip $life 120 }
    $n = if ($life -match " n=(\d+)") { $Matches[1] } else { "?" }
    Write-Output "received->ready: $r | chunks=$n"
}

# 4. TPS: mediana y max sobre todas las muestras
$tpsSamples = $lines | Select-String -Pattern "TPS=([\d.]+)" | ForEach-Object {
    if ($_.Line -match "TPS=([\d.]+)") { [double]$Matches[1] }
}
if ($tpsSamples) {
    $sorted = $tpsSamples | Sort-Object
    $med = $sorted[[int]($sorted.Count / 2)]
    $max = ($tpsSamples | Measure-Object -Maximum).Maximum
    Write-Output ("TPS: mediana={0:N1} max={1:N1} (muestras={2})" -f $med, $max, $tpsSamples.Count)
}

# 5. Bloque VERTIGO (multi-línea: cabecera + distribución)
$vertIdx = @($lines | Select-String -Pattern "VERTIGO metrics").LineNumber
if ($vertIdx.Count -gt 0) {
    $i = $vertIdx[-1] - 1
    Write-Output "--- VERTIGO (último reporte) ---"
    $lines[$i..([Math]::Min($i + 3, $lines.Count - 1))] | ForEach-Object {
        Write-Output (Clip $_.Trim() 170)
    }
} else { Write-Output "[Vertigo] (no presente en este log)" }

# 6. GPU desde el CSV del timeline
if (Test-Path $Csv) {
    $gpu = Get-Content $Csv | Select-Object -Skip 1 | ForEach-Object {
        $f = $_ -split ","
        if ($f.Count -ge 3 -and $f[2] -match "^\d+$") { [int]$f[2] }
    }
    if ($gpu) {
        $st = $gpu | Measure-Object -Average -Maximum
        Write-Output ("GPU (CSV): avg={0:N0}% max={1}% (muestras={2})" -f $st.Average, $st.Maximum, $st.Count)
    }
} else { Write-Output "GPU (CSV): no encontrado: $Csv" }

Write-Output ""
