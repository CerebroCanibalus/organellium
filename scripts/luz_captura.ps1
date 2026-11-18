# [DELTA] LUMINA 2.0 (2026-11-18) - UNA CAPTURA DEL ARNES, EN UN COMANDO.
#
# POR QUE EXISTE: cada corrida de captura eran 15 lineas de PowerShell copiadas a mano (censo de
# procesos, checkout del SHA en el worktree, BORRAR EL CACHE DE SPIR-V, escribir el request, mover los
# saves, lanzar). Copiarlas mal costo una noche entera: el cache de SPIR-V sirvio 46/46 shaders del
# disco (compilados=0) tras cambiar tres archivos, y la medicion "confirmo" una hipotesis que no se
# habia ejecutado. Aqui el cache se borra SIEMPRE y el SHA se verifica en el log.
#
# USO:
#   scripts\luz_captura.ps1 -Tag p1-ley
#   scripts\luz_captura.ps1 -Tag p1-ley -Sha fe14bb1f0 -Cmds "wait 40;tp @s 0 226 0 0 89;..."
#
# NOTA: el SHA por defecto es el HEAD del repo PRINCIPAL y el worktree hace checkout de EL, no del
# arbol de trabajo (que puede tener 90 ficheros de otro track sin commitear).

param(
    [Parameter(Mandatory = $true)][string]$Tag,
    [string]$Sha = '',
    [string]$Cmds = 'wait 40;tp @s 0 226 0 0 89;wait 20;fill ~-10 ~-26 ~-10 ~10 ~-26 ~10 minecraft:smooth_stone;wait 20;setblock ~0 ~-25 ~0 minecraft:torch;wait 120',
    [int]$Altura = 26,
    [int]$Pitch = 89,
    [string]$Seed = '791',
    [string]$Daytime = '18000',
    [string]$ExtraD = '',
    [string]$ExtraCfg = '',
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

# 1) CENSO: no se compila ni se toca build/ con un cliente vivo (deja el directorio a medias y mata
#    al cliente con NoClassDefFoundError). Se mata por PID, jamas con killall.
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'organellium' }
if ($vivos) {
    Write-Host "CLIENTE VIVO:" -ForegroundColor Red
    $vivos | ForEach-Object { Write-Host ("  PID " + $_.ProcessId) }
    throw 'hay un java de organellium corriendo: cierralo antes de capturar'
}

# 2) EL SHA: el del repo principal si no se pasa. Se ABREVIA (el worktree resuelve el prefijo).
if ([string]::IsNullOrWhiteSpace($Sha)) {
    Push-Location $Pri
    $Sha = (git rev-parse --short HEAD).Trim()
    Pop-Location
}
Write-Host ("[captura] sha=" + $Sha + " tag=" + $Tag) -ForegroundColor Cyan

# 3) EL WORKTREE: checkout del SHA (no del arbol de trabajo) y CACHE DE SPIR-V BORRADO.
Push-Location $Wt
git checkout -q $Sha
if ($LASTEXITCODE -ne 0) { Pop-Location; throw ("checkout fallo en " + $Sha) }
$head = (git rev-parse --short HEAD).Trim()
Write-Host ("[captura] worktree en " + $head)
$cache = Join-Path $Wt 'organellium-neoforge/run/organellium-cache/spirv'
if (Test-Path $cache) {
    Remove-Item $cache -Recurse -Force
    Write-Host '[captura] cache de SPIR-V borrado'
}

# 4) EL REQUEST. Un solo consumidor (landmine 49): se escribe y se lanza en el MISMO comando.
$run = Join-Path $Wt 'organellium-neoforge/run'
$req = Join-Path $run 'benchmark-request.txt'
$saves = Join-Path $run 'saves'
$outdir = ($Wt + '/build/shots/' + $Tag) -replace '\\', '/'

