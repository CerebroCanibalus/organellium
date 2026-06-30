@echo off
setlocal enabledelayedexpansion
set LOGDIR=<embeddium-upstream>\organellium-neoforge\run\logs

echo ---------- DEBUG.LOG ----------
findstr /i cauce "%LOGDIR%\debug.log"
if errorlevel 1 echo [no hay Cauce en debug.log]

echo.
echo ---------- LATEST.LOG ----------
findstr /i cauce "%LOGDIR%\latest.log"
if errorlevel 1 echo [no hay Cauce en latest.log]

echo.
echo ---------- GZIP LOGS ----------
for %%f in (8 7 6 5 4 3 2 1) do (
    set "gzip=!LOGDIR!\2026-06-30-%%f.log.gz"
    if exist "!gzip!" (
        zcat "!gzip!" 2>nul | findstr /i cauce >nul
        if !errorlevel! equ 0 (
            echo === 2026-06-30-%%f.log [CAUCE] ===
            for /f "tokens=*" %%a in ('zcat "!gzip!" 2^>nul ^| findstr /i cauce') do echo   %%a
        )
    )
)

echo.
echo ---------- Done ----------
