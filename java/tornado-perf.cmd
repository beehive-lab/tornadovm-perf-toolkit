@echo off
rem SPDX-License-Identifier: Apache-2.0
rem The tornado-perf command line of the Java edition, from the source tree (builds once if needed).
setlocal
set "HERE=%~dp0"
if not exist "%HERE%app\target\tornado-perf-app-0.1.0.jar" (pushd "%HERE%" & call mvn -q -B package -DskipTests 1>&2 & popd)
java %JAVA_OPTS% -cp "%HERE%app\target\tornado-perf-app-0.1.0.jar;%HERE%app\target\lib\*" uk.ac.manchester.tornado.perf.app.TornadoPerf %*
exit /b %ERRORLEVEL%
