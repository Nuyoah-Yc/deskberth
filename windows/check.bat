@echo off
setlocal
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deskberth.ps1" -Action check
set "result=%errorlevel%"
pause
exit /b %result%
