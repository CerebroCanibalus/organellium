@echo off
REM organellium.bat - dispatcher principal para herramientas del mod.
REM
REM USO: organellium ^<subcomando^> [flags]
REM   help                  Menu principal.
REM   help ^<subcomando^>    Detalle de un subcomando.
REM
REM Subcomandos:
REM   build                    Compila (gate de todo cambio).
REM   clean                    Limpia caches.
REM   gametest [--filter X]    Ejecuta gametests.
REM   run [--vanilla|--bench|--extra "..."]  Lanza cliente.
REM   profile [--dur N] [--seed S] [--regen] [--extra "..."]  Vuelo worldgen.
REM   ab ^<mode^>              A/B (mode: perf ^| parity).
REM   verify-docs              Verifica paths en docs vs repo.
REM   diagnostics ^<tool^>      Tools: read-flight ^| compare-parity.
REM   extract ...              Wrapper de organellium-extract.py.
REM   checkpoint ^<act^>        tag ^<nombre^> ^| list ^| restore ^<nombre^>
REM   status                   Resumen rapido.

setlocal EnableDelayedExpansion

REM Paths fijos
set "ORG_ROOT=%~dp0..\.."
set "ORG_SCRIPTS=%~dp0"
set "ORG_BUILD=%ORG_ROOT%\build"
set "ORG_RUN=%ORG_ROOT%\organellium-neoforge\run"
set "ORG_LOGS=%ORG_RUN%\logs"
set "ORG_LIB=%~dp0lib"

REM Parsear subcomando
if "%~1"=="" goto :usage
set "ORG_CMD=%~1"
shift

REM Reconstruir args RESTANTES en ORG_ARGS (%* en cmd NO respeta shift).
REM Asi cada subcomando recibe sus flags sin el subcomando al inicio.
set "ORG_ARGS="
:build_args
if "%~1"=="" goto :build_args_done
if defined ORG_ARGS (
    set "ORG_ARGS=%ORG_ARGS% %~1"
) else (
    set "ORG_ARGS=%~1"
)
shift
goto :build_args
:build_args_done

if /i "%ORG_CMD%"=="build"           goto :do_build
if /i "%ORG_CMD%"=="clean"           goto :do_clean
if /i "%ORG_CMD%"=="gametest"        goto :do_gametest
if /i "%ORG_CMD%"=="run"             goto :do_run
if /i "%ORG_CMD%"=="profile"         goto :do_profile
if /i "%ORG_CMD%"=="ab"              goto :do_ab
if /i "%ORG_CMD%"=="verify-docs"     goto :do_verify_docs
if /i "%ORG_CMD%"=="diagnostics"     goto :do_diagnostics
if /i "%ORG_CMD%"=="extract"          goto :do_extract
if /i "%ORG_CMD%"=="checkpoint"      goto :do_checkpoint
if /i "%ORG_CMD%"=="status"          goto :do_status
if /i "%ORG_CMD%"=="help"            goto :usage
if /i "%ORG_CMD%"=="-h"              goto :usage
if /i "%ORG_CMD%"=="--help"          goto :usage

echo [ERROR] subcomando desconocido: %ORG_CMD%
goto :usage

REM ============================================================
REM Subcomandos

:do_build
echo.
echo ============================================================
echo   Organellium build
echo ============================================================
call "%ORG_LIB%\run_gradle_task.bat" build %ORG_ARGS%
exit /b %ERRORLEVEL%

:do_clean
echo.
echo ============================================================
echo   Organellium clean
echo ============================================================
call "%ORG_LIB%\run_gradle_task.bat" clean %ORG_ARGS%
exit /b %ERRORLEVEL%

:do_gametest
echo.
echo ============================================================
echo   Organellium gametest
echo ============================================================
set "ORG_FILTER="
:get_args_gt
if "%~1"=="" goto :do_gametest_run
if /i "%~1"=="--filter" (
    set "ORG_FILTER=%~2"
    shift
    shift
    goto :get_args_gt
)
shift
goto :get_args_gt
:do_gametest_run
if defined ORG_FILTER (
    call "%ORG_LIB%\run_gradle_task.bat" runGameTestCiClient -Porganellium.testPrefix="%ORG_FILTER%"
) else (
    call "%ORG_LIB%\run_gradle_task.bat" runGameTestCiClient
)
exit /b %ERRORLEVEL%

