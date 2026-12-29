@echo off
chcp 65001 >nul
cd /d "%~dp0"
if exist ".sysdata\app\python.exe" (
    ".sysdata\app\python.exe" -m rczx_filler.cli gui
) else if exist ".venv\Scripts\pythonw.exe" (
    start "" ".venv\Scripts\pythonw.exe" -m rczx_filler.cli gui
) else (
    python -m rczx_filler.cli gui
)
