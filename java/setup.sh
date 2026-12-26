#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the Windows installer from the .zip that java/dist.sh made (dist.sh calls this).
#   java/setup.sh [--parts DIR | --signed DIR] [tornado-perf-<version>.zip]   ->   tornado-perf-<version>-setup.exe next to it
# Needs makensis (NSIS 3; 3.08 for signing), unzip and the launcher.exe that java/webview/build.sh builds on Windows.
# A signature cannot be added inside a finished installer, so signing takes two rounds (.github/workflows/release.yml):
#   --parts DIR    writes the two programs the installer puts on the disk, launcher.exe and uninstall.exe, to DIR
#                  instead of an installer; sign them there
#   --signed DIR   builds the installer with these two files; then sign the installer itself
set -euo pipefail
MODE="" DIR=""
case "${1:-}" in
  --parts|--signed) MODE=${1#--}; DIR=${2:?"$1 needs a folder"}; shift 2 ;;
esac
ARCHIVE=${1:-}
case "$ARCHIVE" in ''|/*) ;; *) ARCHIVE=$PWD/$ARCHIVE ;; esac  # relative to the caller's folder
case "$DIR" in ''|/*) ;; *) DIR=$PWD/$DIR ;; esac
cd "$(dirname "$0")"
for tool in makensis unzip; do command -v "$tool" >/dev/null || { echo "setup.sh needs $tool on the PATH" >&2; exit 2; }; done
if [ -z "$ARCHIVE" ]; then for f in target/dist/tornado-perf-*.zip; do ARCHIVE=$PWD/$f; done; fi
[ -f "$ARCHIVE" ] || { echo "no tornado-perf-<version>.zip: run java/dist.sh first" >&2; exit 2; }
NAME=$(basename "$ARCHIVE" .zip)
OUT=${ARCHIVE%.zip}-setup.exe
LAUNCHER=$PWD/webview/target/native/win32-x86-64/launcher.exe
[ -f "$LAUNCHER" ] || { echo "no $LAUNCHER (java/webview/build.sh on Windows)" >&2; exit 2; }

WORK=$(mktemp -d "${TMPDIR:-/tmp}/tornado-perf-setup.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
unzip -q "$ARCHIVE" -d "$WORK"
DEFINES=()
case "$MODE" in
  parts)
    mkdir -p "$DIR"
    cp "$LAUNCHER" "$DIR/launcher.exe"
    rm -f "$DIR/uninstall.exe"
    OUT=$WORK/$NAME-setup.exe
    DEFINES+=("-DUNINSTALLER_OUT=$DIR/uninstall.exe") ;;
  signed)
    for f in launcher.exe uninstall.exe; do [ -f "$DIR/$f" ] || { echo "no $DIR/$f" >&2; exit 2; }; done
    LAUNCHER=$DIR/launcher.exe
    DEFINES+=("-DUNINSTALLER_IN=$DIR/uninstall.exe") ;;
esac
rm -f "$OUT"
SOURCE_DATE_EPOCH=${STAMP:-$(git log -1 --format=%ct 2>/dev/null || date +%s)} makensis -V2 -WX \
  "-DVERSION=${NAME#tornado-perf-}" "-DROOT=$(cd .. && pwd)" "-DSTAGE=$WORK/$NAME" "-DLAUNCHER=$LAUNCHER" "-DOUT=$OUT" \
  ${DEFINES[@]+"${DEFINES[@]}"} distribution/windows/installer.nsi
if [ "$MODE" = parts ]; then
  [ -s "$DIR/uninstall.exe" ] || { echo "makensis wrote no uninstaller (it needs NSIS 3.08 or later)" >&2; exit 1; }
  echo "To sign: $DIR/launcher.exe $DIR/uninstall.exe"
else
  echo "Built $OUT"
fi
