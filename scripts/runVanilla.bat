@echo off
setlocal

title Organellium Vanilla Baseline
cd /d "%~dp0\.."

echo ============================================
echo   Vanilla Baseline (NeoForge puro)
echo ============================================
echo.
echo [RUN] Iniciando cliente SIN Organellium
echo [RUN] Modulo: :vanilla-baseline:runClient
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

call gradlew :vanilla-baseline:runClient

set "EXIT_CODE=%ERRORLEVEL%"
if %EXIT_CODE% neq 0 (
    echo.
    echo [ERROR] El cliente termino con codigo %EXIT_CODE%
)
if defined ORGANELLIUM_PAUSE_ON_EXIT (
    echo.
    pause
)
endlocal & exit /b %EXIT_CODE%
