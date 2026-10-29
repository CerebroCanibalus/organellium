@echo off
rem [DELTA] (2026-10-29) MEDIR EL TRABAJO DE CPU QUE F4-B BORRA. (o_o)
rem
rem POR QUE ASI: comparar FPS entre dos corridas mete mas ruido que senal (la escena cambia). Lo que se
rem mide aqui es EL BUCLE: con B apagado la sonda dice cuanto cuesta construir los comandos; con B
rem encendido dice ~0 y ademas cuanto cuesta el camino que lo sustituye. El ahorro NETO es la resta.
rem
rem LAS CIFRAS QUE IMPORTAN (linea [draw]):
rem   total  ms de CPU por segundo gastados en el bucle de comandos   <- lo que se va
rem   tabla  ms de CPU por segundo del camino de la tabla             <- lo que llega
rem   cmds/s comandos que escribe la CPU (0 = el bucle ya no corre)
rem
rem DIRECTORIO DE JUEGO PROPIO: el `run/` esta compartido con el arnes de worldgen de la otra sesion,
rem que escribe y CONSUME el benchmark-request.txt. Medido: un brazo arranco sin request, el autopilot
rem se quedo "INERTE" y la corrida midio un juego normal sin mundo (0 lineas [draw]). Con
rem `run/medir` el request es mio y de nadie mas.
rem
rem Uso: scripts\medir_draw_cpu.bat
chcp 65001 > nul
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

rem [DELTA] (2026-10-29) La escena se puede hacer mas pesada: el ahorro de F4-B escala con los
rem comandos por frame, asi que medirlo solo con vista 16 mide la parte facil. wait alto para que el
rem mundo TERMINE de cargarse (mientras carga hay fade, y con fade el camino de tabla se aparta).
if "%VIEW%"=="" set "VIEW=32"
if "%WAIT%"=="" set "WAIT=500"

set "GAMEDIR=organellium-neoforge\run\medir"
if not exist "%GAMEDIR%" mkdir "%GAMEDIR%"
if not exist "build\shots\paisaje\screenshots" mkdir "build\shots\paisaje\screenshots"

rem [DELTA] (2026-10-29) SIN PAUSA AL PERDER EL FOCO. El General lo reporto: al minimizar el cliente el
rem banco se pausa, y una corrida pausada no mide nada (o mide el foco). Se escriben las tres claves que
rem importan en CADA brazo, para que las dos corridas partan de lo mismo; el resto de opciones queda en
rem su valor por defecto porque el directorio es propio. (x_x)
> "%GAMEDIR%\options.txt" echo pauseOnLostFocus:false
>>"%GAMEDIR%\options.txt" echo enableVsync:false
>>"%GAMEDIR%\options.txt" echo framerateLimit:260

call :arm false bucle
call :arm true  tabla

python scripts\resumen_draw.py build\medir-bucle.out build\medir-tabla.out
exit /b 0

:arm
del /q "build\shots\paisaje\screenshots\*.png" 2>nul
del /q "%GAMEDIR%\benchmark-request.txt" 2>nul
> "%GAMEDIR%\benchmark-request.txt" echo mode=screenshot
>>"%GAMEDIR%\benchmark-request.txt" echo seed=424242
>>"%GAMEDIR%\benchmark-request.txt" echo view=%VIEW%
>>"%GAMEDIR%\benchmark-request.txt" echo daytime=6000
>>"%GAMEDIR%\benchmark-request.txt" echo shots=1
>>"%GAMEDIR%\benchmark-request.txt" echo wait=%WAIT%
>>"%GAMEDIR%\benchmark-request.txt" echo settle=20
>>"%GAMEDIR%\benchmark-request.txt" echo cam=~ ~30 ~ 45 0
>>"%GAMEDIR%\benchmark-request.txt" echo cmds=gamemode spectator
>>"%GAMEDIR%\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/paisaje
>>"%GAMEDIR%\benchmark-request.txt" echo shot=paisaje

echo [medir] brazo %2 (table.draw=%1)...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorg.gameDir=run/medir "-Dorganellium.render.table.draw=%1" -Dorganellium.render.drawstats=true > build\medir-%2.out 2>&1

if not exist "build\shots\paisaje\screenshots\paisaje.png" (
    echo [medir] FALLO: el brazo %2 no dejo captura. Ver build\medir-%2.out
    exit /b 1
)
rem La captura es la PRUEBA de que el mundo se sirvio: sin ella el brazo no midio nada.
findstr /C:"Benchmark autopilot INERTE" build\medir-%2.out > nul
if not errorlevel 1 (
    echo [medir] FALLO: brazo %2 corrio SIN request. Ver build\medir-%2.out
    exit /b 1
)
exit /b 0
