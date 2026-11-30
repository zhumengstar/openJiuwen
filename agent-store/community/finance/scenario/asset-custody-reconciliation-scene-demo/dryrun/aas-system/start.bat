@echo off
cd /d "%~dp0"
if not exist "..\logs" mkdir "..\logs"
C:\Python314\pythonw.exe app.py > "..\logs\aas-system.log" 2> "..\logs\aas-system.err.log"
