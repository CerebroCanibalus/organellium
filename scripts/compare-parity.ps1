# compare-parity.ps1 - Comparador ESTADISTICO de dumps de paridad (P1 SUPERFICIE)
#
# Uso:
#   powershell -File scripts\compare-parity.ps1 -A build\parity-A.txt -B build\parity-B.txt `
#       [-BaselinePct 70] [-TolerancePct 5]
#
# Protocolo P1 (decision General 2026-08-22: estadistico, NO binario):
#   Vanilla NO es block-determinista entre vuelos (MC-55596 oficial: features
#   en conflicto se resuelven por orden de carga; ademas springs->fluidos,
#   random ticks y clima modifican chunks cargados - el gradiente spawn>lejos
#   lo confirma: mas exposicion = mas divergencia).
#   => Baseline OFF-vs-OFF da ~68% de mismatch (ruido inherente).
#      Una regresion real de superficie afecta TODOS los chunks -> ~100%.
#      Veredicto: OK si mismatch <= BaselinePct + TolerancePct.
#
# Formato de linea del dump: x z global sec0 sec1 ... secN
#
# NOTA ENCODING: este archivo DEBE permanecer en ASCII puro (PS 5.1 sin BOM
# lee ANSI y los caracteres multibyte rompen el parseo - leccion W0).
param(
    [Parameter(Mandatory=$true)][string]$A,
    [Parameter(Mandatory=$true)][string]$B,
    [double]$BaselinePct = 68.0,
    [double]$TolerancePct = 5.0,
    [int]$MaxReport = 10
)

$ErrorActionPreference = "Stop"

function Read-Dump($path) {
    if (-not (Test-Path $path)) { throw "No existe el dump: $path" }
    $map = @{}
    foreach ($line in [System.IO.File]::ReadLines((Resolve-Path $path))) {
        if ($line.StartsWith("#") -or [string]::IsNullOrWhiteSpace($line)) { continue }
        $p = $line -split '\s+'
        # Lineas malformadas (chunks con getSections() vacio al registrar): excluir.
        if ($p.Count -lt 10) { continue }
        $key = "$($p[0]),$($p[1])"
        $map[$key] = $p[2..($p.Count-1)]
    }
    return $map
}

Write-Host "Leyendo A = $A"
$dumpA = Read-Dump $A
Write-Host "Leyendo B = $B"
$dumpB = Read-Dump $B

$keysA = @($dumpA.Keys)
$keysB = @($dumpB.Keys)
$common = @($keysA | Where-Object { $keysB.Contains($_) })

Write-Host ""
Write-Host ("Chunks en A: {0} | en B: {1} | comunes: {2}" -f $keysA.Count, $keysB.Count, $common.Count)

if ($common.Count -lt 100) {
    Write-Warning "Menos de 100 chunks comunes: la comparacion NO es significativa. Usa la misma seed/ruta de vuelo (--seed 1024 --regen)."
}

$mismatches = @()
foreach ($k in $common) {
    $ra = $dumpA[$k]; $rb = $dumpB[$k]
    if ($ra[0] -ne $rb[0]) {
        $diffSecs = @()
        $n = [Math]::Min($ra.Count, $rb.Count)
        for ($i = 1; $i -lt $n; $i++) {
            if ($ra[$i] -ne $rb[$i]) { $diffSecs += ($i - 1) }  # indice de seccion real
        }
        $mismatches += [pscustomobject]@{ Chunk = $k; GlobalA = $ra[0]; GlobalB = $rb[0]; Sections = ($diffSecs -join ",") }
    }
}

if ($mismatches.Count -eq 0) {
    Write-Host ""
    Write-Host "RESULTADO: PARIDAD PERFECTA - $($common.Count) chunks identicos post-generacion." -ForegroundColor Green
    exit 0
} else {
    $pct = [Math]::Round(100.0 * $mismatches.Count / [Math]::Max(1, $common.Count), 1)
    $threshold = $BaselinePct + $TolerancePct
    Write-Host ""
    Write-Host ("Mismatch: {0}/{1} chunks ({2}%)" -f $mismatches.Count, $common.Count, $pct)
    Write-Host ("Baseline OFF-vs-OFF conocido: ~{0}% (ruido vanilla inherente, umbral {1}%)" -f $BaselinePct, $threshold)
    if ($pct -le $threshold) {
        Write-Host "RESULTADO: PARIDAD OK (dentro del ruido estadistico)" -ForegroundColor Green
        exit 0
    } else {
        Write-Host "RESULTADO: REGRESION DE PARIDAD - muy por encima del baseline" -ForegroundColor Red
        Write-Host "Primeros $MaxReport mismatches (seccion = indice de LevelChunkSection):"
        $mismatches | Select-Object -First $MaxReport | Format-Table Chunk, GlobalA, GlobalB, Sections -AutoSize | Out-String -Width 160 | Write-Host
        exit 1
    }
}