:do_run
echo.
echo ============================================================
echo   Organellium run client
echo ============================================================
set "ORG_EXTRA="
:get_args_run
if "%~1"=="" goto :do_run_exec
if /i "%~1"=="--vanilla" (
    call "%ORG_LIB%\run_gradle_task.bat" runVanillaClient
    exit /b %ERRORLEVEL%
)
if /i "%~1"=="--bench" (
    call "%ORG_LIB%\run_gradle_task.bat" runClient -Dorganellium.benchmark=true
    exit /b %ERRORLEVEL%
)
if /i "%~1"=="--extra" (
    set "ORG_EXTRA=%~2"
    shift
    shift
    goto :get_args_run
)
shift
goto :get_args_run
:do_run_exec
call "%ORG_LIB%\run_gradle_task.bat" runClient %ORG_EXTRA% %ORG_ARGS%
exit /b %ERRORLEVEL%

:do_profile
echo.
echo ============================================================
echo   Organellium profile worldgen
echo ============================================================
set "ORG_DUR=60"
set "ORG_SEED=1024"
set "ORG_REGEN=false"
set "ORG_EXTRA=-Dorganellium.benchmark.file=true"
:get_args_profile
if "%~1"=="" goto :do_profile_run
if /i "%~1"=="--dur" (
    set "ORG_DUR=%~2"
    shift
    shift
    goto :get_args_profile
)
if /i "%~1"=="--seed" (
    set "ORG_SEED=%~2"
    shift
    shift
    goto :get_args_profile
)
if /i "%~1"=="--regen" (
    set "ORG_REGEN=true"
    shift
    goto :get_args_profile
)
if /i "%~1"=="--extra" (
    set "ORG_EXTRA=%ORG_EXTRA% %~2"
    shift
    shift
    goto :get_args_profile
)
shift
goto :get_args_profile
:do_profile_run
call "%ORG_LIB%\write_request.bat" +X %ORG_DUR% %ORG_SEED% %ORG_REGEN%
call "%ORG_LIB%\run_gradle_task.bat" runClient %ORG_EXTRA% %ORG_ARGS%
set "RC=%ERRORLEVEL%"
if exist "%ORG_RUN%\benchmark-request.txt" del /q "%ORG_RUN%\benchmark-request.txt"
echo [INFO] perfil en: %ORG_BUILD%\worldgen-profile-%ORG_SEED%.txt
exit /b %RC%

:do_ab
set "ORG_MODE=%~1"
shift
if "%ORG_MODE%"=="" (
    echo [ERROR] ab: mode requerido (perf ^| parity)
    exit /b 1
)
echo.
echo ============================================================
echo   Organellium A/B (%ORG_MODE%)
echo ============================================================
echo [INFO] (WIP) ejecutar 2 vuelos con flags distintos y comparar.
echo [INFO]   Usa 'organellium profile --extra "A"' y '--extra "B"' por separado,
echo [INFO]   luego 'organellium diagnostics compare-parity -A ... -B ...'
exit /b 1

:do_verify_docs
powershell -NoProfile -ExecutionPolicy Bypass -File "%ORG_SCRIPTS%\verify_docs.ps1"
exit /b %ERRORLEVEL%

:do_diagnostics
set "ORG_DIAG=%~1"
shift
if "%ORG_DIAG%"=="" (
    echo [ERROR] diagnostics: tool requerido (read-flight ^| compare-parity)
    exit /b 1
)
if /i "%ORG_DIAG%"=="read-flight" (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%ORG_SCRIPTS%\read-flight.ps1" %ORG_ARGS%
) else if /i "%ORG_DIAG%"=="compare-parity" (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%ORG_SCRIPTS%\compare-parity.ps1" %ORG_ARGS%
) else (
    echo [ERROR] diagnostics: tool desconocido: %ORG_DIAG%
    exit /b 1
)
exit /b %ERRORLEVEL%

:do_extract
where py >nul 2>&1
if not errorlevel 1 (
    py -3 "%ORG_SCRIPTS%\organellium-extract.py" %ORG_ARGS%
    exit /b %ERRORLEVEL%
)
where python >nul 2>&1
if not errorlevel 1 (
    python "%ORG_SCRIPTS%\organellium-extract.py" %ORG_ARGS%
    exit /b %ERRORLEVEL%
)
echo [ERROR] python no esta en PATH (probado: py -3, python)
exit /b 1

