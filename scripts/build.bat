@echo off
setlocal EnableDelayedExpansion

:: Organellium Build Script
:: Compila el mod con Gradle usando daemon, cache y paralelismo.
:: Define ORGANELLIUM_PAUSE_ON_EXIT=1 para esperar una tecla antes de cerrar.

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

set "START_TIME=%time%"

echo [BUILD] Iniciando compilacion...
echo.

call gradlew build %*

set "EXIT_CODE=%ERRORLEVEL%"
set "END_TIME=%time%"

echo.
echo ============================================
if %EXIT_CODE%==0 (
    echo   Build COMPLETADO exitosamente
) else (
    echo   Build FALLIDO con codigo %EXIT_CODE%
)
echo   Inicio:  %START_TIME%
echo   Fin:     %END_TIME%
echo ============================================

if defined ORGANELLIUM_PAUSE_ON_EXIT (
    echo.
    echo Presiona cualquier tecla para salir...
    pause >nul
)

endlocal & exit /b %EXIT_CODE%
