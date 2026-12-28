# [DELTA] 2026-12-20 - A/B de RENDER Organellium (Vulkan) contra SODIUM (baseline).
#
# POR QUE EXISTE: pedido del General. Se necesita un numero comparable y repetible entre los dos
# renderers. El banco corre la MISMA escena en los dos lados: mismo mundo guardado (copiado de la
# semilla 1024), mismas opciones, misma resolucion (1280x720), vista 12, sin vsync, tope 260,
# camara en orbita de radio 16 (modo `perfil` de Organellium; Sodium replica la formula exacta
# en VanillaPerfilBenchmark) y el MISMO histograma de frame (0.25 ms/bin) publicado cada 3 s.
#
# Uso:  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sodium_ab.ps1 -Tag base -Reps 2
#       -View 12            (por defecto Sec=10: 10 s de barrido; la carga va aparte en Wait/Settle)
#
# Sec=10 es el minimo del modo perfil y llega para 3 ventanas de [perfil] (3 s cada una). Para vista
# alta subir SOLO Wait/Settle lo justo para que el mundo termine de cargar; si no se pasan, el script
# los deriva de la vista (400/160 en vista 20, 600/160 en 24+). En ambos lados la camara ORBITA
# durante la carga (con la camara quieta el renderer no pide mallas y los chunks se construyen
# DENTRO del barrido; 900/900 ademas son 90 s de espera muerta). (o_o)
#
# Salida: build\sodium-ab\<Tag>\*.log + resumen en pantalla. Restaura options.txt y config al salir.
# ASCII puro. (o_O)
param(
    [string]$Tag = 'base',
    [int]$Reps = 2,
    [int]$Sec = 10,
    [int]$View = 12,
    [long]$Seed = 20261220,
    [string]$Cam = '0 120 0 -90 20',
    [string]$Cmds = '',
    [int]$Wait = -1,
    [int]$Settle = -1,
    [string]$OrgExtra = '',
    [string]$SodExtra = '',
    [string]$Sides = 'org,sodium'
)

if ($View -gt 128) { $View = 128 }
if ($View -lt 2) { $View = 2 }

$ErrorActionPreference = 'Stop'
# [DELTA] BANCO (2026-12-21): carga razonable por vista cuando no se pasa Wait/Settle (ticks).
# Sec=10 es el barrido; esto es solo el tiempo de carga/asentamiento (orbe en ambos lados).
if ($Wait -lt 0) {
    if ($View -le 12) { $Wait = 120 }
    elseif ($View -le 16) { $Wait = 240 }
    elseif ($View -le 20) { $Wait = 400 }
    elseif ($View -le 32) { $Wait = 900 }
    else { $Wait = 2400 }
}
if ($Settle -lt 0) {
    if ($View -le 12) { $Settle = 120 } elseif ($View -le 32) { $Settle = 160 } else { $Settle = 300 }
}
$root = Split-Path -Parent $PSScriptRoot
$orgRun = Join-Path $root 'organellium-neoforge\run'
$sodRun = Join-Path $root 'vanilla-baseline\run'
$outDir = Join-Path $root ("build\sodium-ab\" + $Tag)
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# Censo: no medir con otro java vivo. (o_-)
$vivos = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -match 'fml\.modFolders|devlaunch|net\.minecraft\.client\.main' }
if ($vivos) {
    $vivos | ForEach-Object { Write-Host ("[ab] java vivo PID " + $_.ProcessId) }
    throw 'hay un cliente de Minecraft vivo: cierralo antes del A/B'
}

$cfgOrg = Join-Path $orgRun 'config\organellium-engine.properties'
$optOrg = Join-Path $orgRun 'options.txt'
$optSod = Join-Path $sodRun 'options.txt'
$reqOrg = Join-Path $orgRun 'benchmark-request.txt'
$reqSod = Join-Path $sodRun 'benchmark-request.txt'

