@echo off
setlocal EnableDelayedExpansion

:: Organellium Run Game Tests with JFR Profiling
:: Usa la API programática de JFR dentro del gametest (más confiable que flags JVM)

title Organellium Game Tests + JFR Profiling
cd /d "%~dp0\.."

echo ============================================
echo   Organellium — Game Tests + JFR Profiling
echo ============================================
echo.

if not defined JAVA_HOME (
    echo [INFO] JAVA_HOME no definido. Buscando JDK 21+...

    for /d %%J in (
        "%ProgramFiles%\Eclipse Adoptium\jdk-*"
        "%ProgramFiles%\Java\jdk-*"
        "%ProgramFiles%\Microsoft\jdk-*"
        "%ProgramFiles%\Amazon Corretto\jdk*"
        "%ProgramFiles(x86)%\Eclipse Adoptium\jdk-*"
        "%ProgramFiles(x86)%\Java\jdk-*"
    ) do (
        if exist "%%J\bin\java.exe" (
            set "JAVA_HOME=%%J"
            echo [INFO] JDK encontrado: %%J
            goto :java_found
        )
    )
)
:java_found
if defined JAVA_HOME set "PATH=%JAVA_HOME%\bin;%PATH%"

:: Activar JFR via system property (la API programática lo recoge)
set "JFR_FILE=build\engine-fill-profile.jfr"

echo [JFR] Archivo de salida: %JFR_FILE%
echo [JFR] Activación: via -Dorganellium.jfr.enabled=true
echo.

:: Crear directorio build si no existe
if not exist "build" mkdir build

:: Timeout de seguridad
if not defined ORGANELLIUM_GAMETEST_TIMEOUT_MIN (
    set "ORGANELLIUM_GAMETEST_TIMEOUT_MIN=15"
)
set /a "GT_TIMEOUT_MS=ORGANELLIUM_GAMETEST_TIMEOUT_MIN*60*1000"

echo [RUN] Iniciando game tests con JFR...
echo.

:: Ejecutar Gradle con system property para activar JFR
powershell -ExecutionPolicy Bypass -NoProfile -Command "try { $timeout = %GT_TIMEOUT_MS%; $psi = New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName = 'cmd'; $psi.Arguments = '/c gradlew :organellium-neoforge:runGameTestCiClient -Dorganellium.jfr.enabled=true -Dorganellium.engine.fill=true -Porganellium.testPrefix=EngineChunkFill --no-configuration-cache'; $psi.WorkingDirectory = '%CD%'; $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $false; $psi.RedirectStandardError = $false; $proc = [System.Diagnostics.Process]::Start($psi); if (-not $proc.WaitForExit($timeout)) { Write-Host '[WARN] Game tests truncados por timeout' -ForegroundColor Yellow; taskkill /F /T /PID $proc.Id | Out-Null; exit 124; } else { exit $proc.ExitCode; } } catch { Write-Host '[ERROR] ' $_ -ForegroundColor Red; exit 1 }"

set "EXIT_CODE=%ERRORLEVEL%"

echo.
if %EXIT_CODE% equ 0 (
    echo ============================================
    echo   JFR Recording completado
    echo ============================================
    echo.
    if exist "%JFR_FILE%" (
        echo Archivo: %JFR_FILE%
        for %%F in ("%JFR_FILE%") do echo Tamaño: %%~zF bytes
        echo.
        echo Para analizar:
        echo   1. jfr summary %JFR_FILE%
        echo   2. jfr print --events jdk.ExecutionSample %JFR_FILE% ^| head -100
        echo   3. Abrir con JDK Mission Control: jmc
        echo.
        echo Top hot methods:
        echo   jfr print --events jdk.ExecutionSample --json %JFR_FILE% ^| jq '.events[] | .stackTrace[] | .method.name' ^| sort | uniq -c | sort -rn | head -20
    ) else (
        echo [WARN] Archivo JFR no encontrado en %JFR_FILE%
        echo Buscando en otros lugares...
        dir /s /b *.jfr 2>nul
    )
) else (
    echo [ERROR] Game tests fallaron con código %EXIT_CODE%
)

if defined ORGANELLIUM_PAUSE_ON_EXIT (
    echo.
    echo Presiona cualquier tecla para salir...
    pause >nul
) else (
    echo.
    echo [INFO] Cerrando automaticamente en 5 segundos...
    powershell -NoProfile -Command "Start-Sleep -Seconds 5"
)

endlocal & exit /b %EXIT_CODE%
