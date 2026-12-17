@echo off
rem Example Windows wrapper for Task Scheduler.
rem
rem Edit the three paths below. Copy dsh-runner.mjs next to this file (or point at
rem the runners directory). The env file holds the runner URL and token; keep it
rem ACL-restricted and do NOT put secrets in this wrapper.
rem
rem Run the scheduled task as the same user that has DSH configured, otherwise
rem DSH will not see that user's profile or model credentials.

cd /d "C:\Jarvis\workspace"
"C:\Program Files\nodejs\node.exe" --env-file="C:\ProgramData\JarvisRunner\runner.env" "C:\ProgramData\JarvisRunner\dsh-runner.mjs" >> "C:\ProgramData\JarvisRunner\runner.log" 2>&1
exit /b %ERRORLEVEL%