:do_checkpoint
set "ORG_CK=%~1"
shift
if "%ORG_CK%"=="" goto :ck_list
if /i "%ORG_CK%"=="list" goto :ck_list
if /i "%ORG_CK%"=="tag" (
    set "ORG_NAME=%~1"
    if "%ORG_NAME%"=="" (
        echo [ERROR] checkpoint tag: nombre requerido
        exit /b 1
    )
    git tag -a "%ORG_NAME%" -m "%~2"
    echo [INFO] tag creado: %ORG_NAME%
    exit /b 0
)
if /i "%ORG_CK%"=="restore" (
    set "ORG_NAME=%~1"
    if "%ORG_NAME%"=="" (
        echo [ERROR] checkpoint restore: nombre requerido
        exit /b 1
    )
    git reset --hard "%ORG_NAME%"
    exit /b 0
)
echo [ERROR] checkpoint: accion desconocida: %ORG_CK%
exit /b 1
:ck_list
git tag --sort=-creatordate
exit /b 0

:do_status
echo.
echo ============================================================
echo   Organellium status
echo ============================================================
echo Branch:
git rev-parse --abbrev-ref HEAD 2>nul
echo.
echo Ultimos commits:
git log --oneline -3
echo.
echo Tags recientes:
git tag --sort=-creatordate
echo.
if exist "%ORG_BUILD%\last-gradle.log" echo Build log: %ORG_BUILD%\last-gradle.log
if exist "%ORG_LOGS%\latest.log" echo Latest client log: %ORG_LOGS%\latest.log
exit /b 0

REM ============================================================
REM Help

:usage
echo.
echo USO: organellium ^<subcomando^> [flags]
echo.
echo   build               Compilar.
echo   clean               Limpiar caches.
echo   gametest [--filter] Ejecutar gametests.
echo   run [flags]         Lanzar cliente.
echo   profile [flags]     Vuelo worldgen.
echo   ab ^<mode^>          A/B (perf ^| parity).
echo   verify-docs         Verificar paths docs vs repo.
echo   diagnostics ^<tool^> read-flight ^| compare-parity.
echo   extract [args]      Extractor MC 1.21.1.
echo   checkpoint ^<act^>   tag ^| list ^| restore.
echo   status              Resumen rapido.
echo.
echo Usa 'organellium help ^<subcomando^>' para detalle.
echo.
exit /b 1

:usage_help
REM %1 esta vacio aqui (build_args consumio los args). Usar %ORG_ARGS%.
if "%ORG_ARGS%"=="" goto :usage
set "ORG_HELP_TOPIC=%ORG_ARGS:~0,20%"
set "ORG_HELP_TOPIC=%ORG_HELP_TOPIC: =%"
if /i "%ORG_HELP_TOPIC%"=="profile" (
    echo organellium profile [--dur N] [--seed S] [--regen] [--extra "..."]
    echo   --dur N        segundos de vuelo (default 60)
    echo   --seed S       seed fija (default 1024, convencion A/B)
    echo   --regen        borra mundo bench antes de abrir
    echo   --extra "..."  flags -D adicionales para el JVM
    exit /b 0
)
if /i "%ORG_HELP_TOPIC%"=="gametest" (
    echo organellium gametest [--filter X]
    echo   --filter X      solo tests con prefijo X (ej. CauceGameTest)
    exit /b 0
)
if /i "%ORG_HELP_TOPIC%"=="run" (
    echo organellium run [--vanilla|--bench|--extra "..."]
    echo   --vanilla       NeoForge puro (baseline)
    echo   --bench         cliente con autopilot benchmark
    echo   --extra "..."   flags -D adicionales para el JVM
    exit /b 0
)
if /i "%ORG_HELP_TOPIC%"=="extract" (
    echo organellium extract [--list X | --full FQCN | --signature FQCN | --info FQCN
    echo                      | --system PATTERN | --topic NAME | --grep TEXT | --search X]
    echo   --list X          lista clases del jar que matchean X
    echo   --full FQCN       extrae clase completa
    echo   --signature FQCN  vista de firma compacta (sin cuerpos)
    echo   --info FQCN       resumen 1-linea
    echo   --system PATTERN  agrupa todas las clases del pattern
    echo   --topic NAME      preset: surface ^| chunk-order ^| biome ^| worldgen-pipeline
    echo   --grep TEXT       busca texto en clases extraidas
    echo   --search X        como --list pero busca tambien en contenido
    echo   --jar PATH        override del jar
    echo   --out DIR         dir de extraccion (default: .opencode\tmp\mc-src)
    exit /b 0
)
goto :usage