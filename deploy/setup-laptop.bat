@echo off
chcp 65001 >nul
title SmartDoc 新设备环境体检与一键安装
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup-laptop.ps1" %*
echo.
pause
