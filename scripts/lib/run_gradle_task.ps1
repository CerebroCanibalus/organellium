# run_gradle_task.ps1 - wrapper de gradlew con propagacion REAL del exit code.
# Uso: . ".\lib\run_gradle_task.ps1" -Task build [-ExtraArgs @("arg1","arg2")]
# Devuelve el mismo exit code que gradlew.
#
# LECCION: el juego crashea al salir tras BenchmarkAutoPilot (exit -1073740791,
# STATUS_STACK_BUFFER_OVERRUN). El dump se escribe ANTES del crash, pero
# gradlew queda esperando al JVM zombie. Solucion: timeout duro via Wait-Process.
# Si el proceso no responde en $TimeoutSec, matamos java+gradlew.

param(
    [Parameter(Mandatory=$true)][string]$Task,
    [string[]]$ExtraArgs = @(),
    [int]$TimeoutSec = 0,  # 0 = sin timeout; >0 = timeout duro
    [string]$Project = 'organellium-neoforge',  # subproyecto gradle (vanilla-baseline para A/B baseline)
    # [DELTA] P8-ter (2026-10-21): invalidar el CACHE DE CONFIGURACION de Gradle.
    # POR QUE (el bug que hacia mentir al A/B): el bloque `runs { }` del build.gradle.kts reenvia
    # los flags con `providers.systemProperty(...)`. Con el cache de configuracion REUSADO, ese
    # bloque NO se re-evalua => el `systemProperty` cacheado (el valor de la corrida ANTERIOR) se
    # aplica al cliente => el flag llega con el valor VIEJO y PISA al archivo del juego (que es la
    # fuente que el instrumento escribe). Medido el 2026-10-21: la corrida "N=1" arranco con
    # `lattice=4` (el log lo dice) => la tabla de FPS era de otra cosa.
    # El precio: unos segundos mas de arranque (el cache se rehace).
    [switch]$NoConfigCache
)

$ErrorActionPreference = 'Continue'
$ScriptRoot = Split-Path -Parent $PSScriptRoot  # scripts/
$RepoRoot   = Split-Path -Parent $ScriptRoot    # raiz del repo
$LogPath    = Join-Path $RepoRoot 'build\last-gradle.log'
$LogDir     = Split-Path -Parent $LogPath

if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir -Force | Out-Null }

$gradleArgs = @(":$Project`:$Task") + $ExtraArgs
# [DELTA] P8-ter (2026-10-21): el flag va ANTES de la tarea (Gradle lo acepta en cualquier orden,
# pero el cache se invalida igual; lo importante es que este en la MISMA invocacion).
if ($NoConfigCache) { $gradleArgs = @('--no-configuration-cache') + $gradleArgs }

Write-Host "[INFO] gradlew $($gradleArgs -join ' ')"
Write-Host "[INFO] log: $LogPath"

Push-Location $RepoRoot

# Special handling para runClient/runVanillaClient/runGameTestCiClient:
# estos corren el juego, que CRASHEA al exit (-1073740791) tras benchmark.
# El dump se escribe ANTES del crash; solo necesitamos que gradlew retorne.
if ($Task -in @('runClient','runVanillaClient','runGameTestCiClient') -and $TimeoutSec -gt 0) {
    Write-Host "[INFO] runClient task: hard timeout $TimeoutSec s (esperado crash de JVM)"
    $proc = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', "gradlew.bat $($gradleArgs -join ' ') > `"$LogPath`" 2>&1") -WindowStyle Hidden -PassThru
    $waited = $proc.WaitForExit($TimeoutSec * 1000)
    if (-not $waited) {
        Write-Host "[WARN] gradlew no respondio en $TimeoutSec s; matando el arbol del run"
        # Matar SOLO el arbol del cmd.exe lanzado (cmd -> gradlew.bat -> java).
        # NUNCA `Get-Process java | Stop-Process`: se lleva por delante el daemon de
        # Gradle y, peor, deja el JVM del juego a medias con el mundo y latest.log
        # BLOQUEADOS -> el siguiente run aborta con "Failed to read level ... data"
        # (bug observado 2026-09-19).
        & taskkill.exe /T /F /PID $proc.Id 2>&1 | Out-Null
        Start-Sleep -Seconds 2
        $ec = -1073740791  # simular crash code
    } else {
        $ec = $proc.ExitCode
    }
} else {
    try {
        & ".\gradlew.bat" @gradleArgs 2>&1 | Tee-Object -FilePath $LogPath
        $ec = $LASTEXITCODE
    } finally {
        Pop-Location
    }
}

Pop-Location

if ($ec -ne 0 -and $ec -ne -1073740791) {
    Write-Host "[ERROR] gradlew exit=$ec (ver $LogPath)" -ForegroundColor Red
} elseif ($ec -eq -1073740791) {
    Write-Host "[INFO] gradlew termino con crash esperado de JVM (-1073740791); dumps en disco" -ForegroundColor Yellow
}

# Para tasks que generan dumps, exit 0 SIEMPRE que el dump se escribio EN ESTA CORRIDA.
# CHEQUEO DE RECENCIA (fix P6 2026-10-05): con `Test-Path` crudo, los 28 dumps
# historicos de parity-*.txt en build\ hacian que TODO run devolviera exit 0,
# enmascarando crashes (medido: gametest FAILED devolvio exit=0).
if ($Task -in @('runClient','runVanillaClient','runGameTestCiClient')) {
    $recentDump = Get-ChildItem "build\parity-*.txt" -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -gt (Get-Date).AddMinutes(-10) } |
        Select-Object -First 1
    if ($recentDump) {
        Write-Host "[INFO] dump de paridad fresco de esta corrida ($($recentDump.Name)); retornando exito" -ForegroundColor Green
        $ec = 0
    }
}

exit $ec