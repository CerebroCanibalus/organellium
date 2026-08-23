@echo off
setlocal EnableDelayedExpansion

:: Organellium - WorldGen Profiling Harness (W2.0, plan v3)
::
:: Runs ONE Organellium client on a FRESH world (unique seed per run) with the
:: deterministic spectator autopilot flying over ungenerated terrain. The F7
:: server harness (OrganelliumServerHarness) logs TPS/MSPT + per-phase chunk
:: metrics every 100 ticks to logs/latest.log.
::
:: Output: build\worldgen-profile-<seed>.txt with all [Harness] lines +
:: the final phase breakdown. This is the data that decides W2 vs W4 priority.
::
:: Usage: profileWorldgen.bat [--dur 60] [--dir +X]
::
:: NOTA ENCODING: este archivo DEBE permanecer en ASCII puro + CRLF (ver
:: benchmark.bat - cmd.exe con codepage no-ASCII pierde las etiquetas goto).

title Organellium WorldGen Profiling (W2.0)

cd /d "%~dp0\.."

echo ============================================
echo   Organellium WorldGen Profiling (W2.0)
echo ============================================
echo.

:: --- Configurables ---
set "DUR=60"
set "DIR=+X"
set "FASTPATH_ARGS="
set "EXTRA_ARGS="
set "REGEN=false"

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
    goto :parse
)
if /i "%~1"=="--fastpath" (
    :: A/B de paridad W2-SURFACE: off pasa -Dorganellium.surface.fastpath=false
    if /i "%~2"=="off" set "FASTPATH_ARGS=-Dorganellium.surface.fastpath=false"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--seed" (
    :: W2.5: seed FIJA por convencion (default 1024 = benchmark.bat).
    set "SEED=%~2"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--regen" (
    :: W2.5: borra el mundo bench antes de abrir -> worldgen fresco pre-entrada.
    set "REGEN=true"
    shift
    goto :parse
)
if /i "%~1"=="--extra" (
    :: P1: flags -D arbitrarios para el JVM hijo (ej. paridad dump).
    :: Uso: --extra "-Dorganellium.parity.dump=true -Dorganellium.parity.label=A"
    set "EXTRA_ARGS=%~2"
    shift
    shift
    goto :parse
)
if /i "%~1"=="--help" (
    echo Uso: profileWorldgen.bat [--dur 60] [--dir +X] [--seed 1024] [--regen] [--fastpath on^|off] [--extra "flags"]
    echo   --dur N          segundos de vuelo generador (default 60)
    echo   --dir D          direccion del vuelo (default +X)
    echo   --seed N         seed fija del mundo bench (default 1024 - convencion A/B)
    echo   --regen          borra el mundo bench antes de abrir (worldgen fresco)
    echo   --fastpath off   desactiva los section fast paths de SURFACE (A/B paridad)
    echo   --extra "..."    flags -D adicionales para el JVM hijo (paridad, etc.)
    exit /b 0
)
shift
goto :parse
:parse_done

:: --- Seed FIJA por convencion (decision General 2026-08-22) ---
:: Un solo seed para TODOS los A/B: mismo terreno entre runs y commits.
:: --regen repuebla el mundo desde cero (worldgen pre-entrada real).
if not defined SEED set "SEED=1024"

echo Config:
echo   Duracion : %DUR%s de vuelo generador
echo   Direccion: %DIR%
echo   Seed     : %SEED% (FIJA - convencion A/B)
echo   Regen    : %REGEN%
echo.

:: --- Limpiar request anterior ---
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"

:: --- Config de render identica al benchmark (comparabilidad) ---
copy /y "scripts\benchmark-options.txt" "organellium-neoforge\run\options.txt" > nul

:: --- Request file ---
> "organellium-neoforge\run\benchmark-request.txt" echo dir=%DIR%
>> "organellium-neoforge\run\benchmark-request.txt" echo dur=%DUR%
>> "organellium-neoforge\run\benchmark-request.txt" echo seed=%SEED%
if /i "%REGEN%"=="true" >> "organellium-neoforge\run\benchmark-request.txt" echo regen=true
echo [PROFILE] Request escrito: dir=%DIR% dur=%DUR% seed=%SEED% regen=%REGEN%
echo.

:: --- Ejecutar el cliente (el autopilot crea el mundo y vuela) ---
echo [PROFILE] Arrancando cliente Organellium (cierra solo al terminar)...
if not "%FASTPATH_ARGS%"=="" echo [PROFILE] Modo A/B: %FASTPATH_ARGS%
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
    "$ErrorActionPreference='Stop';" ^
    "$p = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c gradlew.bat :organellium-neoforge:runClient -Dorganellium.benchmark.file=true %FASTPATH_ARGS% %EXTRA_ARGS% > build-profile.log 2>&1' -WindowStyle Minimized -PassThru -Wait;" ^
    "Write-Host ('[PROFILE] Cliente terminado (exit ' + $p.ExitCode + ')');"

:: --- Limpiar request ---
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"

:: --- Extraer telemetria del latest.log ---
set "OUT=build\worldgen-profile-%SEED%.txt"
if not exist build mkdir build

powershell -NoProfile -ExecutionPolicy Bypass -Command "$log = 'organellium-neoforge\run\logs\latest.log'; if (-not (Test-Path $log)) { Write-Error 'latest.log no encontrado'; exit 1 }; $lines = Get-Content $log | Select-String -SimpleMatch '[Harness]' | ForEach-Object { $_.Line }; $header = @('=== WorldGen Profile (W2.0) ===', 'Seed : %SEED%', 'Flight: %DIR% %DUR%s', ('Generated: ' + (Get-Date -Format 'yyyy-MM-dd HH:mm:ss')), ''); $header + $lines | Set-Content -Path '%OUT%' -Encoding UTF8"
echo [PROFILE] Telemetria extraida a %OUT%

echo.
echo ============================================
echo   RESUMEN - ultimas 3 ventanas del harness
echo ============================================
powershell -NoProfile -Command "Get-Content '%OUT%' | Select-Object -Last 30"
echo.
echo Reporte completo: %OUT%
echo.

endlocal
