@echo off
rem [DELTA] (2026-10-29) MEDICION DE G3: cuanto del sort de translucidos se lleva la GPU. (o_o)
rem
rem QUE SE MIDE: el MISMO banco, dos brazos, una sola diferencia (la bandera). Escena con translucido
rem DYNAMIC de verdad (cubos de cristal: 6 normales en la misma seccion) y CAMARA EN MOVIMIENTO por
rem `camseq` (8 camaras): sin movimiento no hay evento de sort y los dos brazos saldrian a cero, que es
rem justo el error que costo una corrida en el banco de paisaje.
rem
rem QUE SE LEE (y por que):
rem   cpu_tareas / cpu_ms  tareas de CPU de SortTransparencyTask. Lo que G3 se lleva a la GPU.
rem   sorts                despachos del kernel: lo que llega al otro lado.
rem   verificados/indices  el orden de la GPU contra el de la CPU y los BYTES del buffer del draw.
rem
rem El codigo de salida de gradle se IGNORA: el cliente muere al cerrar (0xC0000409).
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

if not exist "build\shots\g3medir" mkdir "build\shots\g3medir"

call :arm false apagado
call :arm true  encendido

echo.
echo ================= G3: CAMINO DE CPU vs CAMINO DE GPU =================
for %%a in (apagado encendido) do (
    echo.
    echo --- brazo %%a
    powershell -NoProfile -Command "Select-String -Path 'build\g3-%%a.out' -Pattern 'sort-gpu|\[sort\]|Translucency' | Select-Object -Last 6 | ForEach-Object { '   ' + $_.Line.Trim() }"
)
echo.
echo capturas: build\shots\g3medir\screenshots\
exit /b 0

:arm
del /q "build\shots\g3medir\screenshots\*.png" 2>nul
del /q "organellium-neoforge\run\benchmark-request.txt" 2>nul

rem Tres cubos de cristal en sitios distintos (varias secciones DYNAMIC) y 8 camaras alrededor: cada
rem salto de camara es un evento de sort, que es el trabajo que se compara.
> "organellium-neoforge\run\benchmark-request.txt" echo mode=screenshot
>>"organellium-neoforge\run\benchmark-request.txt" echo seed=424242
>>"organellium-neoforge\run\benchmark-request.txt" echo view=16
>>"organellium-neoforge\run\benchmark-request.txt" echo daytime=6000
>>"organellium-neoforge\run\benchmark-request.txt" echo shots=8
>>"organellium-neoforge\run\benchmark-request.txt" echo step=10
>>"organellium-neoforge\run\benchmark-request.txt" echo wait=80
>>"organellium-neoforge\run\benchmark-request.txt" echo settle=20
>>"organellium-neoforge\run\benchmark-request.txt" echo camseq=0 140 0 0 25;12 138 10 -30 20;-12 136 12 30 15;0 132 26 0 10;20 134 -14 -120 20;-20 130 -10 120 15;8 142 20 -15 35;-8 144 18 20 35
>>"organellium-neoforge\run\benchmark-request.txt" echo cmds=gamemode spectator;fill -2 138 4 2 142 8 glass;fill 20 120 20 24 124 24 glass;fill -24 130 30 -20 134 34 glass
>>"organellium-neoforge\run\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/g3medir
>>"organellium-neoforge\run\benchmark-request.txt" echo shot=g3

echo [g3] brazo %2 (sort.gpu=%1)...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true "-Dorganellium.render.translucent.sort.gpu=%1" "-Dorganellium.render.translucency.stats=true" "-Dorganellium.render.translucency.stats.period=8" "-Dorganellium.render.buildstats=true" > build\g3-%2.out 2>&1
exit /b 0
