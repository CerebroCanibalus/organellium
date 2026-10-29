@echo off
rem [DELTA] (2026-10-29) TEST VISUAL AUTOMATIZADO, de una tirada.
rem
rem Corre la suite de gametests (que saca una captura por test desde camara fija) y despues MIRA esas
rem capturas con scripts\png_sanity.ps1. Devuelve 0 solo si todas se ven.
rem
rem El codigo de salida de gradle se IGNORA a proposito: el cliente muere al cerrar (0xC0000409) con
rem los 32 tests ya completados, y eso no es un fallo de la suite. Lo que manda es el recuento de
rem tests y la revision de las capturas.
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

echo [visual] suite de gametests...
call .\gradlew.bat --offline --no-build-cache :organellium-neoforge:runGameTestCiClient > build\visual-suite.out 2>&1

findstr /C:" passed! " build\visual-suite.out > nul
if errorlevel 1 (
    echo [visual] FALLO: la suite no reporto ni un test pasado. Ver build\visual-suite.out
    exit /b 1
)

for /f "tokens=2 delims=:" %%c in ('find /c " passed! " build\visual-suite.out') do set PASSED=%%c
for /f "tokens=2 delims=:" %%c in ('find /c " failed! " build\visual-suite.out') do set FAILED=%%c
echo [visual] tests pasados:%PASSED% fallados:%FAILED%

if not "%FAILED%"=="0" (
    echo [visual] FALLO: hay tests fallados. Ver build\visual-suite.out
    exit /b 1
)

echo [visual] revisando capturas...
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_sanity.ps1 -Dir organellium-neoforge\run\screenshots
set RC=%ERRORLEVEL%

if not "%RC%"=="0" (
    echo [visual] FALLO: alguna captura no se ve. Ver la salida de arriba.
    exit /b 1
)

echo [visual] OK: tests verdes y capturas con escena.
exit /b 0
