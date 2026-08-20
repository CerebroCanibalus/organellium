@echo off
setlocal EnableDelayedExpansion

:: Organellium - A/B Benchmark Harness (Fase 1)
::
:: Ejecuta DOS clientes SECUENCIALMENTE (decision 2026-08-12: ejecucion paralela satura
:: CPU/GPU y ambos lados miden hardware compartido -> comparacion injusta. Secuencial
:: garantiza que cada lado tenga el hardware completo):
::   1) Organellium (runClient, con cauce+indirect+etc segun config)
::   2) Vanilla Baseline (vanilla-baseline:runClient, NeoForge puro + benchmark agent)
::
:: Ambos usan un MUNDO PERSISTENTE con la MISMA SEED (default 1024): la primera corrida
:: crea benchmark-<seed>, las siguientes lo REUTILIZAN (openLevel) -> sin stutter de
:: generacion de mundo durante la medicion. El agente vuela en linea recta (dir +X)
:: durante DUR segundos en modo espectador a velocidad fija; los primeros 10s son
:: WARM-UP (no se muestrean: world-gen/shader-compile no son representativos).
;;
:: La configuracion se pasa por ARCHIVO EN DISCO (benchmark-request.txt en el gameDir),
:: NO por -D del daemon de Gradle (reutilizacion de daemons hace la propagacion
:: no fiable - ver AGENTS.md Fase 1). Formato key=value, una por linea:
::   dir=+X
::   dur=30
::   seed=1024
::
:: Salida: CSV parseable en <gameDir>/benchmarks/. El harness cruza los dos logs y
:: reporta percentiles FPS (p50/p95/p99) + speedup.
::
:: NOTA ENCODING: este archivo DEBE permanecer en ASCII puro + CRLF. cmd.exe con code
:: page 850/936 desincroniza el parseo con caracteres UTF-8 multibyte y pierde las
:: etiquetas goto (sintoma: "El sistema no encuentra la etiqueta por lotes").

title Organellium A/B Benchmark (secuencial)

cd /d "%~dp0\.."

echo ============================================
echo   Organellium A/B Benchmark (secuencial)
echo ============================================
echo.

:: --- Configurables ---
set "DUR=30"
set "DIR=+X"
set "SEED=1024"
set "ORG_ARGS="

:: Parse args: --dur N --dir +X --seed N
:parse
if "%~1"=="" goto :parse_done
if /i "%~1"=="--dur" (
    set "DUR=%~2"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--dir" (
    set "DIR=%~2"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--seed" (
    set "SEED=%~2"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--profile" (
    set "ORG_ARGS=!ORG_ARGS! -Dorganellium.render.profiling=true"
    shift
    goto :parse
)
if /i "%~1"=="--parallel" (
    set "ORG_ARGS=!ORG_ARGS! -Dorganellium.engine.fill=true -Dorganellium.engine.noiseParallel=true"
    shift
    goto :parse
)
if /i "%~1"=="--help" (
    echo Uso: benchmark.bat [--dur 30] [--dir +X] [--seed 1024] [--profile]
    exit /b 0
)
shift
goto :parse
:parse_done

echo Config:
echo   Duracion : %DUR%s (incluye warm-up 10s no muestreado)
echo   Direccion: %DIR%
echo   Seed     : %SEED%
echo   Modo     : Secuencial (1 cliente a la vez)
echo.

:: --- Limpiar logs y requests anteriores (para no confundir el parseo) ---
if exist "organellium-neoforge\run\benchmarks" rd /s /q "organellium-neoforge\run\benchmarks"
if exist "vanilla-baseline\run\benchmarks" rd /s /q "vanilla-baseline\run\benchmarks"
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"
if exist "vanilla-baseline\run\benchmark-request.txt" del /q "vanilla-baseline\run\benchmark-request.txt"

:: --- Config de render IDENTICA en ambas instancias (paridad A/B) ---
:: Sin esto el vanilla corre rdist 12 + vsync + cap 120 y NO mide el renderer.
:: Nota: pauseOnLostFocus=false en el template -> minimizar NO pausa el benchmark.
echo [HARNESS] Config de render identica en ambas instancias (scripts\benchmark-options.txt):
echo   renderDistance=32 simDistance=21 vsync=off maxFps=260 mipmaps=4 pauseOnLostFocus=false
copy /y "scripts\benchmark-options.txt" "organellium-neoforge\run\options.txt" > nul
copy /y "scripts\benchmark-options.txt" "vanilla-baseline\run\options.txt" > nul

:: --- Escribir request files en disco (fuente de config para los agentes) ---
> "organellium-neoforge\run\benchmark-request.txt" echo dir=%DIR%
>> "organellium-neoforge\run\benchmark-request.txt" echo dur=%DUR%
>> "organellium-neoforge\run\benchmark-request.txt" echo seed=%SEED%
> "vanilla-baseline\run\benchmark-request.txt" echo dir=%DIR%
>> "vanilla-baseline\run\benchmark-request.txt" echo dur=%DUR%
>> "vanilla-baseline\run\benchmark-request.txt" echo seed=%SEED%
echo [HARNESS] Request files escritos (gameDir + benchmark-request.txt) en ambas instancias.
echo.

