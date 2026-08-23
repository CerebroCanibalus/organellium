@echo off
REM write_request.bat - escribe el request file que consume BenchmarkAutoPilot.
REM
REM Uso: call "%~dp0lib\write_request.bat" DIR DUR SEED REGEN(true|false)
REM Defaults: +X, 60, 1024, false.

set "ORG_DIR=%~1"
set "ORG_DUR=%~2"
set "ORG_SEED=%~3"
set "ORG_REGEN=%~4"
if "%ORG_DIR%"==""  set "ORG_DIR=+X"
if "%ORG_DUR%"==""  set "ORG_DUR=60"
if "%ORG_SEED%"=="" set "ORG_SEED=1024"
if /i not "%ORG_REGEN%"=="true" set "ORG_REGEN=false"

set "ORG_ROOT=%~dp0..\.."
set "ORG_RUN=%ORG_ROOT%\organellium-neoforge\run"
set "ORG_SCRIPTS=%~dp0.."

REM Delete request previo (consume-on-delete)
if exist "%ORG_RUN%\benchmark-request.txt" del /q "%ORG_RUN%\benchmark-request.txt"

REM Opciones de render identicas al benchmark para comparabilidad
copy /y "%ORG_SCRIPTS%\benchmark-options.txt" "%ORG_RUN%\options.txt" > nul

> "%ORG_RUN%\benchmark-request.txt" echo dir=%ORG_DIR%
>> "%ORG_RUN%\benchmark-request.txt" echo dur=%ORG_DUR%
>> "%ORG_RUN%\benchmark-request.txt" echo seed=%ORG_SEED%
if "%ORG_REGEN%"=="true" >> "%ORG_RUN%\benchmark-request.txt" echo regen=true

exit /b 0
