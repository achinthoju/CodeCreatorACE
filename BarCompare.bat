@echo off
rem ---------------------------------------------------------------
rem  BarCompare - compares the previous and current release and
rem  writes an HTML report (+ Excel, CSV, text).
rem  Settings are in BarCompare.properties (same folder as this file).
rem
rem  When it starts, it asks for the two folders:
rem    paste a path copied from Explorer, or press Enter to use the
rem    path from BarCompare.properties.
rem  You can also drag two folders onto this file (first = previous).
rem ---------------------------------------------------------------
cd /d "%~dp0"

rem If "java" is not recognised, put the full path to java.exe here, e.g.
rem set JAVA="C:\Program Files\IBM\ACE\<version>\common\java\bin\java.exe"
set JAVA=java

if not "%~2"=="" (
  %JAVA% BarCompare.java --settings BarCompare.properties "%~1" "%~2"
) else (
  %JAVA% BarCompare.java --settings BarCompare.properties --ask
)
echo.
if %ERRORLEVEL%==0 echo Result: no differences.
if %ERRORLEVEL%==1 echo Result: differences found - see the report.
if %ERRORLEVEL%==2 echo Result: ERROR - see the messages above.
if %ERRORLEVEL%==3 echo Result: unexpected changes found - see the report.
pause
