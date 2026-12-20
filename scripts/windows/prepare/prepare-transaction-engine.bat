@echo off
rem Prepares this machine to run the transaction engine (the payment state machine): transaction-engine.
rem Runs prepare-transaction-engine.ps1 with PowerShell (ADR-0064). Arguments are passed on, for example: -DryRun
setlocal
set "FACEPAL_PS=pwsh"
where pwsh >nul 2>nul || set "FACEPAL_PS=powershell"
%FACEPAL_PS% -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0prepare-transaction-engine.ps1" %*
set "FACEPAL_CODE=%ERRORLEVEL%"
if not defined FACEPAL_NO_PAUSE echo %CMDCMDLINE% | findstr /i /c:"%~nx0" >nul && pause
endlocal & exit /b %FACEPAL_CODE%
