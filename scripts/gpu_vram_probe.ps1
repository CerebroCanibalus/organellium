# [DELTA] Sonda de VRAM por proceso (2026-10-23) - Module: scripts
#
# POR QUE: "hay fugas de memoria en el camino GPU" es una HIPOTESIS sin numero. Este script muestrea
# la VRAM dedicada del proceso (contador `\GPU Process Memory(pid_N)\Dedicated Usage`, que si expone
# el driver en Windows) y la memoria privada del proceso, una vez por segundo, y devuelve:
#   primera muestra / ultima / pico / delta  =>  crecimiento = fuga, meseta = no hay fuga.
#
# USO:
#   powershell -ExecutionPolicy Bypass -File scripts/gpu_vram_probe.ps1 -ProcId 1234 -Seconds 300
#   powershell -ExecutionPolicy Bypass -File scripts/gpu_vram_probe.ps1 -Match java -Seconds 600
#
# ASCII puro. No mata procesos. Solo lee contadores.

param(
    [int]$ProcId = 0,
    [string]$Match = "",
    [int]$Seconds = 300,
    [string]$OutFile = "",
    [int]$IntervalMs = 1000
)

$ErrorActionPreference = "Stop"

function Get-Destino {
    if ($ProcId -gt 0) { return $ProcId }
    $procs = Get-Process -ErrorAction SilentlyContinue | Where-Object { $_.ProcessName -like "*$Match*" }
    if (-not $procs) { throw "no hay proceso que coincida con '$Match' ni -ProcId valido" }
    return ($procs | Sort-Object WorkingSet64 -Descending | Select-Object -First 1).Id
}

function Get-VramMB([int]$procId) {
    try {
        $samples = (Get-Counter '\GPU Process Memory(*)\Dedicated Usage' -ErrorAction Stop).CounterSamples
        $mine = $samples | Where-Object { $_.InstanceName -like "pid_${procId}_*" }
        if (-not $mine) { return -1 }
        return [int]((( $mine | Measure-Object -Property CookedValue -Sum).Sum) / 1MB)
    } catch {
        return -1
    }
}

$target = Get-Destino
$nombre = (Get-Process -Id $target).ProcessName
$filas = New-Object System.Collections.ArrayList
$inicio = Get-Date

Write-Host ("[vram] objetivo: {0} (pid {1}) durante {2} s, cada {3} ms" -f $nombre, $target, $Seconds, $IntervalMs)
if ($OutFile -eq "") { $OutFile = "build/_vram_$target.csv" }
New-Item -ItemType Directory -Force -Path (Split-Path $OutFile) | Out-Null
"t_s,vram_mb,privado_mb" | Set-Content -Path $OutFile

while (((Get-Date) - $inicio).TotalSeconds -lt $Seconds) {
    $p = Get-Process -Id $target -ErrorAction SilentlyContinue
    if (-not $p) { Write-Host "[vram] el proceso termino"; break }
    $priv = [int]($p.PrivateMemorySize64 / 1MB)
    $vram = Get-VramMB $target
    $t = [int]((Get-Date) - $inicio).TotalSeconds
    Add-Content -Path $OutFile -Value ("{0},{1},{2}" -f $t, $vram, $priv)
    [void]$filas.Add([pscustomobject]@{ t = $t; vram = $vram; priv = $priv })
    Start-Sleep -Milliseconds $IntervalMs
}

if ($filas.Count -eq 0) { Write-Host "[vram] sin muestras"; exit 1 }

$conVram = $filas | Where-Object { $_.vram -ge 0 }
if ($conVram.Count -eq 0) {
    Write-Host "[vram] el driver NO expone VRAM por proceso; solo hay memoria privada"
} else {
    $primera = ($conVram | Select-Object -First 1).vram
    $ultima = ($conVram | Select-Object -Last 1).vram
    $pico = ($conVram | Measure-Object -Property vram -Maximum).Maximum
    Write-Host ("[vram] VRAM dedicada: primera {0} MB, ultima {1} MB, pico {2} MB, delta {3} MB" -f `
            $primera, $ultima, $pico, ($ultima - $primera))
}
$privPrimera = ($filas | Select-Object -First 1).priv
$privUltima = ($filas | Select-Object -Last 1).priv
$privPico = ($filas | Measure-Object -Property priv -Maximum).Maximum
Write-Host ("[vram] memoria privada: primera {0} MB, ultima {1} MB, pico {2} MB, delta {3} MB" -f `
        $privPrimera, $privUltima, $privPico, ($privUltima - $privPrimera))
Write-Host ("[vram] muestras: {0}, CSV: {1}" -f $filas.Count, $OutFile)
if (($privUltima - $privPrimera) -gt 512) {
    Write-Host "[vram] AVISO: crecimiento > 512 MB en la ventana => mirar el CSV y el sitio de reserva"
}
