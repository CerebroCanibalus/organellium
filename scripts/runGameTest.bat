@echo off
setlocal EnableDelayedExpansion

:: Organellium Run Game Tests Script
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.
:: Define ORGANELLIUM_GAMETEST_TIMEOUT_MIN=N para limitar la corrida a N minutos (default 12).
:: El script FUERZA la terminacion del arbol de procesos (gradlew -> daemon -> cliente)
:: si se supera el timeout, para no quedar colgado aunque los tests pasen o fallen.

title Organellium Run Game Tests
cd /d "%~dp0\.."

echo ============================================
echo   Organellium — Run Game Tests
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

:: Timeout de seguridad (minutos). Evita que la ventana se quede colgada si el
:: cliente de MC no termina tras los tests.
if not defined ORGANELLIUM_GAMETEST_TIMEOUT_MIN (
    set "ORGANELLIUM_GAMETEST_TIMEOUT_MIN=12"
)
set /a "GT_TIMEOUT_MS=ORGANELLIUM_GAMETEST_TIMEOUT_MIN*60*1000"

echo [RUN] Iniciando game tests...
echo [RUN] Timeout de seguridad: %ORGANELLIUM_GAMETEST_TIMEOUT_MIN% minutos
echo.

:: Ejecutar Gradle envuelto en un timeout de seguridad que MATA el arbol de
:: procesos (gradlew -> Gradle daemon -> cliente MC) si se excede el tiempo.
powershell -ExecutionPolicy Bypass -NoProfile -Command "try { $timeout = %GT_TIMEOUT_MS%; $psi = New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName = 'cmd'; $psi.Arguments = '/c gradlew :organellium-neoforge:runGameTestCiClient'; $psi.WorkingDirectory = '%CD%'; $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $false; $psi.RedirectStandardError = $false; $proc = [System.Diagnostics.Process]::Start($psi); if (-not $proc.WaitForExit($timeout)) { Write-Host '[WARN] Game tests truncados por timeout de seguridad despues de %ORGANELLIUM_GAMETEST_TIMEOUT_MIN% min.' -ForegroundColor Yellow; taskkill /F /T /PID $proc.Id | Out-Null; exit 124; } else { exit $proc.ExitCode; } } catch { Write-Host '[ERROR] ' $_ -ForegroundColor Red; exit 1 }"

set "EXIT_CODE=%ERRORLEVEL%"
if %EXIT_CODE% neq 0 (
    if %EXIT_CODE%==124 (
        echo.
        echo [WARN] Game tests CANCELADOS por timeout de seguridad (arbol de procesos terminado).
    ) else (
        echo.
        echo [ERROR] Los game tests terminaron con codigo %EXIT_CODE%
    )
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
