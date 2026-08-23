# write_request.ps1 - escribe el request file que consume BenchmarkAutoPilot.
# Uso: . ".\lib\write_request.ps1" -Dir "+X" -Dur 60 -Seed 1024 -Regen:$false

param(
    [string]$Dir   = "+X",
    [int]$Dur      = 60,
    [int]$Seed     = 1024,
    [bool]$Regen   = $false
)

$ScriptRoot = Split-Path -Parent $PSScriptRoot
$RepoRoot   = Split-Path -Parent $ScriptRoot
$RunDir     = Join-Path $RepoRoot 'organellium-neoforge\run'
$OptionsSrc = Join-Path $ScriptRoot 'benchmark-options.txt'

# Consume-on-delete: borrar request previo (leccion W2.5).
$oldRequest = Join-Path $RunDir 'benchmark-request.txt'
if (Test-Path $oldRequest) { Remove-Item $oldRequest -Force }

# Opciones de render identicas al benchmark para comparabilidad.
if (Test-Path $OptionsSrc) {
    Copy-Item $OptionsSrc (Join-Path $RunDir 'options.txt') -Force
}

# Escribir request nuevo.
$lines = @("dir=$Dir", "dur=$Dur", "seed=$Seed")
if ($Regen) { $lines += "regen=true" }
$RequestPath = Join-Path $RunDir 'benchmark-request.txt'
$lines | Out-File -FilePath $RequestPath -Encoding ascii -NoNewline:$false

Write-Host "[INFO] request escrito: $RequestPath"
Get-Content $RequestPath | ForEach-Object { Write-Host "  $_" }