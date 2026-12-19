@echo off
setlocal
cd /d "%~dp0"
docker info >nul 2>&1
if errorlevel 1 (
  echo Start Docker Desktop first.
  goto fail
)
docker compose up -d --no-recreate --wait --wait-timeout 240 || goto fail
curl.exe -fsS --retry 5 --retry-delay 2 http://127.0.0.1:5173/health || goto fail
start "" "http://localhost:5173/"
exit /b 0
:fail
pause
exit /b 1
