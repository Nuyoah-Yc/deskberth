@echo off
setlocal
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deskberth.ps1" -Action update
set "result=%errorlevel%"
pause
exit /b %result%
