@echo off
set JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-22.0.2.9-hotspot
cd /d <embeddium-upstream>
call gradlew :organellium-neoforge:runGameTestCiClient > <embeddium-upstream>\build\test-output.txt 2>&1
echo EXIT CODE: %ERRORLEVEL% >> <embeddium-upstream>\build\test-output.txt
