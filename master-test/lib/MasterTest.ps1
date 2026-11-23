# MasterTest.ps1 ??? mini-libreria para el testeador maestro de Organellium.

$MasterTestRoot = "<neoforge-workspace>\organellium"
$MasterTestReports = "$MasterTestRoot\master-test\reports"

# [DELTA] (2026-11-21) **EL MASTER-TEST NO PUEDE ESPERAR PARA SIEMPRE: TIMEOUT EN CUALQUIER MODO.**
#
# POR QUE (lo pidio el General tras una sesion entera peleando con corridas colgadas): ya habia
# `timeoutSec` por modo en suites.json, pero tenia DOS agujeros que lo dejaban sin efecto:
#   (a) un modo NUEVO sin `timeoutSec` daba `$null * 1000 = 0`, y `WaitForExit(0)` NO ESPERA: mata
#       el proceso en el acto y el test "falla" sin haber corrido (nadie sospecha del tope).
#   (b) al expirar se hacia `Stop-Process -Id $proc.Id`, que mata el `cmd.exe` y NO el arbol: el
#       `java` del cliente / de Gradle sobrevive, sigue escribiendo en `build/` y la corrida
#       siguiente arranca con un proceso vivo que bloquea el directorio (ver AGENTS: no compilar
#       con el cliente vivo).
# Ahora hay un TOPE POR DEFECTO para todos los modos y el corte mata el ARBOL por PID. (x_x)
$MasterTestTimeoutSec = 900

function Clean-RequestFiles {
    $files = @(
        "$MasterTestRoot\benchmark-request.txt",
        "$MasterTestRoot\organellium-neoforge\benchmark-request.txt",
        "$MasterTestRoot\organellium-neoforge\run\benchmark-request.txt"
    )
    foreach ($f in $files) {
        if (Test-Path $f) { Remove-Item $f -Force -ErrorAction SilentlyContinue }
    }
}

function Stop-ProjectProcesses {
    # [DELTA] (2026-11-21) RED DE SEGURIDAD DEL ARNES: se manda esta funcion ANTES de cada modo.
    # Un `java` de una corrida anterior (cliente del banco, cliente de juego, daemon de Gradle)
    # deja `build/` a medias y luego el fallo se atribuye al test que estabamos corriendo. Se mata
    # SOLO lo que es de este proyecto (marker `organellium` / `fml.modFolders`), nunca `killall`.
    #
    # [DELTA] (2026-11-21 bis) **SOLO LO VIEJO, Y CON LISTA DE EXCEPCION.** Matar cualquier java del
    # proyecto al arrancar un test se llevaba por delante un cliente de juego legitimo del General (o
    # el cliente de OTRO worktree). Dos filtros:
    #   - `MinAgeMin`: el proceso tiene que tener MAS de X minutos. Un cliente recien abierto se
    #     respeta; un zombi de una corrida anterior (que lleva media hora colgado) no.
    #   - `Excepto`: lista de excepciones. Una entrada NUMERICA es un PID (no se toca ni aunque sea
    #     viejo); una entrada de texto se compara como subcadena del command line (p.ej. la ruta de
    #     otro worktree: `organellium-luz2`).
    # Devuelve `@{ Muertos = <pid...>; Saltados = <"pid (motivo)"...> }` para que el log diga por que
    # no se toco lo que no se toco. (o_-)
    param(
        [int]$MinAgeMin = 20,
        [string[]]$Excepto = @()
    )
    $muertos = @()
    $saltados = @()
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object {
        $_.CommandLine -match "organellium" -or $_.CommandLine -match "fml.modFolders"
    } | ForEach-Object {
        $cmd = $_.CommandLine
        $edadMin = [int]((Get-Date) - $_.CreationDate).TotalMinutes
        $esExcepcion = $false
        $motivo = ''
        foreach ($e in $Excepto) {
            if ([string]::IsNullOrWhiteSpace($e)) { continue }
            $n = 0
            if ([int]::TryParse($e, [ref]$n)) {
                if ($n -eq [int]$_.ProcessId) { $esExcepcion = $true; $motivo = "PID $n en la lista"; break }
            } elseif ($cmd -like ("*" + $e + "*")) {
                $esExcepcion = $true; $motivo = "coincide con '$e'"; break
            }
        }
        if ($esExcepcion) { $saltados += ("{0} ({1})" -f $_.ProcessId, $motivo); return }
        if ($edadMin -lt $MinAgeMin) {
            $saltados += ("{0} ({1} min, por debajo del umbral de {2})" -f $_.ProcessId, $edadMin, $MinAgeMin)
            return
        }
        Stop-ProcessTree -ProcessId $_.ProcessId
        $muertos += $_.ProcessId
    }
    Start-Sleep -Seconds 1
    return @{ Muertos = $muertos; Saltados = $saltados }
}

