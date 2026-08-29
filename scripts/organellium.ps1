# organellium.ps1 - dispatcher principal para herramientas del mod.
# Uso: powershell -File organellium.ps1 <subcomando> [flags]
#      o via shim: organellium.bat <subcomando>

[CmdletBinding()]
param(
    [Parameter(Mandatory=$true, Position=0)][string]$Command,
    [Parameter(ValueFromRemainingArguments=$true)][string[]]$Rest
)

$ErrorActionPreference = 'Continue'
$ScriptRoot = Split-Path -Parent $PSCommandPath  # scripts/
$RepoRoot   = Split-Path -Parent $ScriptRoot
$LibDir     = Join-Path $ScriptRoot 'lib'
$RunDir     = Join-Path $RepoRoot 'organellium-neoforge\run'
$LogsDir    = Join-Path $RunDir 'logs'

# NOTA: los scripts de lib tienen [Parameter(Mandatory)], no se pueden dot-source.
# Se invocan con & que les da su propio scope.

function Show-Usage {
@'
USO: organellium <subcomando> [flags]

  build               Compilar.
  clean               Limpia caches.
  gametest [--filter] Ejecutar gametests.
  run [--vanilla|--bench|--extra "..."]  Lanza el cliente.
  profile [--dur N] [--seed S] [--regen] [--extra "..."]  Vuelo worldgen.
  ab <mode>           A/B (perf | parity).
  verify-docs         Verificar paths docs vs repo.
  diagnostics <tool>  read-flight | compare-parity.
  extract [args]      Extractor MC 1.21.1.
  checkpoint <act>    tag | list | restore.
  status              Resumen rapido.
  help [subcomando]   Este menu o detalle de un subcomando.

Examples:
  organellium build
  organellium profile --seed 1024 --regen --extra "-Dorganellium.profile.surface=true"
  organellium gametest --filter CauceGameTest
'@
}

function Do-Build {
    & "$LibDir\run_gradle_task.ps1" -Task 'build' @Rest
    exit $LASTEXITCODE
}

function Do-Clean {
    & "$LibDir\run_gradle_task.ps1" -Task 'clean' @Rest
    exit $LASTEXITCODE
}

