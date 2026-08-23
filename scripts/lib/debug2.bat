@echo off
for %%A in ("%~dp0..\..") do set "ORG_ROOT=%%~fA"
echo [DBG1] ORG_ROOT=[%ORG_ROOT%]
cd /d "%ORG_ROOT%"
echo [DBG2] CD=[%CD%]
echo [DBG3] gradlew en [%CD%\gradlew.bat]
if exist "%CD%\gradlew.bat" (echo [DBG4] EXISTE) else (echo [DBG4] NO-EXISTE)
call "gradlew.bat" --version 2>&1