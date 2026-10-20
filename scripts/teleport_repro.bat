@echo off
REM ============================================================================
REM REPRO del bug "teletransportar lejos -> los chunks no cargan" (2026-10-20).
REM
REM QUE HACE:
REM   1. Escribe el request del autopilot en modo=screenshot con un TELETRANSPORTE
REM      lejano a terreno FRESCO (tp @s 8000 120 8000) + una espera larga.
REM   2. Lanza el cliente (runClient) con los flags de la variable de entorno EXTRA.
REM   3. Copia el log del juego a build/teleport-repro/<tag>/
REM
REM QUE MIDE (todo sale en el log):
REM   - [Pipeline] server request->ready  = latencia SERVER de los chunks (fresh area)
REM   - [Watchdog] ATASCO / veredicto      = si el server se traba y por que
REM   - [Cauce] ESLABONES                 = si los chunks LLEGAN al cliente
REM   - [Oracle]                          = que status esperaba cada chunk
REM
REM USO (los flags van por EXTRA porque cmd.exe parte los argumentos en el "="
REM cuando el .bat se llama desde PowerShell):
REM   set "EXTRA=-Dorganellium.pregen.syncRelease=false" && scripts\teleport_repro.bat jar_like
REM ============================================================================
setlocal
cd /d <neoforge-workspace>\organellium
set "JAVA_HOME=%USERPROFILE%\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2"
set "TAG=%~1"
set "OUT=build\teleport-repro\%TAG%"
if not exist "%OUT%" mkdir "%OUT%"
set "REQ=organellium-neoforge\run\benchmark-request.txt"
if exist "%REQ%" del "%REQ%"
(
echo mode=screenshot
echo name=%TAG%
echo dir=%OUT%
echo daytime=6000
echo wait=200
echo cmds=tp @s 8000 120 8000
echo settle=600
echo shots=1
echo shotstep=20
echo view=8
echo seed=1024
echo regen=true
) > "%REQ%"
echo [REPRO] tag=%TAG% extra=%EXTRA%
call gradlew.bat :organellium-neoforge:runClient %EXTRA% > "%OUT%\client.log" 2>&1
copy /y "organellium-neoforge\run\logs\latest.log" "%OUT%\latest.log" > nul
echo [REPRO] DONE %TAG% (log en %OUT%)
endlocal