function Do-GameTest {
    $prefix = $null
    for ($i = 0; $i -lt $Rest.Count; $i++) {
        if ($Rest[$i] -eq '--filter' -and ($i + 1) -lt $Rest.Count) {
            $prefix = $Rest[$i + 1]
            break
        }
    }
    $args = @()
    if ($prefix) { $args += "-Porganellium.testPrefix=`"$prefix`"" }
    & "$LibDir\run_gradle_task.ps1" -Task 'runGameTestCiClient' -TimeoutSec 300 @args
    exit $LASTEXITCODE
}

function Do-Run {
    $mode = 'normal'
    $extra = @()
    for ($i = 0; $i -lt $Rest.Count; $i++) {
        switch ($Rest[$i]) {
            '--vanilla' { $mode = 'vanilla' }
            '--bench'   { $mode = 'bench' }
            '--extra'   {
                if (($i + 1) -lt $Rest.Count) {
                    $extra += $Rest[($i + 1)..($Rest.Count - 1)]
                    break
                }
            }
            default { $extra += $Rest[$i] }
        }
    }
    switch ($mode) {
        'vanilla' {
            & "$LibDir\run_gradle_task.ps1" -Task 'runVanillaClient' -TimeoutSec 120 @extra
        }
        'bench' {
            & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec 120 @(@('-Dorganellium.benchmark=true') + $extra)
        }
        default {
            & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec 120 @extra
        }
    }
    exit $LASTEXITCODE
}

function Do-Profile {
    $dur  = 60
    $seed = 1024
    $regen = $false
    $extra = @()

    for ($i = 0; $i -lt $Rest.Count; $i++) {
        switch ($Rest[$i]) {
            '--dur'   { if (($i + 1) -lt $Rest.Count) { $dur = [int]$Rest[$i + 1]; $i++ } }
            '--seed'  { if (($i + 1) -lt $Rest.Count) { $seed = [int]$Rest[$i + 1]; $i++ } }
            '--regen' { $regen = $true }
            '--extra' {
                if (($i + 1) -lt $Rest.Count) {
                    # --extra puede pasarse multiples veces. Cada llamada agrega
                    # un item (un argumento, ya sea "-Dk=v" o varios si se splitearon).
                    # Si el siguiente token empieza con - o tiene espacios, va como uno.
                    $next = $Rest[$i + 1]
                    if ($next -match '^-' -or $next -match '\s') {
                        $extra += $next
                    } else {
                        # Toker simple: split por espacios (soporta "-Da=1 -Db=2")
                        $extra += $next -split '\s+'
                    }
                    $i++
                }
            }
            default { $extra += $Rest[$i] }
        }
    }

    # Filtrar vacios.
    $extra = @($extra | Where-Object { $_ -ne '' -and $_ -ne $null })

    Write-Host "[INFO] profile dur=$dur seed=$seed regen=$regen"
    if ($extra.Count -gt 0) { Write-Host "[INFO] extra: $($extra -join ' ')" }

    & "$LibDir\write_request.ps1" -Dir '+X' -Dur $dur -Seed $seed -Regen:$regen

    # Timeout duro: profile normalmente dura <30s pero el juego crashea al exit.
    # 60s (dur+30) es suficiente para vuelos cortos.
    $timeoutSec = $dur + 30
    if ($extra.Count -gt 0) {
        & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec -ExtraArgs $extra
    } else {
        & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec
    }
    exit $LASTEXITCODE
}

function Do-Ab {
    # Parsear flags hasta encontrar --name (lo demas se pasa al script Python).
    # Forma: organellium ab --name X --config-a "..." --config-b "..." --dur N --seed S [--regen] [--reuse-logs DIR] [--threshold PCT]
    if ($Rest.Count -eq 0) {
        Write-Host "Uso: organellium ab --name X --config-a 'flags' --config-b 'flags' [--mode teleport|flight] [--dur N] [--stay N] [--seed S] [--regen] [--threshold PCT] [--reuse-logs DIR] [--out-dir DIR]" -ForegroundColor Yellow
        Write-Host ""
        Write-Host "Ejecuta 2 vuelos con configs distintas, parsea logs, y genera reporte CSV + legible." -ForegroundColor Gray
        Write-Host ""
        Write-Host "Modo teleport (default, +estable): teletransporta a 3 ubicaciones lejanas y mide stay segundos en cada una." -ForegroundColor Gray
        Write-Host "Modo flight (legacy): vuelo recto continuo, comportamiento previo." -ForegroundColor Gray
        Write-Host ""
        Write-Host "Ejemplos:" -ForegroundColor Gray
        Write-Host '  organellium ab --name "Threading off vs on" \'
        Write-Host '    --config-a "-Dorganellium.threading.phases=off" \'
        Write-Host '    --config-b "-Dorganellium.threading.phases=surface,carvers"'
        Write-Host ""
        Write-Host '  organellium ab --name "Smooth ON vs OFF" --mode teleport --stay 10 --regen \'
        Write-Host '    --config-a "-Dorganellium.smoothSending=false" \'
        Write-Host '    --config-b "-Dorganellium.smoothSending=true"'
        Write-Host ""
        Write-Host "Output: build/ab/<timestamp>_<name>/ con logs + metrics.json + comparison.csv + report.txt" -ForegroundColor Gray
        return
    }
    $py = Join-Path $ScriptRoot 'organellium_ab.py'
    if (-not (Test-Path $py)) {
        Write-Host "[ERROR] no existe: $py" -ForegroundColor Red
        return
    }
    & python $py @Rest
    exit $LASTEXITCODE
}

function Do-VerifyDocs {
    $ps1 = Join-Path $ScriptRoot 'verify_docs.ps1'
    if (Test-Path $ps1) { & powershell -NoProfile -ExecutionPolicy Bypass -File $ps1 }
    else { Write-Host "[ERROR] no existe: $ps1" -ForegroundColor Red }
}

function Do-Diagnostics {
    if ($Rest.Count -eq 0) {
        Write-Host "Uso: organellium diagnostics <tool>" -ForegroundColor Yellow
        Write-Host "  read-flight    - lee logs de vuelo y muestra resumen"
        Write-Host "  compare-parity - compara dos dumps de paridad"
        return
    }
    $tool = $Rest[0]
    $ps1 = Join-Path $ScriptRoot "$tool.ps1"
    if (Test-Path $ps1) {
        $restArgs = if ($Rest.Count -gt 1) { $Rest[1..($Rest.Count - 1)] } else { @() }
        & powershell -NoProfile -ExecutionPolicy Bypass -File $ps1 @restArgs
    } else {
        Write-Host "[ERROR] no existe: $ps1" -ForegroundColor Red
    }
}

function Do-Extract {
    $py = Join-Path $ScriptRoot 'organellium-extract.py'
    if (Test-Path $py) {
        & python $py @Rest
    } else {
        Write-Host "[ERROR] no existe: $py" -ForegroundColor Red
    }
}

function Do-Checkpoint {
    $act = if ($Rest.Count -gt 0) { $Rest[0] } else { '' }
    switch ($act) {
        'list'    { & git tag --list }
        { $_ -like 'restore*' } {
            $name = if ($Rest.Count -gt 1) { $Rest[1] } else { '' }
            if ($name) {
                Write-Host "[WARN] esto descarta cambios no commiteados!" -ForegroundColor Yellow
                & git reset --hard $name
            } else { Write-Host "Uso: organellium checkpoint restore <tag>" }
        }
        default {
            if ($act -and $act -notin @('tag', 'list', 'restore')) {
                & git tag -a $act -m "Checkpoint $act"
                Write-Host "[OK] tag creada: $act"
            } else {
                Write-Host "Uso: organellium checkpoint <act>" -ForegroundColor Yellow
                Write-Host "  tag <nombre>      crear tag anotada"
                Write-Host "  list              listar tags"
                Write-Host "  restore <tag>     git reset --hard <tag>"
            }
        }
    }
}

function Do-Status {
    Write-Host ""
    Write-Host "============================================================" 
    Write-Host "  Organellium status"
    Write-Host "============================================================"
    Write-Host "Branch:"
    & git branch --show-current 2>&1 | ForEach-Object { Write-Host "  $_" }
    Write-Host "Last commits:"
    & git log --oneline -5 2>&1 | ForEach-Object { Write-Host "  $_" }
    Write-Host "Tags (ultimas):"
    & git tag --sort=-creatordate | Select-Object -First 5 | ForEach-Object { Write-Host "  $_" }
    Write-Host "Logs:"
    if (Test-Path (Join-Path $LogsDir 'latest.log')) {
        Write-Host "  $LogsDir\latest.log"
    } else {
        Write-Host "  (sin log)"
    }
    Write-Host ""
}

# === Entry point ===
switch ($Command) {
    'build'         { Do-Build }
    'clean'         { Do-Clean }
    'gametest'      { Do-GameTest }
    'run'           { Do-Run }
    'profile'       { Do-Profile }
    'ab'            { Do-Ab }
    'verify-docs'   { Do-VerifyDocs }
    'diagnostics'   { Do-Diagnostics }
    'extract'       { Do-Extract }
    'checkpoint'    { Do-Checkpoint }
    'status'        { Do-Status }
    { $_ -in @('help', '-h', '--help') } {
        if ($Rest.Count -gt 0) {
            # Detalle por subcomando (sintetico)
            Write-Host "Detalle de '$($Rest[0])': ver codigo fuente (scripts\organellium.ps1 -> Do-$($Rest[0].Substring(0,1).ToUpper()+$Rest[0].Substring(1)))"
        } else {
            Show-Usage
        }
    }
    default {
        Write-Host "[ERROR] subcomando desconocido: $Command" -ForegroundColor Red
        Write-Host ""
        Show-Usage
        exit 1
    }
}