# [DELTA] (2026-11-21) EL CORTE TIENE QUE LLEVARSE EL ARBOL, NO EL `cmd`.
#
# `Start-Process -FilePath cmd.exe -ArgumentList "/c gradlew.bat ..."` deja al java como NIETO del
# cmd: `Stop-Process -Id $proc.Id` solo mata el padre y el `java` sigue corriendo (escribiendo en
# `build/`, con el mundo abierto, con el device de Vulkan tomado). `taskkill /T` recorre el arbol y
# `/F` lo fuerza. Es el mismo criterio que el watchdog de `scripts/luz_captura.ps1`. (o_-)
function Stop-ProcessTree {
    param([int]$ProcessId)
    & taskkill.exe /T /F /PID $ProcessId 2>&1 | Out-Null
    Start-Sleep -Milliseconds 300
    # Red de seguridad: si el PID ya no existe `taskkill` no hace nada y esto tampoco.
    if (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue) {
        Stop-Process -Id $ProcessId -Force -ErrorAction SilentlyContinue
    }
}

function New-ReportDir {
    $ts = Get-Date -Format "yyyyMMdd_HHmmss"
    $dir = "$MasterTestReports\$ts"
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    return $dir
}

function Write-Report {
    param([string]$Dir, [string]$Mode, [hashtable]$Result)
    $json = $Result | ConvertTo-Json -Depth 5
    $json | Set-Content -Path "$Dir\result.json" -Encoding UTF8
    $md = "# Master Test Report`n`n"
    $md += "- Mode: $Mode`n"
    $md += "- Timestamp: $(Get-Date)`n"
    $md += "- ExitCode: $($Result.ExitCode)`n"
    $md += "- Duration: $($Result.DurationSec)s`n"
    $md += "- Gate: $($Result.Gate)`n"
    $md += "- Pass: $($Result.Pass)`n"
    $md | Set-Content -Path "$Dir\summary.md" -Encoding UTF8
}

# [DELTA] (2026-10-29) EL REQUEST SE ESCRIBE EN TODAS LAS RUTAS QUE SONDEA EL AUTOPILOT.
#
# POR QUE: el runner arranca el cliente con `cmd /c cd /d <raiz> && gradlew.bat ...`, asi que el
# directorio de juego del cliente (`--gameDir .`) resuelve a la RAIZ del repo, no al modulo. Medido:
# `Prepare-*` escribia en `organellium-neoforge\run\benchmark-request.txt`, el autopilot sondeaba
# `.\benchmark-request.txt` y `.\run\benchmark-request.txt`, no lo encontraba, se declaraba INERTE y
# el cliente se quedaba EN EL MENU para siempre. El sintoma parecia "el master-test se cuelga".
#
# Escribir en las tres rutas (las mismas que limpia `Clean-RequestFiles`) hace el arranque
# INDEPENDIENTE DEL CWD, que es lo unico que se puede garantizar desde aqui. (x_x)
function Write-RequestFile {
    param([string]$Contenido)
    $rutas = @(
        "$MasterTestRoot\benchmark-request.txt",
        "$MasterTestRoot\run\benchmark-request.txt",
        "$MasterTestRoot\organellium-neoforge\benchmark-request.txt",
        "$MasterTestRoot\organellium-neoforge\run\benchmark-request.txt"
    )
    foreach ($p in $rutas) {
        $dir = Split-Path $p -Parent
        if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
        Set-Content -Path $p -Value $Contenido -Encoding ASCII
    }
}

function Prepare-ClientWorld {
    # Genera un request file para que el cliente cargue un mundo y tome una captura (auto-exit).
    $req = "$MasterTestRoot\organellium-neoforge\run\benchmark-request.txt"
    Remove-Item $req -Force -ErrorAction SilentlyContinue
    @"
mode=screenshot
seed=424242
view=8
daytime=6000
shots=1
wait=100
settle=10
cam=~ ~30 ~ 45 0
cmds=gamemode spectator
outdir=$MasterTestRoot/build/shots/auto
shot=auto
"@ | Set-Content -Path $req -Encoding ASCII
    $outDir = "$MasterTestRoot\build\shots\auto\screenshots"
    if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }
}

function Prepare-Paisaje {
    $dir = "$MasterTestRoot\build\shots\paisaje\screenshots"
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    Remove-Item "$dir\*.png" -Force -ErrorAction SilentlyContinue
    Remove-Item "$MasterTestRoot\organellium-neoforge\run\benchmark-request.txt" -Force -ErrorAction SilentlyContinue
    Write-RequestFile -Contenido @"
mode=screenshot
seed=424242
view=16
daytime=6000
shots=1
wait=200
settle=20
cam=~ ~30 ~ 45 0
cmds=gamemode spectator
outdir=<neoforge-workspace>/organellium/build/shots/paisaje
shot=paisaje
"@
}

function Verify-Paisaje {
    $pngDir = "$MasterTestRoot\build\shots\paisaje\screenshots"
    if (-not (Test-Path $pngDir)) { return $false }
    $pngs = Get-ChildItem $pngDir -Filter *.png -ErrorAction SilentlyContinue
    return ($pngs.Count -ge 1)
}

