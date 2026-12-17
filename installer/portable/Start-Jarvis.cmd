@echo off
setlocal
rem Starts the local hub (hidden) and opens the JARVIS HUD in your browser.
powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0Open-Hud.ps1"
endlocal
