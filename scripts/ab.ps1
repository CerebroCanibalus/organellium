# [DELTA] A/B unificado: Organellium (Vulkan, LUMINA OFF) vs baseline seleccionado.
# Uso: powershell -NoProfile -ExecutionPolicy Bypass -File scripts\ab.ps1 -Baseline {sodium|vectors} [opciones]
param(
    [ValidateSet('sodium','vectors')]
    [string]$Baseline = 'sodium',
    [string]$Tag = 'ab',
    [int]$Sec = 12,
    [int]$View = 12
)
$root = Split-Path -Parent $PSScriptRoot
$script = if ($Baseline -eq 'sodium') { 'sodium_ab.ps1' } else { 'vectors_ab.ps1' }
$scriptPath = Join-Path $root "scripts\$script"
Write-Host "[ab] Baseline=$Baseline -> $script"
& powershell -NoProfile -ExecutionPolicy Bypass -File $scriptPath -Tag $Tag -Sec $Sec -View $View
