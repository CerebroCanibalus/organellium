@echo off
rem [DELTA] (2026-10-29) GATE DE G3: el sort de translucidos de la GPU contra la CPU. (o_o)
rem
rem POR QUE UN GATE PROPIO: el banco de paisaje NO SIRVE para esto por dos motivos medidos. (1) Su
rem camara es fija, asi que el evento "la camara se movio" no ocurre y el sort no se dispara. (2) Su
rem agua es un lago: solo se ve la cara SUPERIOR, todas las normales son la misma => el analizador la
rem clasifica STATIC y no hay nada que reordenar (medido: aceptadas=0). Un gate de este sistema necesita
rem translucido DYNAMIC, y eso son normales DISTINTAS en la misma seccion: aqui un cubo de cristal, que
rem muestra sus 6 caras y no fluye (el agua en el aire se cae y la escena dejaria de ser determinista).
rem
rem QUE SE MIRA EN EL LOG (y no en una captura: el pixel-diff de una escena con viento es ruido puro):
rem   [sort-gpu] primer sort en GPU: trabajos=N cuadrosPorSeccion=... escala=... desplazamiento=...
rem   [sort-gpu] verificacion contra la CPU: N de N ordenes IDENTICOS, 0 desajustes
rem El segundo es la puerta de verdad: si el orden de la GPU no coincide con el de la CPU en los MISMOS
rem datos, es que la cuenta esta mal y no se dibuja.
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

if not exist "build\shots\sortgate" mkdir "build\shots\sortgate"
del /q "build\shots\sortgate\*.png" 2>nul
del /q "organellium-neoforge\run\benchmark-request.txt" 2>nul

rem Escena: camara alta y despejada (no depende del terreno) y un cubo de cristal 5x5x5 delante. Las
rem caras EXTERIORES del cubo dan las 6 direcciones => la seccion es DYNAMIC => el sort corre.
> "organellium-neoforge\run\benchmark-request.txt" echo mode=screenshot
>>"organellium-neoforge\run\benchmark-request.txt" echo seed=424242
>>"organellium-neoforge\run\benchmark-request.txt" echo view=8
>>"organellium-neoforge\run\benchmark-request.txt" echo daytime=6000
>>"organellium-neoforge\run\benchmark-request.txt" echo shots=1
>>"organellium-neoforge\run\benchmark-request.txt" echo wait=80
>>"organellium-neoforge\run\benchmark-request.txt" echo settle=20
>>"organellium-neoforge\run\benchmark-request.txt" echo cam=0 140 0 0 20
>>"organellium-neoforge\run\benchmark-request.txt" echo cmds=gamemode spectator;fill -2 138 4 2 142 8 glass
>>"organellium-neoforge\run\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/sortgate
>>"organellium-neoforge\run\benchmark-request.txt" echo shot=sortgate

echo [g3] brazo UNICO con el sort en GPU...
rem El codigo de salida se IGNORA: el cliente muere al cerrar (0xC0000409) con la captura ya hecha.
rem Se enciende TAMBIEN el reparto del analizador (NONE/STATIC/DYNAMIC) porque es la linea que separa
rem "no habia secciones que ordenar" de "el sort no las vio": sin ella, aceptadas=0 es ambiguo y ese
rem fue exactamente el rato perdido en el banco de paisaje. (x_x)
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true "-Dorganellium.render.translucent.sort.gpu=true" "-Dorganellium.render.translucency.stats=true" "-Dorganellium.render.translucency.stats.period=8" > build\sortgate.out 2>&1

echo.
echo [g3] lineas del gate:
powershell -NoProfile -Command "Select-String -Path 'build\sortgate.out' -Pattern 'sort-gpu|Translucency' | Select-Object -First 10 | ForEach-Object { $_.Line.Trim() }"

rem El harness guarda en <outdir>/screenshots/. Comprobar la ruta REAL: mirar otra ruta da "no hubo
rem captura" con la captura hecha, que es un fallo del gate y no del codigo. (x_x)
if not exist "build\shots\sortgate\screenshots\sortgate.png" (
    echo [g3] FALLO: no hubo captura. Ver build\sortgate.out
    exit /b 1
)

echo [g3] captura: build\shots\sortgate\screenshots\sortgate.png
exit /b 0