# 4-bis) LOS FLAGS DEL ENGINE, por el ARCHIVO y no por -D: la lista blanca del .kts es de otro track
#        (no se toca) y el cache de configuracion de Gradle puede reusar un -D viejo. `ExtraCfg` es
#        "clave=valor|clave=valor". Se APUNTAN las lineas puestas para quitarlas al final (el archivo
#        es del jugador: el instrumento no lo deja sucio).
$cfg = Join-Path $run 'config/organellium-engine.properties'
$puestas = @()
if (-not [string]::IsNullOrWhiteSpace($ExtraCfg)) {
    # Tambien atomico: se lee, se anade en memoria y se reemplaza de golpe.
    $tmp0 = $cfg + '.tmp'
    $lineas0 = @(Get-Content $cfg -Encoding UTF8)
    foreach ($kv in $ExtraCfg.Split('|')) {
        if ([string]::IsNullOrWhiteSpace($kv)) { continue }
        $lineas0 += $kv
        $puestas += $kv
        Write-Host ('[captura] engine: ' + $kv)
    }
    Set-Content -Path $tmp0 -Value $lineas0 -Encoding UTF8
    Move-Item $tmp0 $cfg -Force
}$lineas = @(
    ('name=' + $Tag),
    'mode=screenshot',
    ('seed=' + $Seed),
    ('daytime=' + $Daytime),
    'wait=340',
    'settle=60',
    'shots=1',
    'shotstep=60',
    'gamemode=spectator',
    ('outdir=' + $outdir),
    ('cmds=' + $Cmds)
)
Set-Content -Path $req -Value $lineas -Encoding ASCII

# 5) LOS SAVES: se APARTAN (nunca se borran): el mundo de la escena se regenera de la seed y mover el
#    viejo evita que el arnes "recuerde" la plataforma de la corrida anterior.
if (Test-Path $saves) {
    Move-Item $saves ($saves + '.bak-' + (Get-Date -Format 'HHmmss')) -Force
}

# 6) LA CORRIDA.
$log = Join-Path $Wt ('build/' + $Tag + '.log')
$gargs = '--offline --no-daemon --no-configuration-cache -Dorganellium.benchmark.expected=true ' +
    ('-Dorganellium.shot.altura=' + $Altura + ' ') +
    ('-Dorganellium.shot.pitch=' + $Pitch + ' ') +
    '-Dorganellium.shot.sinNubes=true '
if (-not [string]::IsNullOrWhiteSpace($ExtraD)) { $gargs += ($ExtraD + ' ') }
$gargs += ':organellium-neoforge:runClient'
cmd /c ("gradlew.bat " + $gargs + ' > "' + $log + '" 2>&1')

Remove-Item $req -Force -ErrorAction SilentlyContinue
if ($puestas.Count -gt 0) {
    # ESCRITURA ATOMICA (2026-11-18, medido a golpes): un reinicio del servidor a mitad de este
    # `Set-Content` dejo el archivo ENTERO EN ESPACIOS (2.395 bytes) y el cliente ya no arrancaba
    # (`ParsingException: Not enough data available` en el config TOML de NeoForge). Se escribe a un
    # temporal y se MUEVE encima: el archivo viejo o el nuevo, nunca uno a medias.
    $tmp = $cfg + '.tmp'
    $lineasCfg = Get-Content $cfg -Encoding UTF8 | Where-Object { $puestas -notcontains $_ }
    Set-Content -Path $tmp -Value $lineasCfg -Encoding UTF8
    Move-Item $tmp $cfg -Force
    Write-Host '[captura] flags del engine retirados'
}
Pop-Location

# 7) EL VEREDICTO DE LA CORRIDA, del log (no de la memoria): si `compilados=0` el cache sirvio los
#    shaders viejos y la medicion NO es del codigo. Si `rotos>0` un shader no compilo.
Write-Host ''
Write-Host '== spirv ==' -ForegroundColor Cyan
$sp = Select-String -Path $log -Pattern 'spirv. pedidos' | Select-Object -Last 1
if ($sp) { Write-Host $sp.Line.Trim() } else { Write-Host 'sin linea de spirv' -ForegroundColor Yellow }
Write-Host '== captura ==' -ForegroundColor Cyan
$shot = Select-String -Path $log -Pattern 'Saved screenshot' | Select-Object -Last 1
if ($shot) { Write-Host $shot.Line.Trim() } else { Write-Host 'SIN CAPTURA' -ForegroundColor Red }
$png = Join-Path $Wt ('build/shots/' + $Tag + '/screenshots/shot.png')
if (Test-Path $png) { Write-Host ('png: ' + $png) -ForegroundColor Green }
