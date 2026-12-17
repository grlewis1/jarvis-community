@echo off
setlocal
rem Opens the JARVIS desktop HUD, or the browser setup wizard before first-run setup.
powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0Open-Desktop.ps1"
endlocal
