#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build (if needed) and start the Java/JavaFX edition from the source tree. Extra arguments are passed on.
set -euo pipefail
cd "$(dirname "$0")"
[ -f app/target/tornado-perf-app-0.1.0.jar ] || mvn -q -B package -DskipTests
OPTS=()
if [ "$(uname -s)" = Darwin ]; then  # the Dock shows the app's name and icon, not java's
  OPTS+=("-Xdock:name=TornadoVM Performance Toolkit" "-Xdock:icon=../packaging/macos/icon.icns")
fi
exec java "${OPTS[@]}" -cp "app/target/tornado-perf-app-0.1.0.jar:app/target/lib/*" uk.ac.manchester.tornado.perf.app.Launcher "$@"