# [DELTA] (2026-10-29) L1.1: banco del LOD. Dos cosas que el banco de paisaje NO puede dar: la
# camara (el LOD vive a 1024+ bloques, asi que hay que mirar al horizonte desde alto) y un settle
# largo (el anillo se produce en el tick del servidor y se reconstruye al cruzar de chunk). (o_-)
function Prepare-Lod {
    $dir = "$MasterTestRoot\build\shots\lod\screenshots"
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    Remove-Item "$dir\*.png" -Force -ErrorAction SilentlyContinue
    Write-RequestFile -Contenido @"
mode=screenshot
seed=424242
view=12
daytime=6000
shots=1
wait=300
settle=700
shotstep=40
camseq=0 180 0 35 35
cmds=gamemode spectator
outdir=<neoforge-workspace>/organellium/build/shots/lod
shot=lod
"@
}

# [DELTA] (2026-10-29) L1.1: la puerta del LOD. No basta con que haya un PNG: un LOD que cae al
# camino plano tambien pinta. Se exige (a) captura, (b) la linea `[lod] mallas:` con `textura=true`
# y (c) `fallos=0`. Asi un respaldo silencioso se ve como fallo y no como exito. (o_O)
function Verify-Lod {
    $pngDir = "$MasterTestRoot\build\shots\lod\screenshots"
    if (-not (Test-Path $pngDir)) { return $false }
    $pngs = Get-ChildItem $pngDir -Filter *.png -ErrorAction SilentlyContinue
    if ($pngs.Count -lt 1) { return $false }
    # El runner redirige el stdout del cliente a `master-test/reports/<ts>/stdout.log`, asi que se
    # lee el reporte MAS RECIENTE (el de esta corrida) en vez de un fichero fijo que ya no existe.
    $rep = Get-ChildItem $MasterTestReports -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $rep) { return $false }
    $out = Join-Path $rep.FullName "stdout.log"
    if (-not (Test-Path $out)) { return $false }
    $content = Get-Content $out -Raw
    if ($content -notmatch "\[lod\] mallas:.*textura=true") { return $false }
    # `fallos=` solo sale en la linea periodica (cada 240 draws): si no llego a imprimirse no se
    # puede exigir, pero si aparece TIENE que ser 0.
    if ($content -match "\[lod\] .*fallos=([1-9][0-9]*)") { return $false }

    # [DELTA] (2026-10-30) LA CAPTURA SE ABRE SOLA, Y UNA CAPTURA VACIA NO PASA.
    #
    # Dos cosas que costaban tiempo al General: (a) tenia que ir a buscar el PNG a mano, y una puerta
    # visual que nadie abre no es una puerta; (b) una imagen de cielo liso pasaba el gate porque el
    # gate solo miraba que el fichero existiera. Ahora se abre la captura mas reciente y se cuenta
    # cuantos colores distintos hay en una rejilla de 16x16: un cielo vacio da 1-3, un paisaje con
    # LOD da decenas. Es un gate de DANO (detecta "no se dibujo nada"), no de paridad. (o_-)
    $png = $pngs | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    Write-Host ("[lod] captura: {0}" -f $png.FullName) -ForegroundColor Cyan

    $colores = 0
    try {
        Add-Type -AssemblyName System.Drawing -ErrorAction Stop
        $bmp = [System.Drawing.Bitmap]::FromFile($png.FullName)
        try {
            $vistos = @{}
            for ($gy = 0; $gy -lt 16; $gy++) {
                for ($gx = 0; $gx -lt 16; $gx++) {
                    $px = [int]($gx * ($bmp.Width - 1) / 15)
                    $py = [int]($gy * ($bmp.Height - 1) / 15)
                    $vistos[$bmp.GetPixel($px, $py).ToArgb()] = 1
                }
            }
            $colores = $vistos.Count
        } finally { $bmp.Dispose() }
    } catch {
        Write-Host "[lod] no se pudo analizar la captura: $_" -ForegroundColor Yellow
    }

    Write-Host ("[lod] colores distintos (16x16): {0}" -f $colores) -ForegroundColor Cyan

    if ($colores -gt 0 -and $colores -lt 8) {
        Write-Host "[lod] FALLO: la captura es casi uniforme (cielo o un color plano)" -ForegroundColor Red
        return $false
    }

    try { Start-Process -FilePath $png.FullName | Out-Null } catch { Write-Host "[lod] no se pudo abrir la captura: $_" -ForegroundColor Yellow }

    return $true
}

# [DELTA] (2026-10-31) EL BANCO DE DANO. Prepara el mundo del banco (seed fija, vista 16) y deja
# que el cliente lo genere: la sonda `[dano]` publica los contadores en el log del cliente.
function Prepare-Dano {
    $dir = "$MasterTestRoot\build\shots\dano\screenshots"
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    Write-RequestFile -Contenido @"
mode=screenshot
seed=424242
view=16
daytime=6000
shots=1
wait=1200
settle=20
shotstep=600
gamemode=spectator
outdir=<neoforge-workspace>/organellium/build/shots/dano
shot=dano
"@
}

