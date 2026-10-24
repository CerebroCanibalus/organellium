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
    # [DELTA] (2026-10-26) CALENTAR EN EL SPAWN + settle CORTO en el punto (orden del
    # General: la celda tiene que salir en SEGUNDOS de llegar). Los compilados y lattices
    # frios cuestan ~20 s una vez; con el esqueleto caliente la (8,0) sale en ~1 s. El tp
    # tardio con esqueleto frio es lo que dejaba la foto sin producir.
    [string]$Cmds = 'gamemode spectator @s; wait 400; tp @s 178 110 53',
    [string]$GameDir = 'runshot',
    [long]$Daytime = 6000,
    [int]$Settle = 300,
    # [DELTA] (2026-10-26) Vista 8: la 2 dejaba el terreno sin mallar (azul). La cola se
    # controla con la puerta de procedencia, no con la vista.
    [int]$View = 8,
    # [DELTA] (2026-10-26) PUERTA DE PROCEDENCIA: la celda fotografiada tiene que haberse
    # producido (cuadro residente con su origen en el log). Sin esa linea la foto es vanilla
    # por fallback y comparar es quemar tiempo: van TRES tandas nulas por no mirarlo.
    # Coordenadas de bloque del origen de la celda (8,0): x 128..191, z 0..63.
    [string]$CeldaExpect = 'residente(128,',
    # [DELTA] (2026-10-26) MODO: vanilla|coral|both. Para verificar procedencia basta la rama
    # coral (la vanilla ya esta fotografiada): la mitad de tiempo.
    [string]$Mode = 'both'
)

$ErrorActionPreference = 'Stop'

$baseExtra = @('-Dorganellium.render.backend=vulkan')
$coralExtra = @('-Dorganellium.render.backend=vulkan',
    '-Dorganellium.coral.enabled=true',
    '-Dorganellium.coral.sync=true',
    '-Dorganellium.coral.pipeline=true',
    '-Dorganellium.coral.lead.ms=300')

if ($Mode -eq 'both' -or $Mode -eq 'vanilla') {
& "$PSScriptRoot\light_shot.ps1" -Name 'terrainA_vanilla' -Cam $Cam -CamSeq $Cam -Cmds $Cmds -Seed $Seed `
    -Regen -GameDir $GameDir -Daytime $Daytime -Settle $Settle -Shots 1 -View $View -Extra $baseExtra
if ($LASTEXITCODE -ne 0 -and $LASTEXITCODE -ne 1) { exit $LASTEXITCODE }
}

if ($Mode -eq 'both' -or $Mode -eq 'coral') {
& "$PSScriptRoot\light_shot.ps1" -Name 'terrainB_coral' -Cam $Cam -CamSeq $Cam -Cmds $Cmds -Seed $Seed `
    -Regen -GameDir $GameDir -Daytime $Daytime -Settle $Settle -Shots 1 -View $View -Extra $coralExtra
if ($LASTEXITCODE -ne 0 -and $LASTEXITCODE -ne 1) { exit $LASTEXITCODE }
}

# Puerta de procedencia (ver arriba): sin la celda en el log, la foto B no vale.
$log = Join-Path (Split-Path -Parent $PSScriptRoot) 'build\last-gradle.log'
$hit = Select-String -Path $log -Pattern ([regex]::Escape($CeldaExpect)) -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($hit) {
    Write-Host "[INFO] PROCEDENCIA OK: $($hit.Line.Trim().Substring(0, [Math]::Min(160, $hit.Line.Trim().Length)))"
} else {
    Write-Host "[FAIL] PROCEDENCIA NULA: la celda (8,0) no se produjo; la foto B es fallback vanilla. NO COMPARAR." -ForegroundColor Red
    exit 2
}
exit $LASTEXITCODE
