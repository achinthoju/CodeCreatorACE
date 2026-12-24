@echo off
rem ACE generator: compiles and opens the page. Keep this file next to the .java files.
setlocal
cd /d "%~dp0"

where javac >nul 2>nul
if errorlevel 1 (
  echo Java ^(javac^) was not found. Install Java 11 or later, or add its bin folder to PATH.
  pause
  exit /b 1
)

set PORT=8080
if exist ace-generator.properties (
  for /f "usebackq tokens=1,* delims==" %%a in ("ace-generator.properties") do (
    if /i "%%a"=="port" set PORT=%%b
  )
)

echo Compiling...
javac -d classes AceGenerator.java SpecGenerator.java
if errorlevel 1 (
  echo Compiling failed. See the messages above.
  pause
  exit /b 1
)

echo Starting the ACE generator on http://localhost:%PORT%  (close this window to stop it)
start "" cmd /c "timeout /t 3 /nobreak >nul & start http://localhost:%PORT%"
java -cp classes AceGenerator
pause
