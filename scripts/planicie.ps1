# [DELTA] S5-V7 (2026-11-23) - LA PLANICIE DE ANTORCHAS EN UN SOLO COMANDO.
#
# POR QUE EXISTE (pedido del General: "hazlo automatico hasta arreglar"): el reporte es "luces sin
# color ni sombras y parches de luz random". Para iterar sin depender del ojo hace falta un banco con
# criterio propio: una plataforma sellada con 16 antorchas aisladas y un verificador que diga PASA o
# FALLA con numeros. Este script es la captura + el veredicto, con codigo de salida.
#
# USO:
#   powershell scripts\planicie.ps1                    -> captura nueva (worktree en el HEAD) y veredicto
#   powershell scripts\planicie.ps1 -Sha 85a353de8     -> ese commit
#   powershell scripts\planicie.ps1 -Reuse             -> no captura: mide la foto que ya hay
#
# ASCII puro. (o_-)
param(
    [string]$Tag = 'planicie',
    [string]$Sha = '',
    [switch]$Reuse,
    [switch]$KeepSaves,
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

$png = Join-Path $Wt ('build/shots/' + $Tag + '/screenshots/shot.png')

if (-not $Reuse) {
    $args = @('-ExecutionPolicy', 'Bypass', '-File', (Join-Path $Pri 'scripts/luz_captura.ps1'),
        '-Tag', $Tag, '-Escena', 'planicie', '-Fov', '0.5')
    if (-not [string]::IsNullOrWhiteSpace($Sha)) { $args += @('-Sha', $Sha) }
    if ($KeepSaves) { $args += '-KeepSaves' }
    & powershell @args 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) { throw ('la captura fallo con ' + $LASTEXITCODE) }
}

if (-not (Test-Path $png)) { throw ('no hay foto en ' + $png) }
$kb = [int]((Get-Item $png).Length / 1KB)
if ($kb -lt 10) { throw ('la foto esta vacia (' + $kb + ' KB): repetir la corrida (landmine 207)') }

& python (Join-Path $Pri 'scripts/planicie_check.py') $png
exit $LASTEXITCODE
