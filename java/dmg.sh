#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the macOS disk image from the .tar.gz that java/dist.sh made: "TornadoVM Performance Toolkit.app" (the same
# files, on the user's own JDK 21+) and a link to Applications.
#   java/dmg.sh [tornado-perf-<version>.tar.gz]   ->   tornado-perf-<version>.dmg next to it
# Needs macOS with the Xcode command-line tools. TPK_SIGN_IDENTITY signs with that Developer ID (hardened runtime);
# without it the app is signed ad hoc, and macOS asks the user to allow it (System Settings > Privacy & Security).
# TPK_SIGN_KEYCHAIN: the keychain that holds the identity (default: the user's keychains).
# TPK_NOTARY_KEY (an App Store Connect API key, .p8), TPK_NOTARY_KEY_ID and TPK_NOTARY_ISSUER: also has Apple notarize
# the disk image and staples the ticket to it. Anything but "Accepted" is an error.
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
if [ -n "${TPK_SIGN_IDENTITY:-}" ]; then
  SIGN+=(--options runtime "${TPK_SIGN_TIMESTAMP:---timestamp}")  # --timestamp=none only to test without Apple
  [ -n "${TPK_SIGN_KEYCHAIN:-}" ] && SIGN+=(--keychain "$TPK_SIGN_KEYCHAIN")
elif [ -n "${TPK_NOTARY_KEY:-}" ]; then
  echo "notarization needs TPK_SIGN_IDENTITY" >&2; exit 2
fi
xattr -cr "$APP"
"${SIGN[@]}" "$APP/Contents/Resources/tornado-perf/lib/native/darwin/libwebview.dylib"
# Apple's notary service also looks into jars: the macOS libraries in there (JNA's) need our signature too
if [ -n "${TPK_SIGN_IDENTITY:-}" ]; then
  for jar in "$APP"/Contents/Resources/tornado-perf/lib/*.jar; do
    libs=$(unzip -Z1 "$jar" | grep -E '\.(jnilib|dylib)$' || true)
    [ -n "$libs" ] || continue
    rm -rf "$WORK/jar" && mkdir "$WORK/jar"
    while IFS= read -r lib; do
      unzip -q "$jar" "$lib" -d "$WORK/jar"
      "${SIGN[@]}" "$WORK/jar/$lib"
      codesign --verify --strict "$WORK/jar/$lib"
    done <<< "$libs"
    (cd "$WORK/jar" && zip -q -X "$jar" -@ <<< "$libs")
    echo "signed in $(basename "$jar"): $(tr '\n' ' ' <<< "$libs")"
  done
fi
"${SIGN[@]}" "$APP"
codesign --verify --deep --strict "$APP"

ln -s /Applications "$WORK/image/Applications"
rm -f "$OUT"
hdiutil create -quiet -volname "$TITLE" -srcfolder "$WORK/image" -fs APFS -format UDZO "$OUT"
[ -n "${TPK_SIGN_IDENTITY:-}" ] && "${SIGN[@]}" "$OUT"
# hdiutil can report success for an image nobody can open (macOS 26 did, with HFS+)
hdiutil verify -quiet "$OUT" || { echo "$OUT cannot be read back" >&2; rm -f "$OUT"; exit 1; }
if [ -n "${TPK_NOTARY_KEY:-}" ]; then
  notary=(--key "$TPK_NOTARY_KEY" --key-id "${TPK_NOTARY_KEY_ID:?}" --issuer "${TPK_NOTARY_ISSUER:?}")
  xcrun notarytool submit "$OUT" "${notary[@]}" --wait --timeout 1h --output-format json > "$WORK/notary.json" || true
  cat "$WORK/notary.json"; echo
  id=$(plutil -extract id raw -o - "$WORK/notary.json" 2>/dev/null) || id=
  status=$(plutil -extract status raw -o - "$WORK/notary.json" 2>/dev/null) || status="no answer"
  if [ -n "$id" ]; then xcrun notarytool log "$id" "${notary[@]}" || true; fi  # the reasons, and warnings of accepted ones
  [ "$status" = Accepted ] || { echo "$OUT was not notarized: $status" >&2; rm -f "$OUT"; exit 1; }
  xcrun stapler staple "$OUT"
  xcrun stapler validate "$OUT"
  spctl --assess --type open --context context:primary-signature --verbose=2 "$OUT"
  STATE="signed and notarized"
elif [ -n "${TPK_SIGN_IDENTITY:-}" ]; then
  STATE="signed, not notarized"
else
  STATE="not signed: macOS asks the user to allow the app"
fi
echo "Built $OUT ($STATE)"
