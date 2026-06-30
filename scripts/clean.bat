@echo off
setlocal EnableDelayedExpansion

:: Organellium Clean Script
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.

title Organellium Clean
cd /d "%~dp0\.."

echo ============================================
echo   Organellium — Clean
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

echo [CLEAN] Eliminando build artifacts...
call gradlew clean --quiet

if exist build (
    rmdir /s /q build
)
if exist .gradle (
    echo [CLEAN] Manteniendo cache de Gradle (.gradle)
)

echo.
echo [CLEAN] Listo.

if defined ORGANELLIUM_PAUSE_ON_EXIT (
    echo.
    echo Presiona cualquier tecla para salir...
    pause >nul
)
endlocal & exit /b 0
