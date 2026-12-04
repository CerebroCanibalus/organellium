@echo off
rem ============================================================================================
rem niebla_vivo.bat - EL CLIENTE VIVO para VER la niebla (docs/plans/multipass.md, escalon 1b)
rem
rem POR QUE ESTE SCRIPT (y no el banco): el banco (ab_niebla.bat) toma la captura ANTES del
rem clear pre-mano, donde corre el pase de niebla => su PNG NO contiene la niebla (landmine 74:
rem medido con un modo de depuracion que pinta magenta y con los pixeles del terreno lejano: en el
rem banco la niebla esta OFF y el terreno sale VERDE OSCURO, sin lavar). La niebla se ve en el
rem CLIENTE VIVO, que es donde la mira el General.
rem
rem USO:
rem   scripts\niebla_vivo.bat on    -> la PROFUNDIDAD EN SITIO (el camino nuevo: 1 copia/frame)
rem   scripts\niebla_vivo.bat off   -> la COPIA (el camino viejo: 3 copias/frame)
rem   scripts\niebla_vivo.bat       -> lo mismo que "on" (el camino nuevo es el defecto)
rem
rem QUE MIRAR: la niebla tiene que ser EXACTAMENTE igual en los dos brazos (misma banda, misma
rem altura, mismo tinte de las antorchas). Lo unico que cambia es el trabajo: 1 copia de pantalla
rem por frame en vez de 3. En el log del cliente (organellium-neoforge\run\logs\latest.log) sale:
rem   [niebla] pase de pantalla completa ACTIVO ... blend=ON depth=directa (flag=1 ...)
rem   [render] passes=10 anidados=0 cierres=10 copias=1 (color=0 depth=1) bytes=8294400
rem ============================================================================================
setlocal
cd /d D:\Modding\Neoforge\organellium

set "MODO=%~1"
if "%MODO%"=="" set "MODO=on"

set "DEPTH=1"
if /i "%MODO%"=="off" set "DEPTH=0"

rem Limpia el request de benchmark huerfano: si no, el cliente se cierra solo (landmine 49).
if exist "organellium-neoforge\run\benchmark-request.txt" del /q "organellium-neoforge\run\benchmark-request.txt"
if exist "benchmark-request.txt" del /q "benchmark-request.txt"

rem [DELTA] (2026-11-01) EL LOD: por defecto ENCENDIDO (es el caso que hay que MIRAR: la banda de
rem la niebla y el LOD comparten la cantidad E = el fin de la geometria). Con el LOD off, E = la
rem vista. Para verlo apagado: set NIEBLA_LOD=0.
set "LOD=%NIEBLA_LOD%"
if "%LOD%"=="" set "LOD=1"

rem [DELTA] (2026-11-01) LOS DIALES DE LA NIEBLA (por variable de entorno, para comparar sin
rem tocar codigo). Los defaults son los del codigo (los de las fases 1-3).
rem   set NIEBLA_DENSIDAD=0     -> el perfil VIEJO (sin la capa de altura)
rem   set NIEBLA_DENSIDAD=0.05  -> mas atmosfera
rem   set NIEBLA_CIELO=0.35      -> el cielo se limpia antes
rem   set NIEBLA_SOL=0.6         -> mas halo solar
set "DENS=%NIEBLA_DENSIDAD%"
if "%DENS%"=="" set "DENS=0.05"
set "DENS2=%NIEBLA_DENSIDAD2%"
if "%DENS2%"=="" set "DENS2=0"
set "CIELO=%NIEBLA_CIELO%"
if "%CIELO%"=="" set "CIELO=1.0"
set "SOL=%NIEBLA_SOL%"
if "%SOL%"=="" set "SOL=0.3"

rem [DELTA] (2026-11-01) EL NIVEL DE AA: **2 = Medio (MorphAA: SMAA+FXAA)**, sin MSAA.
rem POR QUE (el General): "quitame esa mamada del MSAA; nada mas usamos el FXAA para los tests
rem (AA medio) porque es el aceptado como mejor". Y hay una razon TECNICA: con MSAA, el resolve del
rem depth lo hace Vulkan con el PROMEDIO de las muestras => la niebla leia una profundidad
rem promediada => en el borde de los bloques creia que el pixel estaba en la lejania => "el fog no
rem se aplica igual a los bloques". Sin MSAA la profundidad es EXACTA.
rem Para el A/B del nivel: set NIEBLA_AA=3 (Alto = MSAA 8x) o set NIEBLA_AA=0 (Off).
set "AA=%NIEBLA_AA%"
if "%AA%"=="" set "AA=2"

rem [DELTA] (2026-11-01) El harness de benchmark DESACTIVADO (que el juego no se cierre solo) y el
rem -D de la profundidad en sitio. Los flags llegan al cliente por la lista blanca del .kts
rem (landmine 9: un -D fuera de ella muere en el daemon).
call gradlew.bat --offline --no-daemon :organellium-neoforge:runClient -Dorganellium.benchmark.expected=false -Dorganellium.fog.pas=true -Dorganellium.fog.depthDirect=%DEPTH% -Dorganellium.lod.enabled=%LOD% -Dorganellium.fog.densidad=%DENS% -Dorganellium.fog.densidad2=%DENS2% -Dorganellium.fog.cielo=%CIELO% -Dorganellium.fog.sol=%SOL% -Dorganellium.fog.sonda=true -Dorganellium.render.aaLevel=%AA%

echo.
echo [niebla] cliente cerrado. El log: organellium-neoforge\run\logs\latest.log
echo [niebla] modo pedido: %MODO% (depthDirect=%DEPTH%)
endlocal
