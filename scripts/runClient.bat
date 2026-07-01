@echo off
setlocal EnableDelayedExpansion

:: Organellium Run Client Script
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.
:: Define ORGANELLIUM_VANILLA=1 para ejecutar sin Organellium (baseline vanilla puro).

title Organellium Run Client
cd /d "%~dp0\.."

echo ============================================
echo   Organellium Run Client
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

if defined ORGANELLIUM_VANILLA (
    echo [RUN] Iniciando cliente MODO VANILLA (sin Organellium)
    call gradlew :vanilla-baseline:runClient
    goto :done
)

echo [RUN] Iniciando cliente con Cauce Chunk Renderer activo
echo.
call gradlew :organellium-neoforge:runClient
:done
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