# [DELTA] (2026-12-12): lanza el master test con la RAIZ REAL inyectada (MasterTest.ps1 lleva el
# placeholder <neoforge-workspace>). Uso: powershell -NoProfile -ExecutionPolicy Bypass -File run-master-unit.ps1
. "$PSScriptRoot\master-test\lib\MasterTest.ps1"
$MasterTestRoot = $PSScriptRoot
$MasterTestReports = "$MasterTestRoot\master-test\reports"
Invoke-MasterTest -Mode 'unit'
