@echo off
rem [DELTA] (2026-10-31, D1) CAPTURA DEL LOD QUE LEE EL ALMACEN, CON BANDAS POR NIVEL. (o_o)
rem
rem POR QUE: el reparto por bandas (nivel 0 de cerca, 1 al medio, 2 al fondo) solo se puede juzgar
rem mirando. Y "se ve bien" no es un dato: la sonda del renderer publica columnas, reusadas,
rem huerfanas y vertices, y la captura dice si hay agujeros, z-fighting o arboles legibles.
rem
rem LO QUE CORRE (y por que cada cosa):
rem   lod.draw=true          el dibujo del LOD (LodRenderer.ON). Sin esto no se dibuja nada.
rem   lod.almacen=true       el LOD que lee VOXELS del almacen en vez de mapas de altura.
rem   lod.almacen.nivel=2    habilita los niveles 0, 1 y 2.
rem   lod.almacen.banda0=64  nivel 0 (1 bloque por voxel) en la corona de 64 bloques: los ARBOLES.
rem   paseador=true          pide celdas que NUNCA fueron chunk. Sin esto el anillo esta vacio.
rem   lod.enabled NO se pasa: ese es el productor VIEJO (mapas de altura) y aqui se mide el nuevo.
rem
rem LAS TRAMPAS QUE YA COSTARON UNA TARDE (landmines 45, 48 y 49):
rem   - `benchmark-request.txt` es de CONSUMIDOR UNICO: se borra, se escribe y se lanza en el MISMO
rem     comando, y si hay otro cliente vivo se aborta antes de tocar nada.
rem   - `cam=~ ~30 ~` NO funciona (el autopilot no interpreta `~`): la camara se pone con
rem     `-Dorganellium.shot.altura` y `-Dorganellium.shot.pitch`, y el espectador va en la clave
rem     `gamemode=` del request, que se aplica ANTES del tp.
rem   - La clave del request para el paso de asentar la foto es `shotstep`, NO `step` (el `step` se
rem     parsea pero no se usa) y `wait` esta CAPADO a 1.200 ticks (60 s). MEDIDO 31-10: pedir
rem     `wait=2400` salio como 1200 y el banco se quedo sin tiempo para generarse.
rem   - Este fichero va en CRLF: con LF, cmd lee las continuaciones `^` de forma fragil y el
rem     `call` falla con "La sintaxis del comando no es correcta" (MEDIDO 31-10, un dia entero).
rem     Y el comando de gradle va en UNA SOLA LINEA por el mismo motivo.
rem
rem USO:  scripts\d1_lod.bat <etiqueta> [<prop> <valor> ...]
rem       scripts\d1_lod.bat b0_64
rem       scripts\d1_lod.bat sin_bandas organellium.lod.almacen.banda0 0
rem       scripts\d1_lod.bat dano5 organellium.dano true organellium.shot.altura 40
rem
rem [DELTA] (2026-10-31) POR QUE LOS FLAGS VAN POR PARES Y NO COMO "-Dprop=valor".
rem MEDIDO 31-10: un `-Dfoo=bar` que cruza a un `.bat` PIERDE EL VALOR: cmd.exe corta el token en
rem el `=` y al batch le llega `-Dfoo`. Comprobado en las TRES formas de invocar (cmd /c con
rem comillas, cmd /c sin ellas y llamada directa). O sea: el flag llega VACIO, el codigo lee el
rem DEFAULT, y el banco "pasa" sin haber mirado nada. Es la landmine 9 con dos disfraces.
rem La forma buena (la que ya usaba `ab_paisaje.bat`) es pasar el NOMBRE de la propiedad y el
rem valor por separado, y construir el `-D` DENTRO del bat, donde el `=` es seguro. (x_x)
setlocal
set "ROOT_DIR=%~dp0\.."
cd /d "%ROOT_DIR%"

set "TAG=%~1"
if "%TAG%"=="" set "TAG=d1"
shift

rem Los flags extra se reensamblan aqui, dentro del bat. (o_-)
set "EXTRA="
:flags
if "%~1"=="" goto finflags
set "EXTRA=%EXTRA% -D%~1=%~2"
shift
shift
goto flags
:finflags

set "SALIDA=build\shots\d1"
set "REQ=organellium-neoforge\run\benchmark-request.txt"
set "OUT=build\d1_%TAG%.out"

rem --- 1. UN CLIENTE VIVO SE COME EL REQUEST (landmine 49). Se comprueba ANTES de escribir. ---
rem     Se filtra por PROCESO JAVA: sin el filtro, esta misma linea de comandos contiene
rem     "runClient" y la comprobacion abortaria siempre. (x_x)
powershell -NoProfile -Command "if (Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^javaw?\.exe$' -and $_.CommandLine -match 'fml.modFolders|organellium.abrun|runClient' }) { exit 1 }"
if errorlevel 1 (
    echo [d1] ABORTA: hay un cliente vivo. El request es de consumidor unico y se lo comeria el.
    exit /b 2
)

rem --- 2. Limpieza de la captura anterior y del request, y escritura del request NUEVO. ---
if not exist "%SALIDA%\screenshots" mkdir "%SALIDA%\screenshots"
del /q "%SALIDA%\screenshots\%TAG%.png" 2>nul
del /q "%REQ%" 2>nul

> "%REQ%" echo mode=screenshot
>>"%REQ%" echo seed=424242
>>"%REQ%" echo view=16
>>"%REQ%" echo daytime=6000
>>"%REQ%" echo shots=1
>>"%REQ%" echo wait=1200
>>"%REQ%" echo shotstep=600
>>"%REQ%" echo settle=20
>>"%REQ%" echo gamemode=spectator
>>"%REQ%" echo outdir=<neoforge-workspace>/organellium/build/shots/d1
>>"%REQ%" echo shot=%TAG%

echo [d1] brazo: %TAG%

rem --- 3. Lanzar INMEDIATAMENTE (sin hueco entre escribir y lanzar). El comando va en UNA linea:
rem     las continuaciones `^` con un fichero LF fallan de forma intermitente. (x_x)
rem
rem     Y `--no-configuration-cache`: MEDIDO 31-10, la corrida reusaba una entrada del cache de
rem     configuracion en la que `organellium.dano` se habia leido como AUSENTE, y el `-D` se
rem     quedaba en el daemon (landmine 9 en su forma mas pura): el banco publicaba `flag=off` sin
rem     decir nada. El cache guarda el VALOR de las props leidas, asi que un `-D` nuevo no lo
rem     invalida. Con el cache off, cada `-D` se lee en fresco. (x_x)
call .\gradlew.bat --offline --no-configuration-cache :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.lod.draw=true -Dorganellium.lod.almacen=true -Dorganellium.lod.almacen.nivel=2 -Dorganellium.lod.almacen.banda0=64 -Dorganellium.paseador=true -Dorganellium.paseador.radio=8 -Dorganellium.shot.altura=180 -Dorganellium.shot.pitch=10 -Dorganellium.shot.sinNubes=true %EXTRA% > "%OUT%" 2>&1

if not exist "%SALIDA%\screenshots\%TAG%.png" (
    echo [d1] FALLO: no dejo captura. Ver %OUT%
    exit /b 1
)

echo [d1] captura: %SALIDA%\screenshots\%TAG%.png
echo [d1] sonda del LOD:
findstr /c:"[lod]" "%OUT%" | findstr /c:"almacen="
echo [d1] banco de dano:
findstr /c:"[dano]" "%OUT%"
exit /b 0
