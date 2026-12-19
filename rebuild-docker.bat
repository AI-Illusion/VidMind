@echo off
setlocal
cd /d "%~dp0"
docker info >nul 2>&1
if errorlevel 1 (
  echo Start Docker Desktop first.
  goto fail
)
cd server
call mvnw.cmd -B -DskipTests package || goto fail
cd ..\client
if not exist node_modules (
  call npm.cmd ci || goto fail
)
call npm.cmd run build || goto fail
cd ..
docker compose build backend frontend || goto fail
docker compose up -d --no-recreate mysql redis minio qdrant rmqnamesrv rmqbroker || goto fail
docker compose up -d --no-deps --force-recreate --wait --wait-timeout 240 backend frontend || goto fail
call start-docker.bat
exit /b %errorlevel%
:fail
pause
exit /b 1
