@echo off
REM Shim: delega al dispatcher PowerShell. Mantiene compat con 'organellium <cmd>'.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0organellium.ps1" %*