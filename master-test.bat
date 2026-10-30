@echo off
setlocal
cd /d <neoforge-workspace>\organellium

if "%~1"=="" (
    echo Uso: master-test.bat ^<modo^> [opciones]
    echo Modos: unit, gametest, bench, mem, render, worldgen, all
    echo Ejemplo: master-test.bat unit
    exit /b 1
)

powershell -NoProfile -ExecutionPolicy Bypass -Command ". .\master-test\lib\MasterTest.ps1; Invoke-MasterTest -Mode '%~1'"
endlocal