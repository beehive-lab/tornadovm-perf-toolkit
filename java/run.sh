#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build (if needed) and start the desktop window from the source tree. Extra arguments are passed on; with a command
# (system, run, ...) it is the command line. The window uses the system's web view through java/webview (built on
# the first start; see java/webview/build.sh for what it needs).
set -euo pipefail
cd "$(dirname "$0")"
jar() { find app/target -maxdepth 1 -name 'tornado-perf-app-*.jar' ! -name '*-tests.jar' 2>/dev/null | head -n 1; }
JAR=$(jar)
# rebuild when the sources changed since the last build (e.g. after git pull)
if [ -z "$JAR" ] || [ -n "$(find . -newer "$JAR" \
     \( -name '*.java' -o -name 'pom.xml' -o -name '*.js' -o -name '*.css' -o -name '*.html' -o -name '*.toml' \) \
     -not -path '*/target/*' 2>/dev/null | head -1)" ]; then
  mvn -q -B package -DskipTests
  JAR=$(jar)
fi
# the window (no command given) needs the web view library: build it once
window=1
for a in "$@"; do case "$a" in -h|--help|--json) window=0 ;; -*) ;; *) window=0; break ;; esac; done
if [ "$window" = 1 ] && [ -z "$(find webview/target/native -name '*webview*' 2>/dev/null | head -1)" ]; then
  echo "Building the web view library (java/webview/build.sh), once." >&2
  webview/build.sh >&2
fi
OPTS=(--enable-native-access=ALL-UNNAMED)  # JNA loads the web view library
if [ "$(uname -s)" = Darwin ]; then  # the window runs on the first thread; the Dock shows the app's name
  OPTS+=(-XstartOnFirstThread "-Xdock:name=TornadoVM Performance Toolkit" "-Xdock:icon=../packaging/macos/icon.icns")
fi
# extra JVM options, e.g. JAVA_OPTS="-Xmx4g" ./run.sh
read -r -a EXTRA <<< "${JAVA_OPTS:-}"
exec java "${OPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} -cp "$JAR:app/target/lib/*" uk.ac.manchester.tornado.perf.app.Launcher "$@"
