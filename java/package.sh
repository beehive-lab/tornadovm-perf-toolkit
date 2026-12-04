#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the Java/JavaFX edition and package it for this OS with jpackage (JDK 21+).
#   ./package.sh            app image: a folder with the app and its own Java runtime
#   ./package.sh installer  macOS .dmg, Linux .deb (or .rpm with TYPE=rpm), Windows: use package.cmd
# jpackage builds for the OS it runs on: run it on macOS, Linux and Windows to get all three.
set -euo pipefail
cd "$(dirname "$0")"
VERSION=0.1.0
MODULES=java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.prefs,java.scripting,java.sql,java.xml,jdk.jsobject,jdk.unsupported,jdk.xml.dom,jdk.zipfs,jdk.crypto.ec,jdk.localedata,jdk.charsets
NAME="TornadoVM Performance Toolkit"
mvn -q -B package -DskipTests
rm -rf target/jpackage && mkdir -p target/jpackage/input
cp app/target/tornado-perf-app-$VERSION.jar app/target/lib/*.jar target/jpackage/input/
case "$(uname -s)" in
  Darwin) OS=mac; ICON=../packaging/macos/icon.icns ;;  # made by packaging/icons/make_icons.py
  *)      OS=linux; ICON=../packaging/icons/icon-256.png ;;
esac
TYPE=app-image
if [ "${1:-}" = "installer" ]; then
  if [ "$OS" = mac ]; then TYPE=dmg; else TYPE=${TYPE_LINUX:-deb}; fi
fi
ARGS=(--type "$TYPE" --name "$NAME" --app-version "$VERSION" --vendor "Beehive Lab"
      --input target/jpackage/input --main-jar tornado-perf-app-$VERSION.jar
      --main-class uk.ac.manchester.tornado.perf.app.Launcher
      --dest target/dist --java-options "-Xmx2g"
      # the tornado-perf command line as a second launcher (bin/ on Linux, Contents/MacOS/ on macOS)
      --add-launcher tornado-perf=cli-launcher.properties
      # only the Java modules the app needs (JavaFX runs from the classpath)
      --add-modules "$MODULES" --jlink-options "--strip-debug --no-header-files --no-man-pages --strip-native-commands")
[ -f "$ICON" ] && ARGS+=(--icon "$ICON")
[ "$OS" = linux ] && [ "$TYPE" != app-image ] && ARGS+=(--linux-shortcut --linux-menu-group Development)
# deb: our control file and scripts (portable dependencies, tornado-perf on the PATH, works without a desktop)
[ "$TYPE" = deb ] && ARGS+=(--resource-dir jpackage/linux)
[ "$OS" = mac ] && ARGS+=(--mac-package-identifier uk.ac.manchester.tornado.perf)
rm -rf target/dist
jpackage "${ARGS[@]}"
echo "Built in java/target/dist:"
ls target/dist
