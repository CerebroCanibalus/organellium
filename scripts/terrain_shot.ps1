# terrain_shot.ps1 - FOTO CENITAL DE TERRENO (coral vs vanilla), automatica.
#
# POR QUE EXISTE (2026-10-26, pedido del General): verificar terreno "mirando", no con logs.
# Misma semilla, mundo regenerado, misma camara (espectador arriba mirando abajo), un PNG por
# modo. Pasar argumentos con espacios por linea de comandos rompe el parseo (medido: el tp
# llego al chat con las comillas puestas); aqui los argumentos viajan como objetos.
#
# USO:
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\terrain_shot.ps1

param(
    [string]$Seed = '1024',
    # [DELTA] (2026-10-26) pitch +90 = mirar ABAJO (-90 es mirar ARRIBA: la primera tanda
    # fotografio el cielo). El tp va tambien en -Cmds para que los chunks del punto generen
    # DURANTE el settle (si no, solo tienen los 20 ticks del shotstep).
    [string]$Cam = '178 110 53 0 90',
    # [DELTA] (2026-10-26) settle LARGO + tp TEMPRANO: el coral produce lo que se pide
    # primero (el spawn), no el punto; con settle corto la celda fotografiada (8,0) nunca
    # llega a producirse (medido: 9 celdas en 39 s, todas en el spawn => foto B = vanilla).
    [string]$Cmds = 'wait 40; tp @s 178 110 53',
    [string]$GameDir = 'runshot',
    [long]$Daytime = 6000,
    [int]$Settle = 600,
    # [DELTA] (2026-10-26) Vista CORTA: menos chunks de spawn en cola => el latido llega a la
    # celda fotografiada (8,0) en segundos en vez de minutos. Para la foto sobra (+-64 bloques).
    [int]$View = 4
)

$ErrorActionPreference = 'Stop'

$baseExtra = @('-Dorganellium.render.backend=vulkan')
$coralExtra = @('-Dorganellium.render.backend=vulkan',
    '-Dorganellium.coral.enabled=true',
    '-Dorganellium.coral.sync=true',
    '-Dorganellium.coral.pipeline=true',
    '-Dorganellium.coral.lead.ms=300')

& "$PSScriptRoot\light_shot.ps1" -Name 'terrainA_vanilla' -Cam $Cam -CamSeq $Cam -Cmds $Cmds -Seed $Seed `
    -Regen -GameDir $GameDir -Daytime $Daytime -Settle $Settle -Shots 1 -View $View -Extra $baseExtra
if ($LASTEXITCODE -ne 0 -and $LASTEXITCODE -ne 1) { exit $LASTEXITCODE }

& "$PSScriptRoot\light_shot.ps1" -Name 'terrainB_coral' -Cam $Cam -CamSeq $Cam -Cmds $Cmds -Seed $Seed `
    -Regen -GameDir $GameDir -Daytime $Daytime -Settle $Settle -Shots 1 -View $View -Extra $coralExtra
exit $LASTEXITCODE
