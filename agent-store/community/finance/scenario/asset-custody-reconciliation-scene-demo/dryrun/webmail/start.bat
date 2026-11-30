@echo off
cd /d "%~dp0"
if not exist "..\logs" mkdir "..\logs"
C:\Python314\pythonw.exe app.py > "..\logs\webmail.log" 2> "..\logs\webmail.err.log"
