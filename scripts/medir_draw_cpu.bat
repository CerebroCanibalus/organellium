@echo off
rem [DELTA] (2026-10-29) MEDIR EL TRABAJO DE CPU QUE F4-B BORRA. (o_o)
rem
rem POR QUE ASI: comparar FPS entre dos corridas mete mas ruido que senal (la escena cambia). Lo que se
rem mide aqui es EL BUCLE: con B apagado la sonda dice cuanto cuesta construir los comandos; con B
rem encendido dice ~0. Lo que desaparece ES el ahorro, y sale de la misma escena y del mismo reloj.
rem
rem LAS DOS CIFRAS QUE IMPORTAN (linea [draw]):
rem   total   ms de CPU por segundo de reloj gastados en el bucle   <- el ahorro
rem   cmds/s  comandos que escribe la CPU (0 = el bucle ya no corre)
rem
rem Uso: scripts\medir_draw_cpu.bat
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

if not exist "build\shots\paisaje\screenshots" mkdir "build\shots\paisaje\screenshots"

call :arm false bucle
call :arm true  tabla

python scripts\resumen_draw.py build\medir-bucle.out build\medir-tabla.out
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

echo [medir] brazo %2 (table.draw=%1)...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true "-Dorganellium.render.table.draw=%1" -Dorganellium.render.drawstats=true > build\medir-%2.out 2>&1

if not exist "build\shots\paisaje\screenshots\paisaje.png" (
    echo [medir] FALLO: el brazo %2 no dejo captura. Ver build\medir-%2.out
    exit /b 1
)
exit /b 0
