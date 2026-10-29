@echo off
rem [DELTA] (2026-10-29) A/B DEL CULL DE COMPUTO SOBRE EL BANCO DE PAISAJE. (o_o)
rem
rem POR QUE: el cull de computo de F4-A toca el dibujo del terreno, y "se ve bien" no es un dato.
rem Se corre el MISMO banco tres veces: dos con el cull APAGADO (que dan el RUIDO de la escena:
rem las hojas se mecen y las nubes se mueven, asi que dos capturas identicas de codigo NO son
rem identicas de pixeles) y una con el cull ENCENDIDO. El numero que importa es el de la tercera
rem contra la primera: si es del tamano del ruido, el cull no cambio nada.
rem
rem USO: scripts\ab_cull_paisaje.bat
rem
rem El codigo de salida de gradle se IGNORA a proposito: el cliente muere al cerrar con los tests
rem ya completados (0xC0000409) y eso no dice nada de lo que se mide aqui.
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

if not exist "build\shots\paisaje\screenshots" mkdir "build\shots\paisaje\screenshots"

call :arm false cull_off1
call :arm false cull_off2
call :arm true  cull_on

echo.
echo [ab-cull] RUIDO de la escena (apagado vs apagado):
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_diff.ps1 -A build\shots\cull_off1.png -B build\shots\cull_off2.png
echo.
echo [ab-cull] EFECTO del cull (apagado vs encendido):
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_diff.ps1 -A build\shots\cull_off1.png -B build\shots\cull_on.png
echo.
echo [ab-cull] capturas: build\shots\cull_off1.png  cull_off2.png  cull_on.png
exit /b 0

:arm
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

echo [ab-cull] brazo %2 (cull=%1)...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true "-Dorganellium.render.table.cull=%1" > build\ab-cull-%2.out 2>&1

if not exist "build\shots\paisaje\screenshots\paisaje.png" (
    echo [ab-cull] FALLO: el brazo %2 no dejo captura. Ver build\ab-cull-%2.out
    exit /b 1
)
copy /y "build\shots\paisaje\screenshots\paisaje.png" "build\shots\%2.png" > nul
exit /b 0
