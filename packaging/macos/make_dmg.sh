#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Package the PyInstaller .app into a .dmg; sign and notarize when credentials are provided.
#   MACOS_SIGN_IDENTITY   "Developer ID Application: ..." (optional)
#   APPLE_ID, APPLE_TEAM_ID, APPLE_APP_PASSWORD             (optional, for notarization)
set -euo pipefail
VERSION="${1:?version}"
APP="dist/TornadoVM Performance Toolkit.app"
DMG="dist/TornadoVM-Performance-Toolkit-${VERSION}-macos-$(uname -m).dmg"
if [[ -n "${MACOS_SIGN_IDENTITY:-}" ]]; then
  codesign --force --deep --options runtime --timestamp --sign "$MACOS_SIGN_IDENTITY" "$APP"
fi
STAGE="$(mktemp -d)"
cp -R "$APP" "$STAGE/"
ln -s /Applications "$STAGE/Applications"
hdiutil create -volname "TornadoVM Performance Toolkit" -srcfolder "$STAGE" -ov -format UDZO "$DMG"
rm -rf "$STAGE"
if [[ -n "${MACOS_SIGN_IDENTITY:-}" ]]; then
  codesign --sign "$MACOS_SIGN_IDENTITY" --timestamp "$DMG"
fi
if [[ -n "${APPLE_ID:-}" && -n "${APPLE_TEAM_ID:-}" && -n "${APPLE_APP_PASSWORD:-}" ]]; then
  xcrun notarytool submit "$DMG" --apple-id "$APPLE_ID" --team-id "$APPLE_TEAM_ID" \
    --password "$APPLE_APP_PASSWORD" --wait
  xcrun stapler staple "$DMG"
fi
echo "$DMG"
