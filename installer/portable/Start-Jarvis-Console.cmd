@echo off
setlocal
rem Debug launcher: shows the hub console and logs. Keep this window open.
cd /d "%~dp0"
echo Starting JARVIS Community from "%~dp0"
echo Press Ctrl+C to stop the hub.
"%~dp0node_runtime\node.exe" "%~dp0core\server.mjs" --install-dir "%~dp0" --data "%~dp0data" --host 127.0.0.1 --port 8099
endlocal