$bak = Join-Path $outDir '_backup'
New-Item -ItemType Directory -Force -Path $bak | Out-Null
Copy-Item $optOrg (Join-Path $bak 'options-org.txt') -Force -ErrorAction SilentlyContinue
Copy-Item $optSod (Join-Path $bak 'options-sod.txt') -Force -ErrorAction SilentlyContinue
Copy-Item $cfgOrg (Join-Path $bak 'engine-org.properties') -Force -ErrorAction SilentlyContinue

function Restore-Files {
    if (Test-Path (Join-Path $bak 'options-org.txt')) { Copy-Item (Join-Path $bak 'options-org.txt') $optOrg -Force }
    if (Test-Path (Join-Path $bak 'options-sod.txt')) { Copy-Item (Join-Path $bak 'options-sod.txt') $optSod -Force }
    if (Test-Path (Join-Path $bak 'engine-org.properties')) { Copy-Item (Join-Path $bak 'engine-org.properties') $cfgOrg -Force }
    Remove-Item $reqOrg -Force -ErrorAction SilentlyContinue
    Remove-Item $reqSod -Force -ErrorAction SilentlyContinue
}

try {
    # 1) Opciones IDENTICAS en los dos directorios (base = las de Organellium; se pisan las claves del banco).
    New-Item -ItemType Directory -Force -Path $sodRun | Out-Null
    Copy-Item $optOrg $optSod -Force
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
    Set-Opciones -RunDir $orgRun -Valores $v -Etiqueta 'sodium-ab (Organellium)'
    Set-Opciones -RunDir $sodRun -Valores $v -Etiqueta 'sodium-ab (Sodium)'

    # 2) Sonda `[perfil]` de Organellium por ARCHIVO (el -D no llega a este flag).
    $cfgLines = @(Get-Content $cfgOrg -Encoding UTF8)
    $found = $false
    for ($i = 0; $i -lt $cfgLines.Count; $i++) {
        if ($cfgLines[$i] -match '^\s*organellium\.perfil\s*=') {
            $cfgLines[$i] = 'organellium.perfil=true'; $found = $true
        }
    }
    if (-not $found) { $cfgLines += 'organellium.perfil=true' }
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($cfgOrg, [string[]]$cfgLines, $utf8)

    # 3) Request identico para los dos lados (formato del modo `perfil` de Organellium).
    $req = @(
        'mode=perfil',
        "seed=$Seed",
        "view=$View",
        "cam=$Cam",
        'daytime=6000',
        'gamemode=spectator',
        "wait=$Wait",
        "settle=$Settle",
        "sec=$Sec"
    )
    if (-not [string]::IsNullOrWhiteSpace($Cmds)) { $req += "cmds=$Cmds" }
    $utf8Bom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($reqOrg, [string[]]$req, $utf8Bom)
    [System.IO.File]::WriteAllLines($reqSod, [string[]]$req, $utf8Bom)

    function Invoke-Arm {
        param([string]$Side, [int]$Rep)
        # El request se CONSUME (se borra) al abrir el mundo: hay que reescribirlo en CADA brazo. (o_-)
        [System.IO.File]::WriteAllLines($reqOrg, [string[]]$req, $utf8Bom)
        [System.IO.File]::WriteAllLines($reqSod, [string[]]$req, $utf8Bom)
        $log = Join-Path $outDir ("{0}-{1}-r{2}.log" -f $Tag, $Side, $Rep)
        Write-Host ("[ab] ==== $Side rep $Rep -> $log") -ForegroundColor Cyan
        if ($Side -eq 'org') {
            $gargs = @('--offline', '--no-daemon', '--no-configuration-cache',
                '-Dorganellium.window.width=1280', '-Dorganellium.window.height=720',
                '-Dorganellium.benchmark.expected=true', ':organellium-neoforge:runClient')
        } else {
            $gargs = @('--offline', '--no-daemon', '--no-configuration-cache',
                '-Dvanillabaseline.window.width=1280', '-Dvanillabaseline.window.height=720',
                ':vanilla-baseline:runClient')
        }
        $extra = if ($Side -eq 'org') { $OrgExtra } else { $SodExtra }
        # [DELTA] LUMINA PERF (2026-12-21): vista > 32 => el SERVIDOR integrado (ChunkMap y
        # PlayerTicketTracker, ver VistaServidor) tiene que saber el radio; va por el flag del cliente.
        if ($Side -eq 'org' -and $View -gt 32 -and $extra -notmatch 'render\.distancia') {
            $extra = ($extra.Trim() + " -Dorganellium.render.distancia=" + $View).Trim()
        }
        if (-not [string]::IsNullOrWhiteSpace($extra)) {
            $gargs = $gargs[0..($gargs.Count - 2)] + ($extra.Trim() -split '\s+') + $gargs[-1]
        }
        Push-Location $root
        try {
            $prev = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            $cmdline = ".\gradlew.bat " + ($gargs -join ' ') + ' > "' + $log + '" 2>&1'
            & cmd.exe /c $cmdline
            $ErrorActionPreference = $prev
        } finally {
            Pop-Location
        }
        return $log
    }

    function Read-Arm {
        param([string]$Log, [string]$Side, [int]$Rep)
        $lines = Get-Content $Log -Encoding UTF8 -ErrorAction SilentlyContinue
        if (-not $lines) { return [pscustomobject]@{ Side=$Side; Rep=$Rep; Ok=$false; Note='sin log' } }
        $ini = -1
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match '==== BARRIDO INICIO ====') { $ini = $i; break }
        }
        if ($ini -lt 0) {
            $err = ($lines | Select-String -Pattern 'Exception|ERROR|FAILED|not found|Caused by' | Select-Object -First 3 | ForEach-Object { $_.Line.Trim() }) -join ' | '
            return [pscustomobject]@{ Side=$Side; Rep=$Rep; Ok=$false; Note=("sin BARRIDO INICIO: " + $err) }
        }
        $fin = -1
        for ($i = $ini + 1; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match '==== BARRIDO FIN ====') { $fin = $i; break }
        }
        $rx = [regex]'\[perfil\] ([0-9.]+)s frames=(\d+) fps=([0-9.]+) \| p50=([0-9.]+) p95=([0-9.]+) p99=([0-9.]+) max=([0-9.]+) ms \| tirones=(\d+)'
        $rxPerf = [regex]'Perf: FPS=([0-9.]+)\s+frame=([0-9.]+)ms\s+CPU-render\(wall\)=([0-9.]+)ms\s+CPU-busy=([0-9.]+)ms\s+GPU=(?:([0-9.]+)ms|n/a)'
        $gpu = @(); $busy = @(); $wall = @()
        $totSec = 0.0; $totFrames = 0.0; $p50 = @(); $p95 = @(); $p99 = @(); $maxv = 0.0; $tir = 0; $n = 0
        $end = if ($fin -gt 0) { $fin } else { $lines.Count - 1 }
        for ($i = $ini + 1; $i -le $end; $i++) {
            $m = $rx.Match($lines[$i])
            if ($m.Success) {
                $n++
                $totSec += [double]$m.Groups[1].Value
                $totFrames += [double]$m.Groups[2].Value
                $p50 += [double]$m.Groups[4].Value
                $p95 += [double]$m.Groups[5].Value
                $p99 += [double]$m.Groups[6].Value
                $mv = [double]$m.Groups[7].Value
                if ($mv -gt $maxv) { $maxv = $mv }
                $tir += [int]$m.Groups[8].Value
            }
            if ($lines[$i] -match 'Perf: FPS=') {
                $pm = $rxPerf.Match($lines[$i])
                if ($pm.Success) {
                    if ($pm.Groups[5].Value -match '^[0-9.]+$') { $gpu += [double]$pm.Groups[5].Value }
                    $busy += [double]$pm.Groups[4].Value
                    $wall += [double]$pm.Groups[3].Value
                }
            }
        }
        if ($n -eq 0) { return [pscustomobject]@{ Side=$Side; Rep=$Rep; Ok=$false; Note='sin lineas [perfil] en la ventana' } }
        # [DELTA] BANCO (2026-12-21): tamano de ventana = confounder (ventana maximizada a mitad del
        # barrido => preCampo/post/resto x3 sin tocar el codigo). Se marca en la Nota y la fila dice
        # la resolucion. (x_x)
        $tam = @()
        $drift = $false
        for ($i = $ini; $i -le $end; $i++) {
            if ($lines[$i] -match 'VENTANA CAMBIADA') { $drift = $true }
            foreach ($mm in [regex]::Matches($lines[$i], 'mcFramebuffer=(\d+x\d+)')) {
                if ($tam -notcontains $mm.Groups[1].Value) { $tam += $mm.Groups[1].Value }
            }
        }
        $nota = ''
        if ($drift -or ($tam -join ',') -ne '1280x720') {
            $nota = 'VENTANA ' + ($tam -join ',') + ' (esperado 1280x720)'
        }
        function Avg($a) { if ($a.Count -eq 0) { return 0.0 }; $t = 0.0; foreach ($x in $a) { $t += $x }; return $t / $a.Count }
        $effFps = $totFrames / [Math]::Max(0.001, $totSec)
        return [pscustomobject]@{
            Side = $Side; Rep = $Rep; Ok = $true
            Ventanas = $n; Sec = [Math]::Round($totSec, 1); Frames = [int]$totFrames
            Fps = [Math]::Round($effFps, 1)
            P50 = [Math]::Round((Avg $p50), 2)
            P95 = [Math]::Round((Avg $p95), 2)
            P99 = [Math]::Round((Avg $p99), 2)
            Max = [Math]::Round($maxv, 2)
            Tirones = $tir
            GpuMs = [Math]::Round((Avg $gpu), 3)
            BusyMs = [Math]::Round((Avg $busy), 3)
            WallMs = [Math]::Round((Avg $wall), 3)
            PerfN = $gpu.Count
            Note = $nota
        }
    }

    $want = @($Sides -split ',' | ForEach-Object { $_.Trim().ToLowerInvariant() })
    $rows = @()
    for ($r = 1; $r -le $Reps; $r++) {
        $order = if ($r % 2 -eq 1) { @('org', 'sodium') } else { @('sodium', 'org') }
        foreach ($side in $order) {
            if ($want -notcontains $side) { continue }
            $lg = Invoke-Arm -Side $side -Rep $r
            $rows += Read-Arm -Log $lg -Side $side -Rep $r
        }
    }

    Write-Host ''
    Write-Host ("{0,-8} {1,4} {2,5} {3,6} {4,8} {5,7} {6,7} {7,7} {8,7} {9,8} {10,8} {11,7} {12}" -f 'Lado','Rep','Win','Sec','FPS','p50ms','p95ms','p99ms','maxms','tirones','GPUms','CPUbusy','Nota')
    foreach ($row in $rows) {
        if ($row.Ok) {
            Write-Host ("{0,-8} {1,4} {2,5} {3,6} {4,8} {5,7} {6,7} {7,7} {8,7} {9,8} {10,8} {11,7}" -f $row.Side, $row.Rep, $row.Ventanas, $row.Sec, $row.Fps, $row.P50, $row.P95, $row.P99, $row.Max, $row.Tirones, $row.GpuMs, $row.BusyMs)
            if ($row.Note) { Write-Host ("         << " + $row.Note) -ForegroundColor Yellow }
        } else {
            Write-Host ("{0,-8} {1,4}  FAIL  {2}" -f $row.Side, $row.Rep, $row.Note) -ForegroundColor Red
        }
    }
    $rows | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $outDir 'resumen.json') -Encoding UTF8
} finally {
    Restore-Files
}
