@echo off
rem SPDX-License-Identifier: Apache-2.0
rem tornado-perf, the TornadoVM Performance Toolkit's command line, on the user's own JDK (21 or later). Copied as
rem tornadovm-perf-toolkit.cmd, it opens the desktop window instead (with javaw, without a console window).
rem The JDK: TORNADO_PERF_JAVA_HOME, else JAVA_HOME, else java on PATH. JVM options: TORNADO_PERF_OPTS (default -Xmx2g).
setlocal EnableExtensions
set "HOME_DIR=%~dp0.."
set "JSON=0"
for %%a in (%*) do if "%%~a"=="--json" set "JSON=1"
set "JAVA="
if defined TORNADO_PERF_JAVA_HOME if exist "%TORNADO_PERF_JAVA_HOME%\bin\java.exe" set "JAVA=%TORNADO_PERF_JAVA_HOME%\bin\java.exe"
if not defined JAVA if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
if not defined JAVA for %%j in (java.exe) do if not "%%~$PATH:j"=="" set "JAVA=%%~$PATH:j"
if not defined JAVA (
  call :fail "no Java found. Install a JDK 21 or later (e.g. Temurin: https://adoptium.net) and set JAVA_HOME, or set TORNADO_PERF_JAVA_HOME."
  exit /b 1
)
set "FEATURE="
rem the whole command is in quotes: cmd removes the first and the last one, and the path of java needs its own
for /f "tokens=2 delims==" %%v in ('""%JAVA%" -XshowSettings:properties -version 2^>^&1 ^| findstr /c:"java.specification.version =""') do set "FEATURE=%%v"
if defined FEATURE set "FEATURE=%FEATURE: =%"
if not defined FEATURE set "FEATURE=0"
if "%FEATURE:~0,2%"=="1." set "FEATURE=0"
if %FEATURE% LSS 21 (
  call :fail "%JAVA% is Java %FEATURE%; tornado-perf needs Java 21 or later. Set JAVA_HOME or TORNADO_PERF_JAVA_HOME to a JDK 21+."
  exit /b 1
)
if not defined TORNADO_PERF_OPTS set "TORNADO_PERF_OPTS=-Xmx2g"
set "JAVAW=%JAVA:java.exe=javaw.exe%"
if /i "%~n0"=="tornadovm-perf-toolkit" (
  start "" "%JAVAW%" %TORNADO_PERF_OPTS% --enable-native-access=ALL-UNNAMED -cp "%HOME_DIR%\lib\*" uk.ac.manchester.tornado.perf.app.Launcher %*
  exit /b 0
)
"%JAVA%" %TORNADO_PERF_OPTS% -cp "%HOME_DIR%\lib\*" uk.ac.manchester.tornado.perf.cli.TornadoPerf %*
exit /b %ERRORLEVEL%

:fail
set "MSG=%~1"
if "%JSON%"=="1" (
  echo {
  echo   "contract": 1,
  echo   "error": "%MSG:\=\\%",
  echo   "error_code": "java-missing"
  echo }
)
echo tornado-perf: %MSG% 1>&2
exit /b 0
