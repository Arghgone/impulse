@echo off
cd /d "%~dp0"
where py >nul 2>nul && (py control_ui.py %*) || (python control_ui.py %*)
pause
