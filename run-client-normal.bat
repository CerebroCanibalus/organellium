@echo off
setlocal
cd /d <neoforge-workspace>\organellium

rem Limpia cualquier request de benchmark huerfano
if exist benchmark-request.txt del /q benchmark-request.txt
if exist organellium-neoforge\benchmark-request.txt del /q organellium-neoforge\benchmark-request.txt
if exist organellium-neoforge\run\benchmark-request.txt del /q organellium-neoforge\run\benchmark-request.txt

rem Desactiva el harness de benchmark para que el juego NO se cierre solo
set ORG_GRADLE_PROJECT_organellium_benchmark_expected=false

call gradlew.bat --offline -Dorganellium.benchmark.expected=false :organellium-neoforge:runClient
endlocal