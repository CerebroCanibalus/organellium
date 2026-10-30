@echo off
setlocal
cd /d <neoforge-workspace>\organellium

rem Limpia requests de benchmark
if exist benchmark-request.txt del /q benchmark-request.txt
if exist organellium-neoforge\benchmark-request.txt del /q organellium-neoforge\benchmark-request.txt
if exist organellium-neoforge\run\benchmark-request.txt del /q organellium-neoforge\run\benchmark-request.txt

rem Desactiva harness de benchmark
set ORG_GRADLE_PROJECT_organellium_benchmark_expected=false

rem Flags de memoria JDK 25 (leidos por el JVM via JAVA_TOOL_OPTIONS)
set JAVA_TOOL_OPTIONS=-XX:+UseCompactObjectHeaders -XX:+UseShenandoahGC -XX:ShenandoahGCMode=generational --sun-misc-unsafe-memory-access=allow -XX:+HeapDumpOnOutOfMemoryError -XX:NativeMemoryTracking=summary

call gradlew.bat --offline -Dorganellium.benchmark.expected=false :organellium-neoforge:runClient
endlocal