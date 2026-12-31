@echo off
chcp 65001 >nul
title VidMind 一键关闭
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\vidmind.ps1" -Action stop
if errorlevel 1 (
  echo.
  echo 停止过程中发生错误，请查看上方提示信息。
)
echo.
pause