# [DELTA] (2026-10-31) LA PUERTA DEL BANCO DE DANO. No mira capturas: mira los CONTADORES de la
# ultima pasada, que son la evidencia. El gate es de DANO, no de paridad (L21): los umbrales son
# los de VANILLA medidos el 31-10 (ver `docs/architecture/banco-dano.md`), y lo que se exige es que
# NUESTRO motor no los pase. (o_O)
function Verify-Dano {
    $rep = Get-ChildItem $MasterTestReports -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $rep) { Write-Host "[dano] no hay carpeta de reporte"; return $false }
    $out = Join-Path $rep.FullName "stdout.log"
    if (-not (Test-Path $out)) { Write-Host "[dano] no hay stdout.log"; return $false }
    $content = Get-Content $out -Raw

    $m = [regex]::Matches($content,
        '\[dano\] pasada=(\d+) columnas=(\d+) sinSuperficie=(\d+) hueco=(\d+) flotantes=(\d+) biomaMal=(\d+) luzBaja=(\d+)')
    if ($m.Count -eq 0) {
        Write-Host "[dano] FALLO: no hay ninguna linea [dano] en el log (el banco no corrio)" -ForegroundColor Red
        return $false
    }

    $u = $m[$m.Count - 1]
    $columnas = [int]$u.Groups[2].Value
    $sinSup = [int]$u.Groups[3].Value
    $hueco = [int]$u.Groups[4].Value
    $flot = [int]$u.Groups[5].Value
    $bioma = [int]$u.Groups[6].Value
    $luz = [int]$u.Groups[7].Value

    Write-Host ("[dano] columnas={0} sinSuperficie={1} hueco={2} flotantes={3} biomaMal={4} luzBaja={5}" -f `
        $columnas, $sinSup, $hueco, $flot, $bioma, $luz) -ForegroundColor Cyan

    if ($columnas -lt 100) {
        Write-Host "[dano] FALLO: se miraron menos de 100 columnas (el mundo no estaba cargado)" -ForegroundColor Red
        return $false
    }

    $suites = Get-Content "$MasterTestRoot\master-test\suites.json" -Raw | ConvertFrom-Json
    $lim = $suites.modes.dano.limites

    $fallos = @()
    if ($sinSup -gt $lim.sinSuperficie) { $fallos += "sinSuperficie=$sinSup > $($lim.sinSuperficie)" }
    if ($bioma -gt $lim.biomaMal) { $fallos += "biomaMal=$bioma > $($lim.biomaMal)" }
    if ($hueco -gt $lim.huecoPct * $columnas / 100) { $fallos += "hueco=$hueco > $($lim.huecoPct)% de $columnas" }
    if ($flot -gt $lim.flotantesPct * $columnas / 100) { $fallos += "flotantes=$flot > $($lim.flotantesPct)% de $columnas" }
    if ($luz -gt $lim.luzBajaPct * $columnas / 100) { $fallos += "luzBaja=$luz > $($lim.luzBajaPct)% de $columnas" }

    if ($fallos.Count -gt 0) {
        foreach ($f in $fallos) { Write-Host "[dano] FALLO: $f" -ForegroundColor Red }
        return $false
    }

    Write-Host "[dano] OK: el mundo no tiene mas dano que el de vanilla" -ForegroundColor Green
    return $true
}

function Verify-VisualSuite {
    $out = "$MasterTestRoot\build\visual-suite.out"
    if (-not (Test-Path $out)) { return $false }
    $content = Get-Content $out -Raw
    if ($content -notmatch " passed! ") { return $false }
    $failed = ([regex]::Matches($content, " failed! ")).Count
    return ($failed -eq 0)
}

function Run-MemVariant {
    param([string]$Label, [string[]]$JvmFlags, [int]$DurationSec = 90)
    Clean-RequestFiles
    $logFile = "$MasterTestRoot\mem-variant-$Label.out"
    $jfrFile = "$MasterTestRoot\mem-variant-$Label.jfr"
    if (Test-Path $logFile) { Remove-Item $logFile -Force }
    if (Test-Path $jfrFile) { Remove-Item $jfrFile -Force }

    $flagsStr = ($JvmFlags -join " ")
    $jfrFlag = "-XX:StartFlightRecording=name=mem$Label,settings=profile,duration=${DurationSec}s,filename=$jfrFile"
    $allFlags = "$flagsStr -XX:+UnlockDiagnosticVMOptions -XX:+HeapDumpOnOutOfMemoryError -XX:NativeMemoryTracking=summary -XX:+PrintNMTStatistics $jfrFlag"

    $env:JAVA_TOOL_OPTIONS = $allFlags
    # Usar runServer (mas ligero y rapido que runClient) para pruebas de memoria
    # Usar JDK 25 para el daemon (reconoce CompactObjectHeaders etc.)
    $jdk25 = "C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot"
    $bat = "cd /d $MasterTestRoot && set `"JAVA_HOME=$jdk25`" && set `"PATH=$jdk25\bin;%PATH%`" && gradlew.bat --offline --no-daemon -Dorganellium.benchmark.expected=false :organellium-neoforge:runServer"
    $proc = Start-Process -FilePath "cmd.exe" -ArgumentList "/c $bat > $logFile 2>&1" -WorkingDirectory $MasterTestRoot -PassThru

    Start-Sleep -Seconds $DurationSec
    if (-not $proc.HasExited) {
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 3
    }

    $nmtTotal = 0
    $nmtNative = 0
    if (Test-Path $logFile) {
        $content = Get-Content $logFile -Raw
        if ($content -match "Total:\s*reserved=([\d,]+),\s*committed=([\d,]+)") {
            $nmtTotal = [int](([int]($matches[2] -replace ",","")) / 1024)
        }
    }

    return @{
        Label = $Label
        Flags = $JvmFlags
        NmtTotalKB = $nmtTotal
        JfrFile = $jfrFile
        LogFile = $logFile
    }
}

