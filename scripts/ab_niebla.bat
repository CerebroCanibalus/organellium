@echo off
rem [DELTA] (2026-10-30) A/B DE LA NIEBLA. Cambiado por el General:
rem   - 6 CHUNKS de vista (antes 32): el test es mas corto y la niebla se ve (la banda cabia
rem     entera en el ultimo chunk y a 8 chunks no se veia en absoluto).
rem   - El jugador en MODO ESPECTADOR DESDE EL INICIO (la clave `gamemode=` del harness lo aplica
rem     antes del `tp`): antes caia desde 90 bloques en supervivencia y la camara no estaba quieta.
rem   - La camara a 20 bloques del suelo (`~ ~20 ~`), no a 90: desde tan arriba se ve el mundo roto
rem     (la geometria a la altura del LOD) y no se aprecia ni el terreno ni la niebla.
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
rem [DELTA] (2026-10-30) EL PERFIL VA FIJADO POR -D, NO POR EL JSON DEL JUGADOR.
rem MEDIDO 30-10: `organellium-options.json` guarda `fog_start=0.55` (persistido de antes del
rem cambio a 0,18) y el JSON GANA al default del codigo => el brazo corria con un perfil que nadie
rem habia pedido y el log decia `inicio=79` (0,55 x vista) cuando el codigo dice 0,18. Los system
rem properties tienen prioridad (Niebla.dialInicio), asi que el -D es lo que manda. (o_o)
rem
rem USO: scripts\ab_niebla.bat [brazo] [inicio] [altura] [ominoso] [capa] [nombre] [luz] [alcance] [grafo] [escena]
rem   brazo: off | on | debug (sin brazo = los tres)
rem   inicio/altura/ominoso: el perfil de la niebla (fraccion de vista, escala de altura, dial)
rem   capa: 0 = la referencia de la caida por altura es el OJO (el muro al borde de la vista),
rem          1 = es la CAPA (el suelo: el mar de niebla en el valle)
rem   nombre: el nombre de la captura (por defecto `niebla_<brazo>`). MEDIDO 30-10: sin esto, dos
rem          brazos con el mismo nombre se pisan y el banco acaba comparando una captura consigo
rem          misma (0 % de diferencia = "identicas", que era lo que pasaba).
rem   luz: [DELTA] (2026-10-30) N3-SIMPLE: la FUERZA de la luz que irradia la niebla (0 = sin luz).
rem          Es un dial CON SU PROPIA BANDERA (la luz es una capa distinta del perfil) => el banco
rem          compara "niebla con luz" contra "niebla sin luz" y lo que sale es la LUZ. Sin esto en
rem          la lista blanca del kts el -D muere en el daemon (L9) y los dos brazos salen iguales.
rem   alcance: hasta donde llega la luz que irradia la niebla (bloques; por defecto 24).
rem   grafo: 0 = el camino imperativo, 1 = el del GRAFO (el pase declarado). El defecto del CODIGO es
rem          el grafo (la puerta se cerro el 30-10); el del BANCO es 0 (para poder comparar).
rem   escena: [DELTA] (2026-10-30) 0 = el mundo del banco (de dia, SIN NINGUNA LUZ COLOCADA: el
rem          campo de irradiancia sale NEGRO y la luz de la niebla no tiene de donde venir), 1 = la
rem          ESCENA CON LUZ (noche + cuatro antorchas alrededor de la camara). Sin esto, el banco
rem          mide una niebla sin luz y el diff da 0,01 % (que parece "la luz no hace nada" pero es
rem          "no hay luz").
rem [DELTA] (2026-10-30) EL BRAZO se guarda YA: tras los nueve `shift` (para leer el argumento 10)
rem `%1` deja de ser el brazo.
rem OJO (LA TRAMPA): `shift` DESPLAZA `%0` TAMBIEN => `%~dp0` pasa a ser el directorio de trabajo
rem actual => el `cd /d "%~dp0.."` llevaba al PADRE del proyecto y las 13 redirecciones del request
rem fallaban ("no se puede encontrar la ruta"). La raiz se guarda ANTES de los shifts.
set "RAIZ=%~dp0.."
set "BRAZO=%~1"
set "INICIO=%~2"
if "%INICIO%"=="" set "INICIO=0.55"
set "ALTURA=%~3"
if "%ALTURA%"=="" set "ALTURA=16"
set "OMINOSO=%~4"
if "%OMINOSO%"=="" set "OMINOSO=0.35"
set "CAPA=%~5"
if "%CAPA%"=="" set "CAPA=0"
set "NOMBRE=%~6"
if "%NOMBRE%"=="" set "NOMBRE=niebla_%1"
set "LUZ=%~7"
if "%LUZ%"=="" set "LUZ=1"
set "ALCANCE=%~8"
if "%ALCANCE%"=="" set "ALCANCE=24"
rem [DELTA] (2026-10-30) EL CAMINO POR EL GRAFO (0 = el imperativo, 1 = el grafo). Sin este -D en la
rem lista blanca del kts el flag muere en el daemon (L9) y los dos brazos salen iguales.
set "GRAFO=%~9"
if "%GRAFO%"=="" set "GRAFO=0"
rem [DELTA] (2026-10-30) LA ESCENA CON LUZ (ver la cabecera). 0 = sin escena, 1 = noche + antorchas.
rem OJO (LA TRAMPA): en cmd.exe `%~10` NO es el argumento 10 (se expande como `%1` + "0") => con el
rem patron viejo la ESCENA valia "on0" y la escena NUNCA se aplicaba (el banco midea una niebla sin
rem luz y la luz daba 0). El patron correcto son NUEVE `shift` y luego `%1`.
shift
shift
shift
shift
shift
shift
shift
shift
shift
set "ESCENA=%~1"
if "%ESCENA%"=="" set "ESCENA=0"
rem [DELTA] (2026-10-30) EL MODO DEBUG: por variable de entorno (NIEBLA_DEBUG). Por defecto 1
rem (el relieve + la distancia); con 2 pinta la DENSIDAD y la ALTURA (el instrumento que faltaba
rem para el bug del cielo naranja). No cabe como argumento 11 (la trampa de cmd.exe con los >9).
set "DBG=%NIEBLA_DEBUG%"
if "%DBG%"=="" set "DBG=1"
rem [DELTA] (2026-10-31) LOS DOS FLAGS NUEVOS DEL RENDER (docs/plans/multipass.md, escalones 0 y 1).
rem VAN POR VARIABLE DE ENTORNO, NO POR ARGUMENTO POSICIONAL: el .bat ya se comio la trampa de cmd.exe
rem con los >9 (el ESCENA no cabe como argumento 11). Uso:
rem   set NIEBLA_BLEND=1   -> la niebla por el CAMINO CON MEZCLA (sin la copia del color)
rem   set NIEBLA_SONDA=1   -> la sonda del frame ([render] passes= anidados= cierres= copias= bytes=)
rem   set NIEBLA_DEPTH=1   -> la PROFUNDIDAD EN SITIO (escalon 1b: sin la copia de la profundidad)
set "BLEND=%NIEBLA_BLEND%"
if "%BLEND%"=="" set "BLEND=0"
set "SONDA=%NIEBLA_SONDA%"
if "%SONDA%"=="" set "SONDA=0"
set "DEPTH=%NIEBLA_DEPTH%"
if "%DEPTH%"=="" set "DEPTH=0"
rem [DELTA] (2026-11-01) EL LOD APAGADO EN EL BANCO DE LA NIEBLA: el LOD cambia la geometria lejana
rem => con el activado, los dos brazos del A/B no se parecen y el diff mide el LOD, no la niebla.
rem Para el A/B del LOD: set NIEBLA_LOD=1.
set "LOD=%NIEBLA_LOD%"
if "%LOD%"=="" set "LOD=0"
rem [DELTA] (2026-11-01) EL PERFIL DEL CIELO (el dial del corte del horizonte): 0 = el cielo
rem lleva niebla siempre; 0,5 = limpio a ~30 grados (el default del codigo).
set "CIELO=%NIEBLA_CIELO%"
if "%CIELO%"=="" set "CIELO=0.5"
rem [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS (fase 2): 0 = el perfil viejo (el dial del
rem A/B). El default del codigo es 0,01 (la capa de la capa: el mar de niebla en el valle).
set "DENS=%NIEBLA_DENSIDAD%"
if "%DENS%"=="" set "DENS=0.01"
set "DENS2=%NIEBLA_DENSIDAD2%"
if "%DENS2%"=="" set "DENS2=0"
rem [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (Henyey-Greenstein): 0 = apagada.
set "SOL=%NIEBLA_SOL%"
if "%SOL%"=="" set "SOL=0.3"
rem [DELTA] (2026-11-01) EL NIVEL DE AA DEL BANCO: **2 = Medio (MorphAA: SMAA+FXAA)**, sin MSAA.
rem POR QUE (el General): el MSAA promedia la profundidad (el resolve de Vulkan) => la niebla no
rem llegaba a los bloques (solo a las nubes) => las capturas del banco median una niebla que no es
rem la del juego. Para el A/B del nivel: set NIEBLA_AA=3.
set "AA=%NIEBLA_AA%"
if "%AA%"=="" set "AA=2"
set "PERFIL=-Dorganellium.lod.enabled=%LOD% -Dorganellium.fog.cielo=%CIELO% -Dorganellium.fog.densidad=%DENS% -Dorganellium.fog.densidad2=%DENS2% -Dorganellium.fog.sol=%SOL% -Dorganellium.fog.inicio=%INICIO% -Dorganellium.fog.altura=%ALTURA% -Dorganellium.fog.ominoso=%OMINOSO% -Dorganellium.fog.capa=%CAPA% -Dorganellium.fog.luz=%LUZ% -Dorganellium.fog.luz.alcance=%ALCANCE% -Dorganellium.render.grafo=%GRAFO% -Dorganellium.fog.blend=%BLEND% -Dorganellium.sonda.frame=%SONDA% -Dorganellium.fog.depthDirect=%DEPTH% -Dorganellium.render.aaLevel=%AA%"

chcp 65001 > nul
setlocal
cd /d "%RAIZ%"
if not exist "organellium-neoforge\run" (
    echo [niebla] ERROR: la raiz del banco no es la del proyecto. RAIZ=%RAIZ%
    exit /b 1
)

if not exist "build\shots\niebla\screenshots" mkdir "build\shots\niebla\screenshots"

if "%BRAZO%"=="" (
    call :arm off
    call :arm on
    call :arm debug
) else (
    call :arm %BRAZO%
)

echo.
echo [niebla] capturas: build\shots\niebla_off.png y build\shots\niebla_on.png
exit /b 0

:arm
del /q "build\shots\niebla\screenshots\*.png" 2>nul
del /q "organellium-neoforge\run\benchmark-request.txt" 2>nul
> "organellium-neoforge\run\benchmark-request.txt" echo mode=screenshot
>>"organellium-neoforge\run\benchmark-request.txt" echo seed=20261030
>>"organellium-neoforge\run\benchmark-request.txt" echo view=9
rem [DELTA] (2026-10-30) LA ESCENA CON LUZ: de noche (18000) y cuatro antorchas alrededor de la
rem camara. La antorcha va a la ALTURA de la camara (`~ ~`) porque la caja del campo esta anclada
rem al JUGADOR y en el banco la camara esta 20 bloques por encima del terreno: una antorcha en el
rem suelo queda fuera de la caja y no cuenta como emisor (el campo sale NEGRO).
rem [DELTA] (2026-10-30) LA ESCENA CON LUZ (lo que dijo el General: la niebla va por el
rem HORIZONTE, no por la cara). La camara va a la ALTURA DEL JUGADOR (`~ ~3 ~`): a 20 bloques del
rem suelo la caja del campo (anclada al jugador) no cubre el terreno y las antorchas del suelo no
rem cuentan como emisores. Y las antorchas van EN EL SUELO a 8 y -7 bloques (dentro del alcance de
rem 15 => la camara recibe su luz).
if "%ESCENA%"=="1" (
    >>"organellium-neoforge\run\benchmark-request.txt" echo daytime=18000
    >>"organellium-neoforge\run\benchmark-request.txt" echo cam=~ ~3 ~ 45 5
    >>"organellium-neoforge\run\benchmark-request.txt" echo cmds=gamemode spectator;setblock ~8 ~-1 ~ stone;setblock ~8 ~ ~ torch;setblock ~-7 ~-1 ~ stone;setblock ~-7 ~ ~ torch
) else if "%ESCENA%"=="2" (
    rem [DELTA] (2026-11-01) EL AMANECER MIRANDO AL SOL: la dispersion solar (Henyey-Greenstein,
    rem fase 3) solo se ve si el rayo va HACIA el sol. A mediodia el sol esta en el cenit => la
    rem fase es minima y el resplandor no sale. Aqui: la hora 500 (el sol bajo, por el este) y la
    rem camara mirando al este (yaw -90: en MC, 0 = sur, -90 = este).
    >>"organellium-neoforge\run\benchmark-request.txt" echo daytime=500
    >>"organellium-neoforge\run\benchmark-request.txt" echo cam=~ ~20 ~ -90 2
) else (
    >>"organellium-neoforge\run\benchmark-request.txt" echo daytime=6000
    >>"organellium-neoforge\run\benchmark-request.txt" echo cam=~ ~20 ~ 45 5
)
>>"organellium-neoforge\run\benchmark-request.txt" echo shots=1
>>"organellium-neoforge\run\benchmark-request.txt" echo wait=60
>>"organellium-neoforge\run\benchmark-request.txt" echo settle=120
>>"organellium-neoforge\run\benchmark-request.txt" echo shotstep=200
>>"organellium-neoforge\run\benchmark-request.txt" echo gamemode=spectator
>>"organellium-neoforge\run\benchmark-request.txt" echo outdir=<neoforge-workspace>/organellium/build/shots/niebla
>>"organellium-neoforge\run\benchmark-request.txt" echo shot=niebla

if "%1"=="on" goto arm_on
if "%1"=="debug" goto arm_debug
echo [niebla] brazo OFF: la niebla de vanilla...
call .\gradlew.bat :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=false -Dorganellium.fog.sonda=true %PERFIL% > build\niebla-off.out 2>&1
goto arm_fin

:arm_on
echo [niebla] brazo ON: el pase de la niebla en la GPU (perfil %INICIO%/%ALTURA%/%OMINOSO%)...
call .\gradlew.bat :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=true -Dorganellium.fog.sonda=true %PERFIL% > build\niebla-on.out 2>&1
goto arm_fin

:arm_debug
echo [niebla] brazo DEBUG: el shader ensena lo que lee...
call .\gradlew.bat :organellium-neoforge:runClient -Dorganellium.benchmark.expected=true -Dorganellium.fog.pas=true -Dorganellium.fog.sonda=true -Dorganellium.fog.debug=%DBG% %PERFIL% > build\niebla-debug.out 2>&1

:arm_fin
if not exist "build\shots\niebla\screenshots\niebla.png" (
    echo [niebla] FALLO: el brazo %1 no dejo captura. Ver build\niebla-%1.out
    exit /b 1
)
copy /y "build\shots\niebla\screenshots\niebla.png" "build\shots\%NOMBRE%.png" > nul
exit /b 0
