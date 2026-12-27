@echo off
setlocal
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deskberth.ps1" -Action config
set "result=%errorlevel%"
if not "%result%"=="0" pause
exit /b %result%
