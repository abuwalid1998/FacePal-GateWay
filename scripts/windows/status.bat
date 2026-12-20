@echo off
rem Shows each FacePal server: prepared or not, running or not, and whether it says it is ready.
rem Runs status.ps1 with PowerShell (ADR-0064). Arguments are passed on, for example: -DryRun
setlocal
set "FACEPAL_PS=pwsh"
where pwsh >nul 2>nul || set "FACEPAL_PS=powershell"
%FACEPAL_PS% -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0status.ps1" %*
set "FACEPAL_CODE=%ERRORLEVEL%"
if not defined FACEPAL_NO_PAUSE echo %CMDCMDLINE% | findstr /i /c:"%~nx0" >nul && pause
endlocal & exit /b %FACEPAL_CODE%
