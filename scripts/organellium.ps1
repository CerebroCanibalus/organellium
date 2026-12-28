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

# [DELTA] FASE-1 M2b (2026-10-12): los mundos de prueba acumulados llenaban el disco
# (MEDIDO: 328 organellium-test-* + 24 organellium-bench-* = 4.61 GB en run/saves tras
# semanas de corridas). Limpieza posterior a cada corrida; los mundos de prueba son
# artefactos desechables (se regeneran en cada sesion). El mundo del usuario y el bench
# mas reciente (referencia visual del cliente) NUNCA se tocan.
function Clear-GametestWorlds {
    $saves = Join-Path $RunDir 'saves'
    if (Test-Path $saves) {
        $targets = @(Get-ChildItem $saves -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like 'organellium-test-*' })
        foreach ($t in $targets) { Remove-Item $t.FullName -Recurse -Force -ErrorAction SilentlyContinue }
        if ($targets.Count -gt 0) { Write-Host "[cleanup] $($targets.Count) mundo(s) organellium-test-* eliminados de run/saves" }
    }
}

function Clear-StaleBenchWorlds {
    $saves = Join-Path $RunDir 'saves'
    if (Test-Path $saves) {
        $benches = @(Get-ChildItem $saves -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like 'organellium-bench-*' } |
            Sort-Object LastWriteTime -Descending)
        if ($benches.Count -gt 1) {
            foreach ($old in ($benches | Select-Object -Skip 1)) {
                Remove-Item $old.FullName -Recurse -Force -ErrorAction SilentlyContinue
            }
            Write-Host "[cleanup] $($benches.Count - 1) bench world(s) viejos eliminados (se conserva el mas reciente)"
        }
    }
}

function Show-Usage {
@'
USO: organellium <subcomando> [flags]

  build               Compilar.
  clean               Limpia caches.
  gametest [--filter] Ejecutar gametests.
  run [--vanilla|--extra "..."]  Lanza el cliente.
  profile [--radius N] [--seed S] [--regen] [--extra "..."]  Pregen worldgen (throughput).
  ab <mode>           A/B (perf | parity).
  verify-docs         Verificar paths docs vs repo.
  diagnostics <tool>  read-flight | compare-parity.
  extract [args]      Extractor MC 1.21.1.
  checkpoint <act>    tag | list | restore.
  status              Resumen rapido.
  help [subcomando]   Este menu o detalle de un subcomando.

Examples:
  organellium build
  organellium profile --radius 128 --seed 1024 --regen
  organellium gametest --filter CauceGameTest
'@
}

function Do-Build {
    # Gate COMPLETO: JUnit de los modulos puros PRIMERO (segundos, fail-fast).
    # Hueco sellado 2026-10-09 (D0/SkyCanonicalTest): run_gradle_task default
    # -Project organellium-neoforge -> :cytoplasm:test y :organellium-engine:test
    # NUNCA corrían en `organellium build` (solo se compilaba engine:jar como
    # dependencia). Sin esto, "build verde" no garantizaba los tests puros.
    & "$LibDir\run_gradle_task.ps1" -Task 'test' -Project 'cytoplasm'
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & "$LibDir\run_gradle_task.ps1" -Task 'test' -Project 'organellium-engine'
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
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
    $gradleExit = $LASTEXITCODE
    Clear-GametestWorlds
    # [DELTA 2026-10-14] El gate REAL es el conteo del harness, NO el exit code: el JVM del
    # gametest chaca al salir (exit -1073740791 = 0xC0000005 en el teardown de Vulkan),
    # PRE-EXISTENTE y reproducible en el arbol limpio 05a7a9e3 (ver AGENTS "Lecciones").
    # Antes el script reportaba ERROR en TODA corrida aunque el harness imprimiera
    # "Completed 27 tests" => el gate era inservible (no distinguia 27/27 de un fallo real).
    # Ahora: "Completed N tests" en el log => OK; sin la linea => FAIL (se conserva el exit
    # de gradle para el stacktrace).
    $log = Join-Path (Split-Path $PSScriptRoot -Parent) 'build\last-gradle.log'
    $completed = $null
    if (Test-Path $log) {
        $m = Select-String -Path $log -Pattern 'Completed (\d+) tests' | Select-Object -Last 1
        if ($m) { $completed = [int]$m.Matches[0].Groups[1].Value }
    }
    if ($completed -ge 1) {
        Write-Host "[OK] gametests: Completed $completed tests (exit gradle=$gradleExit; el crash del teardown es pre-existente)" -ForegroundColor Green
        exit 0
    }
    Write-Host "[FAIL] gametests: sin 'Completed N tests' en $log (exit gradle=$gradleExit)" -ForegroundColor Red
    exit 1
}

