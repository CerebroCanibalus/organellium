@echo off
setlocal EnableDelayedExpansion

:: Organellium Run Game Tests Script
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.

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

echo [RUN] Iniciando game tests...
call gradlew :organellium-neoforge:runGameTestCiClient

set "EXIT_CODE=%ERRORLEVEL%"
if %EXIT_CODE% neq 0 (
    echo.
    echo [ERROR] Los game tests terminaron con codigo %EXIT_CODE%
)

if defined ORGANELLIUM_PAUSE_ON_EXIT (
    echo.
    echo Presiona cualquier tecla para salir...
    pause >nul
)
endlocal & exit /b %EXIT_CODE%
