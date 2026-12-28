#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the webview library (https://github.com/webview/webview, MIT) that the desktop window uses: a small native
# library over the operating system's own web view (WebKitGTK on Linux, WKWebView on macOS, Edge WebView2 on
# Windows). Result: java/webview/target/native/<platform>/ (libwebview.so, libwebview.dylib or webview.dll), where
# the app, java/run.sh and java/dist.sh find it.
#
# Needs git, CMake 3.16+ and a C++ compiler; on Linux the GTK 3 and WebKitGTK 4.1 development packages
# (Debian/Ubuntu: sudo apt install cmake g++ libgtk-3-dev libwebkit2gtk-4.1-dev), on macOS the Xcode command-line
# tools, on Windows Visual Studio 2022 with C++ (run from Git Bash; CMake fetches the WebView2 SDK headers).
# WEBVIEW_SRC=DIR uses a checkout you already have (it must be the pinned commit below).
set -euo pipefail
cd "$(dirname "$0")"
VERSION=0.12.0
COMMIT=3ab4b5d722438fc8a13e6ca830c5e2372d19a01d  # the tag 0.12.0; checked, so a moved tag cannot change what is built
for tool in git cmake; do command -v "$tool" >/dev/null || { echo "build.sh needs $tool" >&2; exit 2; }; done

SRC=${WEBVIEW_SRC:-target/webview-src}
if [ ! -d "$SRC/.git" ]; then
  rm -rf "$SRC"
  git clone -q --depth 1 --branch "$VERSION" https://github.com/webview/webview.git "$SRC"
fi
got=$(git -C "$SRC" rev-parse HEAD)
[ "$got" = "$COMMIT" ] || { echo "$SRC is at $got, not webview $VERSION ($COMMIT)" >&2; exit 2; }

case "$(uname -s)" in
  Linux)
    command -v pkg-config >/dev/null && pkg-config --exists webkit2gtk-4.1 gtk+-3.0 || {
      echo "build.sh needs the GTK 3 and WebKitGTK 4.1 development packages: sudo apt install libgtk-3-dev libwebkit2gtk-4.1-dev" >&2
      exit 2
    }
    case "$(uname -m)" in x86_64|amd64) PLATFORM=linux-x86-64 ;; aarch64|arm64) PLATFORM=linux-aarch64 ;; *) PLATFORM=linux-$(uname -m) ;; esac
    LIB=libwebview.so; EXTRA=() ;;
  Darwin)
    PLATFORM=darwin; LIB=libwebview.dylib  # one universal library for Apple silicon and Intel
    EXTRA=(-DCMAKE_OSX_ARCHITECTURES="arm64;x86_64" -DCMAKE_OSX_DEPLOYMENT_TARGET=11.0) ;;
  MINGW*|MSYS*|CYGWIN*)
    PLATFORM=win32-x86-64; LIB=webview.dll
    EXTRA=(-A x64 -DWEBVIEW_USE_STATIC_MSVC_RUNTIME=ON) ;;
  *) echo "build.sh: unsupported system $(uname -s)" >&2; exit 2 ;;
esac

BUILD=target/build-$PLATFORM
mkdir -p target
cmake -S "$SRC" -B "$BUILD" -DCMAKE_BUILD_TYPE=Release "${EXTRA[@]}" \
  -DWEBVIEW_BUILD_SHARED_LIBRARY=ON -DWEBVIEW_BUILD_STATIC_LIBRARY=OFF -DWEBVIEW_BUILD_TESTS=OFF \
  -DWEBVIEW_BUILD_EXAMPLES=OFF -DWEBVIEW_BUILD_DOCS=OFF -DWEBVIEW_INSTALL_DOCS=OFF -DWEBVIEW_INSTALL_TARGETS=OFF \
  -DWEBVIEW_ENABLE_CHECKS=OFF -DWEBVIEW_ENABLE_PACKAGING=OFF > "$BUILD.log"
cmake --build "$BUILD" --config Release >> "$BUILD.log"
built=$(find "$BUILD" -name "$LIB" -o -name "$LIB.*" -o -name "libwebview.*.dylib" | grep -v '\.a$' | head -n 1)
[ -n "$built" ] || { echo "no $LIB in $BUILD (see $BUILD.log)" >&2; exit 1; }
mkdir -p "target/native/$PLATFORM"
cp -L "$built" "target/native/$PLATFORM/$LIB"
cp "$SRC/LICENSE" target/native/LICENSE-webview.txt
echo "webview $VERSION: java/webview/target/native/$PLATFORM/$LIB"
# Windows: also the small .exe that the installer puts into the Start menu (java/distribution/windows)
if [ "$PLATFORM" = win32-x86-64 ]; then
  # its version: TPK_VERSION (the release workflow sets it from the tag), else the Maven version, as in java/dist.sh
  LAUNCHER_VERSION=${TPK_VERSION:-$(grep -A1 '<artifactId>tornado-perf-parent</artifactId>' ../pom.xml | sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' | head -n 1)}
  cmake -S ../distribution/windows -B target/build-launcher -A x64 "-DTPK_VERSION=$LAUNCHER_VERSION" > target/build-launcher.log
  cmake --build target/build-launcher --config Release >> target/build-launcher.log || { cat target/build-launcher.log >&2; exit 1; }
  cp target/build-launcher/Release/launcher.exe "target/native/$PLATFORM/launcher.exe"
  echo "launcher: java/webview/target/native/$PLATFORM/launcher.exe"
fi