function Invoke-MemAB {
    param([string]$SuitesPath = "$MasterTestRoot\master-test\suites.json")
    $suites = Get-Content $SuitesPath -Raw | ConvertFrom-Json
    $cfg = $suites.modes.'mem-ab'
    $duration = $cfg.durationSec

    Clean-RequestFiles
    $reportDir = New-ReportDir
    $start = Get-Date

    $varA = Run-MemVariant -Label "A" -JvmFlags @() -DurationSec $duration
    Clean-RequestFiles
    Start-Sleep -Seconds 5
    $varB = Run-MemVariant -Label "B" -JvmFlags $cfg.variants.B.flags -DurationSec $duration

    $deltaKB = $varB.NmtTotalKB - $varA.NmtTotalKB
    $deltaPct = if ($varA.NmtTotalKB -gt 0) { [math]::Round(($deltaKB / $varA.NmtTotalKB) * 100, 2) } else { 0 }

    $result = @{
        Mode = "mem-ab"
        VariantA = $varA
        VariantB = $varB
        DeltaTotalKB = $deltaKB
        DeltaPct = $deltaPct
        Gate = "memDeltaPositive"
        Pass = ($deltaKB -lt 0)
    }

    $json = $result | ConvertTo-Json -Depth 5
    $json | Set-Content -Path "$reportDir\result.json" -Encoding UTF8

    $md = "# Mem A/B Report`n`n"
    $md += "- Variant A (sin flags): NMT total = $($varA.NmtTotalKB) KB`n"
    $md += "- Variant B (con flags): NMT total = $($varB.NmtTotalKB) KB`n"
    $md += "- Delta: $deltaKB KB ($deltaPct%)`n"
    $md += "- Veredicto: $(if ($result.Pass) { 'B mejor (menos memoria)' } else { 'B no mejora o empeora' })`n"
    $md += "- JFR A: $($varA.JfrFile)`n"
    $md += "- JFR B: $($varB.JfrFile)`n"
    $md | Set-Content -Path "$reportDir\summary.md" -Encoding UTF8

    Write-Host "Mem A/B: A=$($varA.NmtTotalKB)KB B=$($varB.NmtTotalKB)KB Delta=$deltaKB KB ($deltaPct%) Pass=$($result.Pass)"
    Write-Host "Report: $reportDir"
    return $result
}

