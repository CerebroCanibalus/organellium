# write_request.ps1 - escribe el request file que consume BenchmarkAutoPilot.
# Uso: . ".\lib\write_request.ps1" -Radius 128 -View 8 -Seed 1024 -Regen:$false
#
# Desde 2026-09-19 el unico modo es pregen (vista Chebyshev server-side, radio
# hasta 128). Los modos flight/teleport fueron eliminados.
#
# -View = render distance del CLIENTE durante el pregen (no es cosmetico: decide
# cuantos chunks del pregen le manda el servidor al cliente; ver BenchmarkAutoPilot).
# Default 8: terreno hasta el horizonte (aspecto normal) sin ahogar el worldgen.

param(
    [int]$Radius   = 128,
    [int]$View     = 8,
    [int]$Seed     = 1024,
    [bool]$Regen   = $false
)

$ScriptRoot = Split-Path -Parent $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
$RunDir     = Join-Path $RepoRoot 'organellium-neoforge\run'
$OptionsSrc = Join-Path $ScriptRoot 'benchmark-options.txt'

if ($Radius -lt 1) { $Radius = 1 }
if ($Radius -gt 128) { $Radius = 128 }
if ($View -lt 2) { $View = 2 }
if ($View -gt 125) { $View = 125 }

# Consume-on-delete: borrar request previo (leccion W2.5).
$oldRequest = Join-Path $RunDir 'benchmark-request.txt'
if (Test-Path $oldRequest) { Remove-Item $oldRequest -Force }

# Opciones de render identicas al benchmark para comparabilidad.
if (Test-Path $OptionsSrc) {
    Copy-Item $OptionsSrc (Join-Path $RunDir 'options.txt') -Force
}

# Escribir request nuevo.
$lines = @("mode=pregen", "radius=$Radius", "view=$View", "seed=$Seed")
if ($Regen) { $lines += "regen=true" }
$RequestPath = Join-Path $RunDir 'benchmark-request.txt'
$lines | Out-File -FilePath $RequestPath -Encoding ascii -NoNewline:$false

Write-Host "[INFO] request escrito: $RequestPath"
Get-Content $RequestPath | ForEach-Object { Write-Host "  $_" }
