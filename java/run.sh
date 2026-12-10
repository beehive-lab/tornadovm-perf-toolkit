#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build (if needed) and start the Java/JavaFX edition from the source tree. Extra arguments are passed on.
set -euo pipefail
cd "$(dirname "$0")"
# rebuild when the sources changed since the last build (e.g. after git pull)
if [ ! -f app/target/tornado-perf-app-0.1.0.jar ] || [ -n "$(find . ../app/src -newer app/target/tornado-perf-app-0.1.0.jar \
     \( -name '*.java' -o -name 'pom.xml' -o -name '*.js' -o -name '*.css' -o -name '*.html' -o -name '*.toml' \) \
     -not -path '*/target/*' 2>/dev/null | head -1)" ]; then
  rm -rf app/target/lib  # JavaFX's version follows the JDK: no jars of another version left behind
  mvn -q -B package -DskipTests
fi
OPTS=(--enable-native-access=ALL-UNNAMED)  # JavaFX loads its native libraries
if [ "$(uname -s)" = Darwin ]; then  # the Dock shows the app's name and icon, not java's
  OPTS+=("-Xdock:name=TornadoVM Performance Toolkit" "-Xdock:icon=../packaging/macos/icon.icns")
fi
# extra JVM options, e.g. JAVA_OPTS="-Dprism.order=sw" ./run.sh (software rendering)
read -r -a EXTRA <<< "${JAVA_OPTS:-}"
start() { java "${OPTS[@]}" ${EXTRA[@]+"${EXTRA[@]}"} -cp "app/target/tornado-perf-app-0.1.0.jar:app/target/lib/*" \
  uk.ac.manchester.tornado.perf.app.Launcher "$@"; }
code=0; start "$@" || code=$?
# 75: the page did not load and the app set its (damaged) WebView data folder aside: start once more
if [ "$code" = 75 ]; then code=0; start "$@" || code=$?; fi
exit "$code"