function Invoke-MasterTest {
    param([string]$Mode, [string]$SuitesPath = "$MasterTestRoot\master-test\suites.json")
    $suites = Get-Content $SuitesPath -Raw | ConvertFrom-Json
    $modeCfg = $suites.modes.$Mode
    if (-not $modeCfg) {
        Write-Error "Modo desconocido: $Mode"
        return
    }

    Clean-RequestFiles
    $reportDir = New-ReportDir
    $start = Get-Date

    # [DELTA] (2026-11-21) EL TOPE DE CUALQUIER TEST: `defaultTimeoutSec` del suites.json manda; si
    # no esta, el DEFAULT del codigo ($MasterTestTimeoutSec). Un modo puede endurecerlo o aflojarlo
    # con su propio `timeoutSec`, pero ninguno corre sin tope. (o_-)
    $topeDefecto = $MasterTestTimeoutSec
    if ($null -ne $suites.defaultTimeoutSec) { $topeDefecto = [int]$suites.defaultTimeoutSec }

    $exitCode = 0
    $pass = $true
    # [DELTA] (2026-11-21) si el corte fue por TOPE, el reporte lo dice (no un 124 mudo).
    $timeoutHit = $false

    if ($modeCfg.preScript) {
        $preFn = $modeCfg.preScript
        & $preFn
    }

    if ($modeCfg.sequence) {
        foreach ($m in $modeCfg.sequence) {
            $r = Invoke-MasterTest -Mode $m -SuitesPath $SuitesPath
            if (-not $r.Pass) { $pass = $false }
        }
        $exitCode = if ($pass) { 0 } else { 1 }
    } else {
        if ($Mode -eq "mem-ab") {
            $r = Invoke-MemAB -SuitesPath $SuitesPath
            $pass = $r.Pass
            $exitCode = if ($pass) { 0 } else { 1 }
        } else {
            $cmd = $modeCfg.command
            $outFile = "$reportDir\stdout.log"
            # [DELTA] (2026-11-21) TOPE PARA CUALQUIER TEST: si el modo no declara `timeoutSec` se
            # usa el DEFAULT. Sin esto, `$null * 1000 = 0` y `WaitForExit(0)` no espera nada.
            $timeoutSec = $topeDefecto
            if ($modeCfg.timeoutSec) { $timeoutSec = [int]$modeCfg.timeoutSec }
            $timeoutMs = $timeoutSec * 1000
            # [DELTA] (2026-11-21) RED DE SEGURIDAD ANTES DE LANZAR: un java de una corrida anterior
            # bloquea `build/` y el fallo apareceria como si fuera de ESTE test. Solo se toca lo VIEJO
            # (umbral `cleanup.minAgeMin`) y se respeta la lista de excepciones (`cleanup.excepto`:
            # PIDs numericos o subcadenas del command line, p.ej. otro worktree).
            $minAge = 20
            if ($null -ne $suites.cleanup.minAgeMin) { $minAge = [int]$suites.cleanup.minAgeMin }
            $excepto = @()
            if ($suites.cleanup.excepto) { $excepto = @($suites.cleanup.excepto) }
            $fantasmas = Stop-ProjectProcesses -MinAgeMin $minAge -Excepto $excepto
            if ($fantasmas.Muertos.Count -gt 0) {
                Write-Host ("[seguridad] zombis de corridas anteriores matados (>" + $minAge + " min): " +
                    ($fantasmas.Muertos -join ', ')) -ForegroundColor Yellow
            }
            if ($fantasmas.Saltados.Count -gt 0) {
                Write-Host ("[seguridad] respetados: " + ($fantasmas.Saltados -join '; ')) -ForegroundColor DarkGray
            }
            $proc = Start-Process -FilePath "cmd.exe" -ArgumentList "/c cd /d $MasterTestRoot && $cmd > `"$outFile`" 2>&1" -WorkingDirectory $MasterTestRoot -PassThru
            $finished = $proc.WaitForExit($timeoutMs)
            if (-not $finished) {
                # [DELTA] (2026-11-21) `Stop-Process` solo mataba el `cmd`: el java (nieto) quedaba
                # vivo. Ahora se corta el ARBOL entero por PID.
                Stop-ProcessTree -ProcessId $proc.Id
                $exitCode = 124
                $pass = $false
                $timeoutHit = $true
                Write-Host ("TIMEOUT: modo '" + $Mode + "' supero " + $timeoutSec + "s. Arbol del PID " +
                    $proc.Id + " matado (cmd + gradle + java).") -ForegroundColor Red
            } else {
                $exitCode = $proc.ExitCode
            }
            # [DELTA] (2026-10-29) LOS MODOS DE BANCO NO SE GATEAN POR EL CODIGO DE SALIDA. El cliente
            # de benchmark se cierra SOLO al terminar (`Benchmark complete - exiting for harness`), y
            # su salida arrastra un fast-fail nativo (0xC0000409, sin hs_err) DESPUES de haber
            # capturado: el codigo de salida miente sobre el resultado. Lo que decide es el
            # `postScript`, que mira la EVIDENCIA (capturas + lineas del log). Un modo lo pide con
            # `"ignoreExitCode": true` en `suites.json`. (x_x)
            if ($modeCfg.ignoreExitCode -and $exitCode -ne 0) { $exitCode = 0 }
            if ($modeCfg.postScript) {
                $postFn = $modeCfg.postScript
                $postResult = & $postFn
                if (-not $postResult) { $pass = $false; $exitCode = 1 }
            }
            if ($exitCode -ne 0) { $pass = $false }
            if (Test-Path $outFile) {
                $tail = Get-Content $outFile -Tail 20 -ErrorAction SilentlyContinue
                # [DELTA] (2026-10-29) OJO: `$result` NO EXISTE todavia aqui abajo; se guarda en una
                # local y se mete en el hashtable cuando se crea. Antes esto petaba con "No se puede
                # indizar en una matriz nula" en TODOS los modos, y como la excepcion ocurre antes de
                # `Write-Report`, el reporte se escribia sin cola y el modo se daba por fallido. (x_x)
                $stdoutTail = ($tail -join "`n")
            }
        }
    }

    $duration = (Get-Date) - $start
    $result = @{
        Mode = $Mode
        ExitCode = $exitCode
        DurationSec = [math]::Round($duration.TotalSeconds, 2)
        Gate = $modeCfg.gate
        Pass = $pass
    }
    if ($stdoutTail) { $result["StdoutTail"] = $stdoutTail }
    # [DELTA] (2026-11-21) el tope aplicado y si se disparo: sin esto, "ExitCode 124" no distingue
    # "el test fallo" de "el test no termino nunca".
    if ($modeCfg.command) {
        $result["TimeoutSec"] = $(if ($modeCfg.timeoutSec) { [int]$modeCfg.timeoutSec } else { $topeDefecto })
        $result["TimeoutHit"] = $timeoutHit
    }
    if ($Mode -ne "mem-ab") {
        Write-Report -Dir $reportDir -Mode $Mode -Result $result
    }
    Write-Host "Mode=$Mode ExitCode=$exitCode Duration=$($result.DurationSec)s Pass=$pass Report=$reportDir"
    return $result
}

