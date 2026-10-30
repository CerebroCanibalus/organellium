@echo off
rem [DELTA] (2026-10-30) A/B DE LA NIEBLA. Cambiado por el General:
rem   - 6 CHUNKS de vista (antes 32): el test es mas corto y la niebla se ve (la banda cabia
rem     entera en el ultimo chunk y a 8 chunks no se veia en absoluto).
rem   - El jugador en MODO ESPECTADOR DESDE EL INICIO (la clave `gamemode=` del harness lo aplica
rem     antes del `tp`): antes caia desde 90 bloques en supervivencia y la camara no estaba quieta.
rem   - Otra SEMILLA (la 424242 cae en un dark forest que no deja apreciar nada).
rem   - Mas corto: wait=60, settle=120, shotstep=200 (los chunks tienen que estar cargados antes
rem     de la foto: la landmine 32 pide step>=200).
rem
rem LANDMINE (2026-10-30): SIN `--offline`. Al tocar el `build.gradle.kts`, ModDevGradle vuelve a
rem resolver el classpath de MC y con `--offline` se queda con un jar STUB => el compile falla con
rem "cannot access ChunkModelVertexConsumer" y un monton de classes de MC inaccesibles. Con red
rem resuelve bien (9 s).
rem
rem USO: scripts\ab_niebla.bat
rem SALIDA: build\shots\niebla_off.png  build\shots\niebla_on.png  build\shots\niebla_debug.png
chcp 65001 > nul
setlocal
cd /d "%~dp0.."

if not exist "build\shots\niebla\screenshots" mkdir "build\shots\niebla\screenshots"

call :arm off
call :arm on
if "%~1"=="" call :arm debug

echo.
echo [niebla] capturas: build\shots\niebla_off.png y build\shots\niebla_on.png
exit /b 0

:arm
del /q "build\shots\niebla\screenshots\*.png" 2>nul
del /q "organellium-neoforge\run\benchmark-request.txt" 2>nul
> "organellium-neoforge\run\benchmark-request.txt" echo mode=screenshot
>>"organellium-neoforge\run\benchmark-request.txt" echo seed=20261030
>>"organellium-neoforge\run\benchmark-request.txt" echo view=6
>>"organellium-neoforge\run\benchmark-request.txt" echo daytime=6000
>>"organellium-neoforge\run\benchmark-request.txt" echo shots=1
>>"organellium-neoforge\run\benchmark-request.txt" echo wait=60
>>"organellium-neoforge\run\benchmark-request.txt" echo settle=120
>>"organellium-neoforge\run\benchmark-request.txt" echo shotstep=200
>>"organellium-neoforge\run\benchmark-request.txt" echo cam=~ ~90 ~ 45 5
>>"organellium-neoforge\run\benchmark-request.txt" echo gamemode=spectator
>>"organellium-neoforge\run\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/niebla
>>"organellium-neoforge\run\benchmark-request.txt" echo shot=niebla

if "%1"=="on" goto arm_on
if "%1"=="debug" goto arm_debug
echo [niebla] brazo OFF: la niebla de vanilla...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=false -Dorganellium.fog.sonda=true > build\niebla-off.out 2>&1
goto arm_fin

:arm_on
echo [niebla] brazo ON: el pase de la niebla en la GPU...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=true -Dorganellium.fog.sonda=true > build\niebla-on.out 2>&1
goto arm_fin

:arm_debug
echo [niebla] brazo DEBUG: el shader ensena lo que lee...
call .\gradlew.bat --offline :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=true -Dorganellium.fog.sonda=true -Dorganellium.fog.debug=1 > build\niebla-debug.out 2>&1

:arm_fin
if not exist "build\shots\niebla\screenshots\niebla.png" (
    echo [niebla] FALLO: el brazo %1 no dejo captura. Ver build\niebla-%1.out
    exit /b 1
)
copy /y "build\shots\niebla\screenshots\niebla.png" "build\shots\niebla_%1.png" > nul
exit /b 0
