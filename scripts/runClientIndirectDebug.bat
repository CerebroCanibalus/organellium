@echo off
chcp 65001 > nul
setlocal

set "ROOT_DIR=%~dp0\.."

cd /d "%ROOT_DIR%"

call .\gradlew :organellium-neoforge:runClient -Dorganellium.cauce.enabled=false -Dorganellium.cauce.use_snapshots=false -Dorganellium.render.indirect_draw=true -Dorganellium.render.indirect_draw.debug=true -Dorganellium.render.thigl=false %*

endlocal
