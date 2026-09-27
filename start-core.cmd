@echo off
setlocal
cd /d "%~dp0"
set "PYTHONPATH=%~dp0core-server\src"
if exist "%~dp0venv\Scripts\python.exe" (
  "%~dp0venv\Scripts\python.exe" -m su2mc_core.server %*
) else (
  py -3.12 -m su2mc_core.server %*
)
pause
