@echo off
rem SPDX-License-Identifier: Apache-2.0
rem The toolkit's tornado-perf command line, from the source tree (built when missing or older than the sources).
setlocal
set "HERE=%~dp0"
set "JAR="
for %%j in ("%HERE%cli\target\tornado-perf-cli-*.jar") do echo %%~nj | findstr /e /c:"-tests" >nul || set "JAR=%%~fj"
set "BUILD="
if not defined JAR set "BUILD=1"
rem rebuild when the sources changed since the last build (e.g. after git pull or checkout)
if not defined BUILD (
  powershell -NoProfile -Command "$j=(Get-Item -LiteralPath $env:JAR).LastWriteTime; $n=Get-ChildItem -LiteralPath $env:HERE -Recurse -File -Include *.java,pom.xml,*.js,*.css,*.html,*.toml,*.json | Where-Object { $_.FullName -notmatch '\\(target|test)\\' -and $_.LastWriteTime -gt $j } | Select-Object -First 1; if ($n) { exit 1 } else { exit 0 }"
  if errorlevel 1 set "BUILD=1"
)
if defined BUILD (pushd "%HERE%" & call mvn -q -B -pl cli -am package -DskipTests 1>&2 & popd)
if defined BUILD for %%j in ("%HERE%cli\target\tornado-perf-cli-*.jar") do echo %%~nj | findstr /e /c:"-tests" >nul || set "JAR=%%~fj"
java %JAVA_OPTS% -cp "%JAR%;%HERE%cli\target\lib\*" uk.ac.manchester.tornado.perf.cli.TornadoPerf %*
exit /b %ERRORLEVEL%
