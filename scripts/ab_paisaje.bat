@echo off
rem [DELTA] (2026-10-29) A/B DE UNA BANDERA DE RENDER SOBRE EL BANCO DE PAISAJE. (o_o)
rem
rem POR QUE: una bandera que cambia lo que se dibuja necesita un antes y un despues, y "se ve bien" no
rem es un dato. Se corre el MISMO banco tres veces: dos con la bandera APAGADA (que dan el RUIDO de la
rem escena: las hojas se mecen y el mundo se sigue cargando, asi que dos capturas del MISMO codigo NO
rem son identicas de pixeles) y una ENCENDIDA. El numero que importa es el de la tercera contra la
rem primera: si es del tamano del ruido, la bandera no cambio nada.
rem
rem USO:
rem   scripts\ab_paisaje.bat                                   (por defecto el cull de F4-A)
rem   scripts\ab_paisaje.bat organellium.render.table.draw     (el dibujo desde la tabla, F4-B)
rem   scripts\ab_paisaje.bat organellium.render.table
rem
rem El codigo de salida de gradle se IGNORA a proposito: el cliente muere al cerrar con los tests ya
rem completados (0xC0000409) y eso no dice nada de lo que se mide aqui.
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

set "PROP=%~1"
if "%PROP%"=="" set "PROP=organellium.render.table.cull"

if not exist "build\shots\paisaje\screenshots" mkdir "build\shots\paisaje\screenshots"

echo [ab] bandera: %PROP%
call :arm false off1
call :arm false off2
call :arm true  on

echo.
echo [ab] RUIDO de la escena (apagado vs apagado):
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_diff.ps1 -A build\shots\ab_off1.png -B build\shots\ab_off2.png
echo.
echo [ab] EFECTO de la bandera (apagado vs encendido):
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\png_diff.ps1 -A build\shots\ab_off1.png -B build\shots\ab_on.png
echo.
echo [ab] capturas: build\shots\ab_off1.png  ab_off2.png  ab_on.png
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

echo [ab] brazo %2 (valor=%1)...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true "-D%PROP%=%1" > build\ab-%2.out 2>&1

if not exist "build\shots\paisaje\screenshots\paisaje.png" (
    echo [ab] FALLO: el brazo %2 no dejo captura. Ver build\ab-%2.out
    exit /b 1
)
copy /y "build\shots\paisaje\screenshots\paisaje.png" "build\shots\ab_%2.png" > nul
exit /b 0
