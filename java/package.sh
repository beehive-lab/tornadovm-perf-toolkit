#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the desktop app and package it for this OS with jpackage (JDK 21+), for your own machine. NOT RELEASED: the
# result bundles a Java runtime and OpenJFX (GPL-2.0 with the Classpath Exception, WebKit and GStreamer LGPL), and
# releases ship only permissively licensed files (java/dist.sh). See THIRD_PARTY_NOTICES.md.
#   ./package.sh            app image: a folder with the app and its own Java runtime
#   ./package.sh installer  macOS .dmg, Linux .deb (or .rpm with TYPE_LINUX=rpm), Windows: use package.cmd
# jpackage builds for the OS it runs on: run it on macOS, Linux and Windows to get all three.
set -euo pipefail
cd "$(dirname "$0")"
JAR_VERSION=0.1.0  # the Maven version: names the app's jar
# the installers' version: TPK_VERSION (the release workflow sets it from the tag v1.2.3), else the Maven version
VERSION=${TPK_VERSION:-$JAR_VERSION}
case "$VERSION" in *[!0-9.]*|.*|*.|*..*) echo "version must be numbers and dots (e.g. 1.2.3): $VERSION" >&2; exit 2 ;; esac
# .deb/.rpm release: commit count + commit (e.g. 0.1.0-412.git0c5a0f7), so a newer build installs as an
# upgrade (the count orders builds, the commit names them); RELEASE=... overrides it, 1 without git
if [ -z "${RELEASE:-}" ]; then
  RELEASE=1
  if COUNT=$(git rev-list --count HEAD 2>/dev/null) && SHA=$(git rev-parse --short=7 HEAD 2>/dev/null); then
    RELEASE="$COUNT.git$SHA"
  fi
fi
MODULES=java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.prefs,java.scripting,java.sql,java.xml,jdk.jsobject,jdk.unsupported,jdk.xml.dom,jdk.zipfs,jdk.crypto.ec,jdk.localedata,jdk.charsets
NAME="TornadoVM Performance Toolkit"
command -v jpackage >/dev/null || { echo "package.sh needs jpackage (part of the JDK 21+) on the PATH" >&2; exit 2; }
if [ "${1:-}" = installer ] && [ "$(uname -s)" != Darwin ]; then
  if [ "${TYPE_LINUX:-deb}" = rpm ]; then need=rpmbuild; hint="sudo dnf install rpm-build"; else need=fakeroot; hint="sudo apt install fakeroot"; fi
  command -v "$need" >/dev/null || { echo "package.sh installer needs $need: $hint" >&2; exit 2; }
fi
mvn -q -B package -DskipTests
rm -rf target/jpackage && mkdir -p target/jpackage/input
cp app/target/tornado-perf-app-$JAR_VERSION.jar app/target/lib/*.jar target/jpackage/input/
case "$(uname -s)" in
  Darwin) OS=mac; ICON=../packaging/macos/icon.icns ;;  # made by packaging/icons/make_icons.py
  *)      OS=linux; ICON=../packaging/icons/icon-256.png ;;
esac
TYPE=app-image
if [ "${1:-}" = "installer" ]; then
  if [ "$OS" = mac ]; then TYPE=dmg; else TYPE=${TYPE_LINUX:-deb}; fi
fi
# jpackage on macOS refuses a version that starts with 0 (CFBundleVersion): there it builds the app with a
# stand-in version, then the real one goes into Info.plist and the .dmg is made from that app (below)
IMAGE=target/jpackage/image
if [ "$OS" = mac ]; then JP_TYPE=app-image; JP_VERSION=1.0.0; JP_DEST=$IMAGE; else JP_TYPE=$TYPE; JP_VERSION=$VERSION; JP_DEST=target/dist; fi
ARGS=(--type "$JP_TYPE" --name "$NAME" --app-version "$JP_VERSION" --vendor "Beehive Lab"
      --input target/jpackage/input --main-jar tornado-perf-app-$JAR_VERSION.jar
      --main-class uk.ac.manchester.tornado.perf.app.Launcher
      --dest "$JP_DEST" --java-options "-Xmx2g"
      # the tornado-perf command line as a second launcher (bin/ on Linux, Contents/MacOS/ on macOS)
      --add-launcher tornado-perf=cli-launcher.properties
      # only the Java modules the app needs (JavaFX runs from the classpath)
      --add-modules "$MODULES" --jlink-options "--strip-debug --no-header-files --no-man-pages --strip-native-commands")
[ -f "$ICON" ] && ARGS+=(--icon "$ICON")
[ "$OS" = linux ] && [ "$TYPE" != app-image ] && ARGS+=(--linux-shortcut --linux-menu-group Development --linux-app-release "$RELEASE")
# deb: our control file and scripts (portable dependencies, tornado-perf on the PATH, works without a desktop)
[ "$TYPE" = deb ] && ARGS+=(--resource-dir jpackage/linux)
rm -rf target/dist
if [ "$OS" = mac ]; then
  APP="$IMAGE/$NAME.app"; PLIST="$APP/Contents/Info.plist"
  jpackage "${ARGS[@]}" --mac-package-identifier uk.ac.manchester.tornado.perf --mac-package-name "TornadoVM Perf"
  /usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $VERSION" -c "Set :CFBundleVersion $VERSION" "$PLIST"
  codesign --force --deep --sign - "$APP"  # Info.plist changed: sign again (ad hoc)
  mkdir -p target/dist
  if [ "$TYPE" = dmg ]; then
    jpackage --type dmg --app-image "$APP" --name "$NAME" --app-version 1.0.0 --vendor "Beehive Lab" --dest target/dist
    mv "target/dist/$NAME-1.0.0.dmg" "target/dist/$NAME-$VERSION.dmg"
  else
    mv "$APP" target/dist/
  fi
else
  jpackage "${ARGS[@]}"
fi
echo "Built in java/target/dist:"
ls target/dist