# [DELTA] (2026-11-14) LA PUERTA DEL MEDIDOR DE FRAME (`[perfil]`).
#
# QUE HACE: lee las lineas `[perfil]` del stdout del cliente y publica la tabla ORDENADA POR PESO en
# `perfil.md` y por consola. La aritmetica NO vive aqui: vive en `scripts/lib/perfil_resumen.ps1`, la
# MISMA que usa la sesion larga (`scripts/perfil_sesion.ps1`). Dos copias del parser se separan a la
# primera de cambio y entonces los dos numeros dejan de ser comparables, que es lo unico que se le
# pide a un medidor.
#
# QUE EXIGE: EVIDENCIA (que la sonda haya publicado), no un umbral de fps (eso depende de la maquina).
# Si la corrida es la sesion larga, se cuentan solo las muestras DESPUES de la marca `BARRIDO INICIO`:
# sin eso, las ventanas de la carga del mundo (24-83 fps, `resto` = 80-92 %) mandan en la media.
function Verify-Perfil {
    $rep = Get-ChildItem $MasterTestReports -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $rep) { Write-Host "[perfil] no hay directorio de reporte" -ForegroundColor Red; return $false }
    $out = Join-Path $rep.FullName "stdout.log"
    if (-not (Test-Path $out)) { Write-Host "[perfil] no hay stdout.log" -ForegroundColor Red; return $false }

    . (Join-Path $MasterTestRoot "scripts\lib\perfil_resumen.ps1")
    $lineas = Get-Content $out -Encoding UTF8
    $res = Get-PerfilResumen -Lineas $lineas
    if ($res.Ventanas -lt 3) {
        Write-Host ("[perfil] FALLO: solo {0} muestras (se exigen 3). La sonda no llego a publicar: revisar -Dorganellium.perfil=true" -f $res.Ventanas) -ForegroundColor Red
        return $false
    }
    $md = Format-PerfilResumen -Resumen $res -Titulo "PERFIL DE FRAME"
    $destino = Join-Path $rep.FullName "perfil.md"
    $md | Set-Content -Path $destino -Encoding UTF8
    Write-Host ("  tabla => {0}" -f $destino) -ForegroundColor Cyan
    return $true
}

# ---------------------------------------------------------------------------------------------------
# [DELTA] LUMINA 2.0 (2026-11-19) LAS PUERTAS DE LA LUZ DENTRO DEL MASTER-TEST.
#
# POR QUE: "todo test debe ser parte del master-test" (el General). Las puertas de LUMINA viven en
# scripts sueltos (`luz_captura.ps1`, `lumina_g12.ps1`, `cache_hit.py`) y un script que no esta en el
# master-test es un script que un dia deja de correr y nadie se entera.
#
# LAS TRES COSAS QUE SE PUEDEN GATEAR HOY, y ninguna exige el OJO:
#   - `luz-unit`: los tests JUnit del paquete de luz (sin GPU, ~1 min).
#   - `luz-escena`: una captura canonica (`-Escena sala`) y el veredicto del propio arnes: shaders
#     compilados sin rotos y foto escrita. Es el gate de "el motor arranca y dibuja".
#   - `luz-g12`: el acierto del cache de disco (fria + caliente sobre el MISMO mundo). Es LENTO
#     (dos corridas) y por eso no esta en `luz-all` por defecto... esta SI: es la puerta que mas veces
#     se ha creido medida sin medirse.
# ---------------------------------------------------------------------------------------------------

# El worktree de las corridas del banco (NO el del jugador): ver `luz_captura.ps1 -Wt`.
$LuzWorktree = "<neoforge-workspace>\organellium-luz2"

function Verify-LuzEscena {
    param([string]$Tag = "master-escena")
    $log = Join-Path $LuzWorktree ("build/" + $Tag + ".log")
    if (-not (Test-Path $log)) {
        Write-Host ("[luz-escena] FALLO: no hay log " + $log) -ForegroundColor Red
        return $false
    }
    $roto = Select-String -Path $log -Pattern 'rotos=([1-9]\d*)' | Select-Object -Last 1
    if ($roto) {
        Write-Host ("[luz-escena] FALLO: shaders ROTOS -> " + $roto.Line.Trim()) -ForegroundColor Red
        return $false
    }
    # [DELTA] T14 (2026-11-19): si la camara no se aplico, la foto es de OTRO sitio (el spawn) y la
    # corrida NO vale. Medido dos veces hoy: el `tp` se perdia y el log decia "escena aplicada".
    $cam = Select-String -Path $log -Pattern '\[Shot\] FALLO: la camara' | Select-Object -Last 1
    if ($cam) {
        Write-Host ("[luz-escena] FALLO: la camara no se aplico -> " + $cam.Line.Trim()) -ForegroundColor Red
        return $false
    }
    $sp = Select-String -Path $log -Pattern 'spirv. pedidos' | Select-Object -Last 1
    if ($sp) { Write-Host ("  " + $sp.Line.Trim()) }
    $foto = Select-String -Path $log -Pattern 'Saved screenshot' | Select-Object -Last 1
    if (-not $foto) {
        Write-Host "[luz-escena] FALLO: la corrida no escribio la foto" -ForegroundColor Red
        return $false
    }
    Write-Host ("  " + $foto.Line.Trim()) -ForegroundColor Green
    return $true
}

