@echo off
rem [DELTA] (2026-10-29) TEST VISUAL AUTOMATIZADO, de una tirada y con PAISAJE.
rem
rem Dos puertas, en este orden:
rem   1) PAISAJE: banco de mundo real (semilla propia, vista 16, espectador, horizonte, foto a los
rem      10 s). Se comprueba con criterios de ESCENA: colores, cielo arriba y un TEcho de brillo,
rem      porque una plataforma en el vacio da 154-169 de luma y un paisaje de terreno ~77.
rem   2) SUITE: gametests (32) + revision de 4 capturas como smoke de que el renderer sigue vivo.
rem
rem El codigo de salida de gradle se IGNORA: el cliente muere al cerrar con los tests ya completados.
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

echo [visual] 1/2 banco de PAISAJE...
if not exist "build\shots\paisaje\screenshots" mkdir "build\shots\paisaje\screenshots"
del /q "build\shots\paisaje\screenshots\*.png" 2>nul
del /q "organellium-neoforge\run\benchmark-request.txt" 2>nul

> "organellium-neoforge\run\benchmark-request.txt" echo mode=screenshot
>>"organellium-neoforge\run\benchmark-request.txt" echo seed=424242
>>"organellium-neoforge\run\benchmark-request.txt" echo view=16
>>"organellium-neoforge\run\benchmark-request.txt" echo daytime=6000
>>"organellium-neoforge\run\benchmark-request.txt" echo shots=1
>>"organellium-neoforge\run\benchmark-request.txt" echo wait=200
>>"organellium-neoforge\run\benchmark-request.txt" echo settle=20
>>"organellium-neoforge\run\benchmark-request.txt" echo cam=~ ~30 ~ 45 0
>>"organellium-neoforge\run\benchmark-request.txt" echo cmds=gamemode spectator
>>"organellium-neoforge\run\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/paisaje
>>"organellium-neoforge\run\benchmark-request.txt" echo shot=paisaje

call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true > build\visual-paisaje.out 2>&1

powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_sanity.ps1 -Dir build\shots\paisaje\screenshots -Pick 1 -MinColors 60 -MinTopSky 0.30 -MaxMean 130
if errorlevel 1 (
    echo [visual] FALLO el PAISAJE. Ver build\visual-paisaje.out y la captura.
    exit /b 1
)

echo [visual] 2/2 suite de gametests...
call .\gradlew.bat --offline --no-build-cache :organellium-neoforge:runGameTestCiClient > build\visual-suite.out 2>&1

findstr /C:" passed! " build\visual-suite.out > nul
if errorlevel 1 (
    echo [visual] FALLO: la suite no reporto ni un test pasado. Ver build\visual-suite.out
    exit /b 1
)

for /f "tokens=2 delims=:" %%c in ('find /c " failed! " build\visual-suite.out') do set FAILED=%%c
if not "%FAILED%"=="0" (
    echo [visual] FALLO: hay tests fallados. Ver build\visual-suite.out
    exit /b 1
)

powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_sanity.ps1 -Dir organellium-neoforge\run\screenshots -Pick 4
if errorlevel 1 (
    echo [visual] FALLO: alguna captura de la suite no se ve.
    exit /b 1
)

echo [visual] OK: paisaje con escena y suite verde.
exit /b 0
