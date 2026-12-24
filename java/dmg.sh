#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the macOS disk image from the .tar.gz that java/dist.sh made: "TornadoVM Performance Toolkit.app" (the same
# files, on the user's own JDK 21+) and a link to Applications.
#   java/dmg.sh [tornado-perf-<version>.tar.gz]   ->   tornado-perf-<version>.dmg next to it
# Needs macOS with the Xcode command-line tools. TPK_SIGN_IDENTITY signs with that Developer ID (hardened runtime);
# without it the app is signed ad hoc, and macOS asks the user to allow it (System Settings > Privacy & Security).
set -euo pipefail
ARCHIVE=${1:-}
case "$ARCHIVE" in ''|/*) ;; *) ARCHIVE=$PWD/$ARCHIVE ;; esac  # relative to the caller's folder
cd "$(dirname "$0")"
[ "$(uname -s)" = Darwin ] || { echo "dmg.sh needs macOS (hdiutil, codesign)" >&2; exit 2; }
if [ -z "$ARCHIVE" ]; then for f in target/dist/tornado-perf-*.tar.gz; do ARCHIVE=$f; done; fi
[ -f "$ARCHIVE" ] || { echo "no tornado-perf-<version>.tar.gz: run java/dist.sh first" >&2; exit 2; }
NAME=$(basename "$ARCHIVE" .tar.gz)
VERSION=${NAME#tornado-perf-}
OUT=$(cd "$(dirname "$ARCHIVE")" && pwd)/$NAME.dmg
TITLE="TornadoVM Performance Toolkit"

WORK=$(mktemp -d "${TMPDIR:-/tmp}/tornado-perf-dmg.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
tar xzf "$ARCHIVE" -C "$WORK"
APP=$WORK/image/$TITLE.app
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
mv "$WORK/$NAME" "$APP/Contents/Resources/tornado-perf"
[ -f "$APP/Contents/Resources/tornado-perf/lib/native/darwin/libwebview.dylib" ] || {
  echo "$ARCHIVE has no window library for macOS (java/webview/build.sh, then java/dist.sh)" >&2; exit 1; }
cp ../packaging/macos/icon.icns "$APP/Contents/Resources/icon.icns"
cp distribution/macos/start.sh "$APP/Contents/Resources/start.sh"
chmod 755 "$APP/Contents/Resources/start.sh"
sed "s/@VERSION@/$VERSION/g" distribution/macos/Info.plist > "$APP/Contents/Info.plist"
plutil -lint -s "$APP/Contents/Info.plist"
clang -Os -Wall -Werror -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 distribution/macos/launcher.c -o "$APP/Contents/MacOS/$TITLE"

SIGN=(codesign --force --sign "${TPK_SIGN_IDENTITY:--}")
[ -n "${TPK_SIGN_IDENTITY:-}" ] && SIGN+=(--options runtime --timestamp)
xattr -cr "$APP"
"${SIGN[@]}" "$APP/Contents/Resources/tornado-perf/lib/native/darwin/libwebview.dylib"
"${SIGN[@]}" "$APP"
codesign --verify --deep --strict "$APP"

ln -s /Applications "$WORK/image/Applications"
rm -f "$OUT"
hdiutil create -quiet -volname "$TITLE" -srcfolder "$WORK/image" -fs APFS -format UDZO "$OUT"
[ -n "${TPK_SIGN_IDENTITY:-}" ] && "${SIGN[@]}" "$OUT"
# hdiutil can report success for an image nobody can open (macOS 26 did, with HFS+)
hdiutil verify -quiet "$OUT" || { echo "$OUT cannot be read back" >&2; rm -f "$OUT"; exit 1; }
echo "Built $OUT"
