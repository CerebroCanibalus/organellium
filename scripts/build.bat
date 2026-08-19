@echo off
setlocal EnableDelayedExpansion

:: Organellium Build Script
:: Compila el mod con Gradle usando daemon, cache y paralelismo.
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.
:: Define ORGANELLIUM_BUILD_TIMEOUT_MIN=N para limitar el build a N minutos (default 30).

title Organellium Build

cd /d "%~dp0\.."

echo ============================================
echo   Organellium — Build
echo ============================================
echo.

:: Buscar Java 21+ si JAVA_HOME no esta definido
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

    echo [WARN] No se encontro JDK 21+ local. Gradle descargara uno via toolchain.
) else (
    echo [INFO] JAVA_HOME=%JAVA_HOME%
)

:java_found
if defined JAVA_HOME (
    set "PATH=%JAVA_HOME%\bin;%PATH%"
)

:: Timeout de seguridad (minutos). Evita que la ventana se quede truncada si Gradle no termina.
if not defined ORGANELLIUM_BUILD_TIMEOUT_MIN (
    set "ORGANELLIUM_BUILD_TIMEOUT_MIN=10"
)
set /a "BUILD_TIMEOUT_MS=ORGANELLIUM_BUILD_TIMEOUT_MIN*60*1000"

set "START_TIME=%time%"

echo [BUILD] Iniciando compilacion...
echo [BUILD] Timeout de seguridad: %ORGANELLIUM_BUILD_TIMEOUT_MIN% minutos
echo.

:: Ejecutar Gradle envuelto en un timeout de seguridad via PowerShell.
:: Si el build supera el timeout, se fuerza la terminacion del proceso.
set "GRADLE_ARGS=build %*"

powershell -ExecutionPolicy Bypass -NoProfile -Command "try { $timeout = %BUILD_TIMEOUT_MS%; $psi = New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName = 'cmd'; $psi.Arguments = '/c gradlew %GRADLE_ARGS%'; $psi.WorkingDirectory = '%CD%'; $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $false; $psi.RedirectStandardError = $false; $proc = [System.Diagnostics.Process]::Start($psi); if (-not $proc.WaitForExit($timeout)) { Write-Host '[WARN] Build truncado por timeout de seguridad despues de %ORGANELLIUM_BUILD_TIMEOUT_MIN% min.' -ForegroundColor Yellow; taskkill /F /T /PID $proc.Id | Out-Null; exit 124; } else { exit $proc.ExitCode; } } catch { Write-Host '[ERROR] ' $_ -ForegroundColor Red; exit 1 }"

set "EXIT_CODE=%ERRORLEVEL%"
set "END_TIME=%time%"

echo.
echo ============================================
if %EXIT_CODE%==0 (
    echo   Build COMPLETADO exitosamente
) else if %EXIT_CODE%==124 (
    echo   Build CANCELADO por timeout de seguridad
) else (
    echo   Build FALLIDO con codigo %EXIT_CODE%
)
echo   Inicio:  %START_TIME%
echo   Fin:     %END_TIME%
echo ============================================

:: Si no se pidio pausa, cerrar automaticamente tras unos segundos para evitar ventanas truncadas.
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
