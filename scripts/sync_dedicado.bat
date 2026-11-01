@echo off
setlocal
cd /d "%~dp0.."

rem ===========================================================================
rem EL ARNES DEL LOD EN MULTIPLAYER: un servidor DEDICADO y un cliente.
rem
rem QUE HACE:
rem   1. Prepara el mundo del servidor (EULA y modo offline para el cliente de
rem      desarrollo).
rem   2. Levanta el servidor dedicado con el LOD encendido.
rem   3. Levanta el cliente, que se conecta solo al servidor.
rem
rem LOS FLAGS: se construyen AQUI, con el nombre y el valor POR SEPARADO. Al
rem cruzar un .bat, cmd.exe corta el token en el `=` y el flag LLEGA VACIO: el
rem codigo lee el default y la sonda dice "flag=off" sin avisar (landmine 54).
rem Ademas, un `-D` que no esta en la lista blanca del `build.gradle.kts` MUERE
rem en el daemon (L9): por eso la lista del servidor esta en el kts.
rem
rem QUE HAY QUE MIRAR (si algo no funciona, mira esto primero):
rem   - en el SERVIDOR: una linea `[sync] lado=servidor ...` cada 5 s
rem   - en el CLIENTE: una linea `[sync] lado=cliente ...` cada 5 s
rem   - `pedidas` > 0 en el cliente (el cliente PIDE las celdas que el LOD dibuja)
rem   - `respondidas` > 0 en el servidor (el servidor MANDA las celdas)
rem   - `recibidas` > 0 en el cliente (el cliente las reensambla)
rem
rem QUE NO ESTA VERIFICADO: el extremo a extremo real. Ver
rem `docs/architecture/sync-multijugador.md`.
rem ===========================================================================

set SERVIDOR_PUERTO=25565
set SERVIDOR_DIR=organellium-neoforge\run

rem El EULA: el servidor dedicado no arranca sin el.
if not exist "%SERVIDOR_DIR%\eula.txt" (
    mkdir "%SERVIDOR_DIR%" 2>nul
    echo eula=true>"%SERVIDOR_DIR%\eula.txt"
)

rem Modo offline: el cliente de desarrollo entra con la cuenta "Dev", que no
rem existe en los servidores de Mojang. Con online-mode=true se cae.
if not exist "%SERVIDOR_DIR%\server.properties" (
    echo online-mode=false>"%SERVIDOR_DIR%\server.properties"
)

rem Los flags del LOD (el default de los dos es OFF).
set F_LOD=-Dorganellium.lod.almacen=on
set F_PASEADOR=-Dorganellium.paseador=on
set F_LODRADIO=-Dorganellium.lod.almacen.radio=8

rem El servidor, en su propia ventana (para poder leer el log mientras corre).
start "Organellium-Servidor" cmd /k "gradlew.bat --offline %F_LOD% %F_PASEADOR% %F_LODRADIO% :organellium-neoforge:runServer"

rem El servidor tarda en arrancar (FML + el mundo). Este tiempo es de sobra para
rem el arranque normal, y de menos para el que ya esta en marcha.
echo [sync] esperando 40 s a que el servidor este listo...
timeout /t 40 /nobreak >nul

rem El cliente: se conecta solo (quickPlayMultiplayer) y con el LOD encendido.
call gradlew.bat --offline %F_LOD% -Dorganellium.quickplay.multiplayer=127.0.0.1:%SERVIDOR_PUERTO% :organellium-neoforge:runClient

endlocal
