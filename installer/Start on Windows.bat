@echo off
REM SPDX-License-Identifier: AGPL-3.0-only
setlocal
rem BookedOS installer for the Boox Palma, on Windows. Double-click this file.
cd /d "%~dp0"
set "PY="
py -3 -c "import sys; sys.exit(0 if sys.version_info >= (3,10) else 1)" >nul 2>&1
if not errorlevel 1 set "PY=py -3"
if not defined PY (
  python -c "import sys; sys.exit(0 if sys.version_info >= (3,10) else 1)" >nul 2>&1
  if not errorlevel 1 set "PY=python"
)
if not defined PY (
  echo.
  echo Python 3.10 or newer is needed. Get it from python.org, tick "Add python.exe to PATH"
  echo in its installer, then double-click "Start on Windows.bat" again.
  echo.
  pause
  exit /b 1
)
%PY% -I -W ignore palma.py %*
echo.
pause
