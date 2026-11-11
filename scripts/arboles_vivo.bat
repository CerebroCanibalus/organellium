@echo off
rem ============================================================================================
rem arboles_vivo.bat - EL CLIENTE VIVO para VER la forma de los arboles.
rem
rem POR QUE ESTE SCRIPT: el banco (`organellium_ab.py --mode pregen`) CIERRA EL CLIENTE al
rem terminar (BenchmarkAutoPilot hace `Runtime.halt(0)` en DONE) => el mundo se genera, se guarda
rem y la ventana desaparece antes de que uno pueda mirar. Este script abre el cliente SIN harness
rem (`-Dorganellium.benchmark.expected=false` => autopilot INERTE) y el juego NO se cierra solo.
rem
rem USO:
rem   scripts\arboles_vivo.bat            -> LENIN con la forma NUEVA (ruido, la del default)
rem   scripts\arboles_vivo.bat loca       -> LENIN con la forma VIEJA (las "enlongadas", opt-in)
rem   scripts\arboles_vivo.bat nuevo      -> idem que sin argumento (explicito)
rem
rem QUE MIRAR: en la lista de mundos abre `organellium-bench-1024` (lo deja el pregen con
rem ORGANELLIUM_KEEP_WORLD=1) y vuela; o crea un mundo nuevo en creativo y explora. Los arboles
rem tienen que verse IRREGULARES (una capa que encoge + el borde deshilachado), no un cono liso.
rem
rem PRUEBA DURA de que corrio la forma nueva (log del cliente):
rem   organellium-neoforge\run\logs\latest.log
rem   [arboles] forma=anclada al tronco (organellium.arboles.forma.loca=false)
rem Con `loca` tiene que decir `forma=LOCA (estirada) (organellium.arboles.forma.loca=true)`.
rem
rem TRAMPA: `organellium.arboles.forma.loca` se lee en un `static final` => el flag solo cambia
rem algo entre ARRANQUES (no hay recarga en caliente). (o_-)
rem ============================================================================================
setlocal
cd /d <neoforge-workspace>\organellium

set "MODO=%~1"
if /i "%MODO%"=="loca" (set "LOCA=1") else (set "LOCA=0")

rem Limpia requests huerfanos: si queda uno, el cliente se cierra solo al terminar (landmine 49).
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"
if exist "organellium-neoforge\benchmark-request.txt" del /q "organellium-neoforge\benchmark-request.txt"
if exist "benchmark-request.txt" del /q "benchmark-request.txt"

echo.
echo [arboles] forma pedida: %MODO% (organellium.arboles.forma.loca=%LOCA%)
echo [arboles] el juego NO se cierra solo; cierra la ventana cuando termines.
echo.

rem Los -D llegan al cliente por la lista blanca del .kts (landmine 9). `stack=gpu` enciende las
rem capas aprobadas y `arboles.gpu` mete los arboles por LENIN (que es el unico motor con esta
rem forma: con Marx los arboles son los de vanilla). (~_~)
call gradlew.bat --offline --no-daemon :organellium-neoforge:runClient -Dorganellium.benchmark.expected=false -Dorganellium.stack=gpu -Dorganellium.arboles.gpu=true -Dorganellium.arboles.forma.loca=%LOCA%

echo.
echo [arboles] cliente cerrado. El log: organellium-neoforge\run\logs\latest.log
echo [arboles] lo que tiene que decir: forma=anclada al tronco (loca=%LOCA%)endlocal