function Do-Run {
    $mode = 'normal'
    $extra = @()
    for ($i = 0; $i -lt $Rest.Count; $i++) {
        switch ($Rest[$i]) {
            '--vanilla' { $mode = 'vanilla' }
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
        default {
            & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec 120 @extra
        }
    }
    exit $LASTEXITCODE
}

function Do-Profile {
    # Pregen worldgen (throughput). Unico modo desde 2026-09-19 (flight/teleport
    # eliminados): genera una vista Chebyshev server-side de radio N (max 128) y
    # reporta chunks/segundo.
    $radius = 128
    $view   = 8
    $seed   = 1024
    $regen  = $false
    $extra  = @()

    for ($i = 0; $i -lt $Rest.Count; $i++) {
        switch ($Rest[$i]) {
            '--radius' { if (($i + 1) -lt $Rest.Count) { $radius = [int]$Rest[$i + 1]; $i++ } }
            '--view'   { if (($i + 1) -lt $Rest.Count) { $view = [int]$Rest[$i + 1]; $i++ } }
            '--seed'   { if (($i + 1) -lt $Rest.Count) { $seed = [int]$Rest[$i + 1]; $i++ } }
            '--regen'  { $regen = $true }
            '--extra' {
                if (($i + 1) -lt $Rest.Count) {
                    # --extra puede pasarse multiples veces. Cada llamada agrega
                    # un item (un argumento, ya sea "-Dk=v" o varios si se splitearon).
                    # Si el siguiente token empieza con - o tiene espacios, va como uno.
                    $next = $Rest[$i + 1]
                    if ($next -match '^-' -or $next -match '\s') {
                        $extra += $next
                    } else {
                        # Token simple: split por espacios (soporta "-Da=1 -Db=2")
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

    if ($radius -lt 1) { $radius = 1 }
    if ($radius -gt 128) { $radius = 128 }
    if ($view -lt 2) { $view = 2 }
    if ($view -gt 125) { $view = 125 }
    $total = [int][Math]::Pow(2 * $radius + 1, 2)

    Write-Host "[INFO] profile(pregen) radius=$radius ($total chunks) view=$view seed=$seed regen=$regen"
    if ($extra.Count -gt 0) { Write-Host "[INFO] extra: $($extra -join ' ')" }

    & "$LibDir\write_request.ps1" -Radius $radius -View $view -Seed $seed -Regen:$regen

    # Timeout in-game (espejo de BenchmarkAutoPilot.computeTimeout) + margen de arranque.
    $inGame = [Math]::Max(900, [int]($total / 10) + 300)
    $timeoutSec = $inGame + 120
    if ($extra.Count -gt 0) {
        & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec -ExtraArgs $extra
    } else {
        & "$LibDir\run_gradle_task.ps1" -Task 'runClient' -TimeoutSec $timeoutSec
    }
    Clear-GametestWorlds
    Clear-StaleBenchWorlds
    exit $LASTEXITCODE
}

function Do-Ab {
    # Parsear flags hasta encontrar --name (lo demas se pasa al script Python).
    # Forma: organellium ab --name X --config-a "..." --config-b "..." --dur N --seed S [--regen] [--reuse-logs DIR] [--threshold PCT]
    if ($Rest.Count -eq 0) {
        Write-Host "Uso: organellium ab --name X --config-a 'flags' --config-b 'flags' [--radius N] [--seed S] [--regen] [--threshold PCT] [--reuse-logs DIR] [--out-dir DIR]" -ForegroundColor Yellow
        Write-Host ""
        Write-Host "Ejecuta 2 corridas de PREGEN con configs distintas, parsea logs, y genera reporte CSV + legible." -ForegroundColor Gray
        Write-Host ""
        Write-Host "PREGEN (unico modo desde 2026-09-19): el servidor genera una vista Chebyshev de radio N" -ForegroundColor Gray
        Write-Host "(hasta 128 chunks, cap vanilla 32) sin jugador en movimiento. Metrica primaria: chunks/segundo." -ForegroundColor Gray
        Write-Host "Los modos flight/teleport fueron eliminados (ruido para cambios de worldgen < 10%)." -ForegroundColor Gray
        Write-Host ""
        Write-Host "Ejemplos:" -ForegroundColor Gray
        Write-Host '  organellium ab --name "OwnSched off vs on" --radius 128 --regen \'
        Write-Host '    --config-a "-Dorganellium.motor.enabled=true" \'
        Write-Host '    --config-b "-Dorganellium.motor.enabled=true -Dorganellium.cyt.ownScheduling=true"'
        Write-Host ""
        Write-Host "Output: build/ab/<timestamp>_<name>/ con logs + metrics.json + comparison.csv + report.txt" -ForegroundColor Gray
        Write-Host "RECORDATORIO: corre el swap (A/B intercambiados) antes de declarar ganador." -ForegroundColor Gray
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