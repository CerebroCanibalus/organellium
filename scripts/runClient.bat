@echo off
setlocal

title Organellium Run Client
cd /d "%~dp0\.."

echo ============================================
echo   Organellium Run Client
echo ============================================
echo.
echo [RUN] Iniciando cliente Organellium
echo [RUN] Modulo: :organellium-neoforge:runClient
echo [RUN] Cauce: activo (snapshots activos)
echo [RUN] ThinGL: desactivado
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

call gradlew :organellium-neoforge:runClient -Dorganellium.cauce.enabled=true -Dorganellium.cauce.use_snapshots=true -Dorganellium.render.thigl=false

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
