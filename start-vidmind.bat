@echo off
chcp 65001 >nul
title VidMind 一键启动
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\vidmind.ps1" -Action start
if errorlevel 1 (
  echo.
  echo 启动过程中发生错误，请查看上方提示信息。
)
echo.
pause