:: --- FASE 1: Organellium (el cliente se cierra solo con System.exit(0)) ---
echo [HARNESS] Instancia 1/2: Organellium
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
    "$ErrorActionPreference='Stop';" ^
    "Write-Host '  [HARNESS] Arrancando Organellium...';" ^
    "$p1 = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c gradlew.bat :organellium-neoforge:runClient -Dorganellium.benchmark.file=true !ORG_ARGS! > build-bench-org.log 2>&1' -WindowStyle Minimized -PassThru -Wait;" ^
    "Write-Host '  [HARNESS] Organellium terminado (exit ' + $p1.ExitCode + ')';"

echo.
echo [HARNESS] Organellium termino. 10s de pausa para que la GPU se libere.
powershell -NoProfile -Command "Start-Sleep -Seconds 10"

:: --- FASE 2: Vanilla Baseline ---
echo [HARNESS] Instancia 2/2: Vanilla Baseline
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
    "$ErrorActionPreference='Stop';" ^
    "Write-Host '  [HARNESS] Arrancando Vanilla Baseline...';" ^
    "$p2 = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c gradlew.bat :vanilla-baseline:runClient -Dvanillabaseline.benchmark.file=true > build-bench-vanilla.log 2>&1' -WindowStyle Minimized -PassThru -Wait;" ^
    "Write-Host '  [HARNESS] Vanilla terminado (exit ' + $p2.ExitCode + ')';"

:: --- Limpiar requests (no dejar triggers para runClient manual posterior) ---
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"
if exist "vanilla-baseline\run\benchmark-request.txt" del /q "vanilla-baseline\run\benchmark-request.txt"

echo.
echo [HARNESS] Ambas instancias terminaron. Cruzando logs...
echo.

:: --- Parseo y reporte ---
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
    "$ErrorActionPreference='Stop';" ^
    "$orgLog = Get-ChildItem 'organellium-neoforge\run\benchmarks\bench_*.csv' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1;" ^
    "$vanLog = Get-ChildItem 'vanilla-baseline\run\benchmarks\bench_*.csv' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1;" ^
    "if (-not $orgLog -or -not $vanLog) { Write-Error 'Missing benchmark CSV. One side did not complete.' };" ^
    "function Read-Bench($file) { " ^
    "  $samples = Get-Content $file.FullName | Where-Object { $_ -match '^\d+,\d+$' } | ForEach-Object { [int]($_ -split ',')[1] }; " ^
    "  if ($samples.Count -eq 0) { return $null }; " ^
    "  $s = $samples | Sort-Object; " ^
    "  function Pct($s, $q) { $i = [math]::Ceiling($q * $s.Count) - 1; if ($i -lt 0) { $i = 0 }; return [int]$s[$i] }; " ^
    "  [pscustomobject]@{ n=$n; min=$s[0]; p50=(Pct $s 0.50); p95=(Pct $s 0.95); p99=(Pct $s 0.99); avg=[math]::Round(($samples | Measure-Object -Average).Average,1) } " ^
    "};" ^
    "$o = Read-Bench $orgLog; $v = Read-Bench $vanLog;" ^
    "if (-not $o -or -not $v) { Write-Error 'Benchmark CSVs had no samples' };" ^
    "Write-Host '';" ^
    "Write-Host '=== REPORTE A/B (seed !SEED!, dur !DUR!s con warmup 10s, dir !DIR!) ===';" ^
    "Write-Host ('{0,-22} {1,8} {2,8} {3,8} {4,8} {5,8}' -f 'Metric','n','min','p50','p95','p99');" ^
    "Write-Host ('{0,-22} {1,8} {2,8} {3,8} {4,8} {5,8}' -f 'Organellium',$o.n,$o.min,$o.p50,$o.p95,$o.p99);" ^
    "Write-Host ('{0,-22} {1,8} {2,8} {3,8} {4,8} {5,8}' -f 'Vanilla baseline',$v.n,$v.min,$v.p50,$v.p95,$v.p99);" ^
    "$speedup = [math]::Round($o.p50 / $v.p50, 2);" ^
    "Write-Host ('');" ^
    "Write-Host ('Speedup p50 Organellium/vanilla: {0}x' -f $speedup);" ^
    "Write-Host ('');"

echo.
echo [HARNESS] Logs:
echo   Organellium : organellium-neoforge\run\benchmarks\bench_*.csv
echo   Vanilla     : vanilla-baseline\run\benchmarks\bench_*.csv
echo   Gradle log  : build-bench-org.log / build-bench-vanilla.log
echo.

endlocal & exit /b 0