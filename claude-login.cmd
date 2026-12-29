@echo off
rem Logs the bundled Claude Code CLI into your Claude Pro/Max subscription (config stored in .claude-home).
setlocal
set "CLAUDE_CONFIG_DIR=%~dp0.claude-home"
set "TEMP=%~dp0.tmp"
set "TMP=%~dp0.tmp"
if not exist "%~dp0.tmp" mkdir "%~dp0.tmp"
echo.
echo  1. Inside Claude, type  /login  and choose "Claude account with subscription".
echo  2. Finish the browser sign-in, then type  /exit
echo.
"%~dp0tools\claude\claude.exe" %*
