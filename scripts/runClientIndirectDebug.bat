@echo off
chcp 65001 > nul
setlocal

set "ROOT_DIR=%~dp0\.."

cd /d "%ROOT_DIR%"

REM Sizes reducidos para debug del GL_OUT_OF_MEMORY
call .\gradlew :organellium-neoforge:runClient -Dorganellium.cauce.enabled=true -Dorganellium.cauce.use_snapshots=true -Dorganellium.render.indirect_draw=true -Dorganellium.render.indirect_draw.debug=true -Dorganellium.render.indirect_draw.vertexBufferMb=4 -Dorganellium.render.indirect_draw.indexBufferMb=1 -Dorganellium.render.thigl=false %*

endlocal