function Verify-LuzBorde {
    param([string]$Tag = "master-borde")
    $log = Join-Path $LuzWorktree ("build/" + $Tag + ".log")
    if (-not (Test-Path $log)) {
        Write-Host ("[luz-borde] FALLO: no hay log " + $log) -ForegroundColor Red
        return $false
    }
    $roto = Select-String -Path $log -Pattern 'rotos=([1-9]\d*)' | Select-Object -Last 1
    if ($roto) {
        Write-Host ("[luz-borde] FALLO: shaders ROTOS -> " + $roto.Line.Trim()) -ForegroundColor Red
        return $false
    }
    # [DELTA] T14 (2026-11-19): la camara perdida invalida la foto (ver Verify-LuzEscena).
    $cam = Select-String -Path $log -Pattern '\[Shot\] FALLO: la camara' | Select-Object -Last 1
    if ($cam) {
        Write-Host ("[luz-borde] FALLO: la camara no se aplico -> " + $cam.Line.Trim()) -ForegroundColor Red
        return $false
    }
    # [DELTA] 2026-11-22 (chequeo de estado) ESTE MODO ESTA OBSOLETO Y LO DICE.
    #
    # Antes exigia la linea `[escalera] n=.. raices=..` como prueba de que la luz lejana existia de
    # verdad (landmine 102: una foto perfecta con la cola apagada no prueba nada). La escalera se
    # BORRO ENTERA en S3 (20-11, 4.728 lineas: su cola leia luz vieja y usaba Chebyshev), asi que esa
    # linea no puede aparecer y el modo fallaba SIEMPRE con un mensaje que parecia una regresion. Un
    # gate que no puede pasar esconde los que si (y `luz-all` lo heredaba: no podia pasar nunca).
    #
    # Lo que queda por medir aqui es la LUZ LEJANA, y NO se recupera con `far.reach` ni `far.gain`
    # (medido: a 86/134/180 bloques R-B = 0,0000 porque el gather solo mira emisores a +-32). Exige
    # la AGREGACION JERARQUICA de S5; entonces esta funcion se reescribe contra SU telemetria y el
    # modo vuelve a `luz-all`. (x_x)
    Write-Host ("[luz-borde] OBSOLETO: la escalera se borro en S3 (20-11); la luz lejana exige S5 " +
        "(agregacion jerarquica, docs/plans/luz-campo-medio.md 10). La foto NO se juzga.") -ForegroundColor Yellow
    $foto = Select-String -Path $log -Pattern 'Saved screenshot' | Select-Object -Last 1
    if ($foto) {
        Write-Host ("  " + $foto.Line.Trim()) -ForegroundColor DarkGray
    }
    return $false
    return $true
}

function Verify-CacheRevisita {
    param([string]$Tag = "master-revisita", [int]$Gate = 512)
    $log = Join-Path $LuzWorktree ("build/" + $Tag + ".log")
    if (-not (Test-Path $log)) {
        Write-Host ("[luz-revisita] FALLO: no hay log de la escena " + $log) -ForegroundColor Red
        return $false
    }
    # [DELTA] S5-A3 (2026-11-22): EL CACHE EN UNA SESION. La escena `visita` entra, sube 300 bloques y
    # vuelve con el MISMO mundo y la MISMA caja, asi que no hay dos corridas que comparar (que es lo que
    # hizo invalido al G12 en el banco). El veredicto y el desglose de la rama que falle los da
    # `scripts/cache_revisita.py`. (o_-)
    $out = & python (Join-Path $MasterTestRoot "scripts/cache_revisita.py") $log '--gate' $Gate 2>&1
    $out | ForEach-Object { Write-Host ("  " + $_) }
    $codigo = $LASTEXITCODE
    if ($codigo -eq 0) { Write-Host "[luz-revisita] PASA" -ForegroundColor Green; return $true }
    Write-Host "[luz-revisita] NO PASA (o sin linea de cache)" -ForegroundColor Red
    return $false
}

function Verify-LuzG12 {
    param([string]$Tag = "master-g12", [double]$Gate = 95)
    $logCal = Join-Path $LuzWorktree ("build/" + $Tag + "-h3.log")
    if (-not (Test-Path $logCal)) {
        Write-Host ("[luz-g12] FALLO: no hay log de la corrida caliente " + $logCal) -ForegroundColor Red
        return $false
    }
    $out = & python (Join-Path $MasterTestRoot "scripts/cache_hit.py") $logCal '--gate' $Gate 2>&1
    $out | ForEach-Object { Write-Host ("  " + $_) }
    $codigo = $LASTEXITCODE
    if ($codigo -eq 0) { Write-Host "[luz-g12] PASA" -ForegroundColor Green; return $true }
    Write-Host "[luz-g12] NO PASA (o sin linea de cache)" -ForegroundColor Red
    return $false
}
