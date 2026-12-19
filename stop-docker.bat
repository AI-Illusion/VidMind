@echo off
setlocal
cd /d "%~dp0"
docker info >nul 2>&1
if errorlevel 1 (
  echo Start Docker Desktop first.
  goto fail
)
docker compose stop || goto fail
exit /b 0
:fail
pause
exit /b 1
