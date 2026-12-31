@echo off
setlocal
cd /d "%~dp0"
docker info >nul 2>&1
if errorlevel 1 (
  echo Start Docker Desktop first.
  goto fail
)
cd server
call mvnw.cmd -gs .mvn/central-settings.xml -B clean verify || goto fail
cd ..\client
if not exist node_modules (
  call npm.cmd ci || goto fail
)
for /f "tokens=2 delims==" %%V in ('findstr /B "MEDIA_MAX_UPLOAD_BYTES=" ..\.env') do set "VITE_MAX_UPLOAD_BYTES=%%V"
call npm.cmd test || goto fail
call npm.cmd run build || goto fail
cd ..
docker compose build asr backend frontend || goto fail
call start-docker.bat
exit /b %errorlevel%
:fail
pause
exit /b 1
