@echo off
REM run_gradle_task.bat - wrapper de gradlew con propagacion REAL del exit code.
REM FIX: el antiguo profileWorldgen.bat reportaba exit=0 aunque gradle fallara
REM (crash del runner con -1073740791). Aqui se propaga el codigo real.
REM
REM Uso: call "%~dp0lib\run_gradle_task.bat" TASK [EXTRA_GRADLE_ARGS...]
REM Devuelve el mismo exit code que gradlew.

set "ORG_TASK=%~1"
shift
set "ORG_EXTRA=%*"

set "ORG_ROOT=%~dp0..\.."
set "ORG_BUILD=%ORG_ROOT%\build"
if not exist "%ORG_BUILD%" mkdir "%ORG_BUILD%"
set "ORG_LOG=%ORG_BUILD%\last-gradle.log"

echo [INFO] gradlew :organellium-neoforge:%ORG_TASK% %ORG_EXTRA%
echo [INFO] log: %ORG_LOG%

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
    "$p = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c gradlew.bat :organellium-neoforge:%ORG_TASK% %ORG_EXTRA% > \"%ORG_LOG%\" 2>&1' -WindowStyle Minimized -PassThru -Wait;" ^
    "exit $p.ExitCode"

exit /b %ERRORLEVEL%
