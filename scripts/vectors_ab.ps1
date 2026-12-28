# [DELTA] A/B de RENDER Organellium (Vulkan, LUMINA OFF) vs VECTORS (NeoForge + libliblib).
# Escena: entidades + movimiento + luces. Ambos lados automatizados (Organellium + Vectors).
#
# Uso: powershell -NoProfile -ExecutionPolicy Bypass -File scripts\vectors_ab.ps1 -Tag ab-vectors -Sec 12 -View 12
param(
    [string]$Tag = 'ab-vectors',
    [int]$Sec = 12,
    [int]$View = 12,
    [switch]$LightOff
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$outDir = Join-Path $root ("build\vectors-ab\" + $Tag)
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# Censo: no medir con otro java vivo.
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -match 'fml\.modFolders|devlaunch|net\.minecraft\.client\.main' }
if ($vivos) {
    $vivos | ForEach-Object { Write-Host ("[ab] java vivo PID " + $_.ProcessId) }
    throw 'hay un cliente de Minecraft vivo: cierralo antes del A/B'
}

$orgRun = Join-Path $root 'organellium-neoforge\run'
$vecRun = Join-Path $root 'vectors-baseline\run'
$reqOrg = Join-Path $orgRun 'benchmark-request.txt'
$reqVec = Join-Path $vecRun 'benchmark-request.txt'
$cfgOrg = Join-Path $orgRun 'config\organellium-engine.properties'
$logOrg = Join-Path $outDir ("{0}-org-r1.log" -f $Tag)
$logVec = Join-Path $outDir ("{0}-vec-r1.log" -f $Tag)

# Opciones identicas en los dos directorios.
. (Join-Path $PSScriptRoot 'lib\opciones_juego.ps1')
$v = [ordered]@{
    'pauseOnLostFocus'      = 'false'
    'enableVsync'           = 'false'
    'maxFps'                = '260'
    'renderDistance'        = "$View"
    'simulationDistance'    = "$View"
    'soundCategory_master'  = '0.0'
    'soundCategory_music'   = '0.0'
    'chatOpacity'           = '0.0'
    'textBackgroundOpacity' = '0.0'
    'fullscreen'            = 'false'
}
Set-Opciones -RunDir $orgRun -Valores $v -Etiqueta 'vectors-ab (Organellium)'
Set-Opciones -RunDir $vecRun -Valores $v -Etiqueta 'vectors-ab (Vectors)'

# Regenerar mundo: borrar save antes de cada corrida.
foreach ($rd in $orgRun, $vecRun) {
    $saveDir = Join-Path $rd 'saves'
    if (Test-Path $saveDir) { Remove-Item $saveDir -Recurse -Force }
}

# Request identico para los dos lados.
$Seed = 20261220
$req = @(
    'mode=perfil',
    "seed=$Seed",
    "view=$View",
    'cam=0 120 0 -90 20',
    'daytime=6000',
    'gamemode=spectator',
    "wait=240",
    "settle=160",
    "sec=$Sec"
)
$utf8Bom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($reqOrg, [string[]]$req, $utf8Bom)
[System.IO.File]::WriteAllLines($reqVec, [string[]]$req, $utf8Bom)

# Configurar Organellium: LUMINA OFF (light.field=false) via archivo.
if (Test-Path $cfgOrg) {
    $cfgLines = @(Get-Content $cfgOrg -Encoding UTF8)
    $found = $false
    for ($i = 0; $i -lt $cfgLines.Count; $i++) {
        if ($cfgLines[$i] -match '^\s*organellium\.light\.field\s*=') { $cfgLines[$i] = 'organellium.light.field=false'; $found = $true }
    }
    if (-not $found) { $cfgLines += 'organellium.light.field=false' }
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($cfgOrg, [string[]]$cfgLines, $utf8)
}

Write-Host "[ab] ==== Organellium (LUMINA OFF) -> $logOrg" -ForegroundColor Cyan
Push-Location $root
try {
    $gargs = @('--offline', '--no-daemon', '--no-configuration-cache',
        '-Dorganellium.window.width=1280', '-Dorganellium.window.height=720',
        '-Dorganellium.benchmark.expected=true', ':organellium-neoforge:runClient')
    if ($LightOff) { $gargs = $gargs[0..($gargs.Count - 2)] + '-Dorganellium.light.field=false' + $gargs[-1] }
    $cmdline = ".\gradlew.bat " + ($gargs -join ' ') + ' > "' + $logOrg + '" 2>&1'
    & cmd.exe /c $cmdline
} finally {
    Pop-Location
}

# Lado Vectors automatizado via subproyecto vectors-baseline.
$logVec = Join-Path $outDir ("{0}-vec-r1.log" -f $Tag)
Write-Host "[ab] ==== Vectors (NeoForge) -> $logVec" -ForegroundColor Cyan
Push-Location $root
try {
    $gargs = @('--offline', '--no-daemon', '--no-configuration-cache',
        '-Dvectorsbaseline.window.width=1280', '-Dvectorsbaseline.window.height=720',
        ':vectors-baseline:runClient')
    $cmdline = ".\gradlew.bat " + ($gargs -join ' ') + ' > "' + $logVec + '" 2>&1'
    & cmd.exe /c $cmdline
} finally {
    Pop-Location
}

Write-Host ""
Write-Host "[ab] Organellium log: $logOrg"
Write-Host "[ab] Vectors log:     $logVec"
Write-Host "[ab] Listo."

