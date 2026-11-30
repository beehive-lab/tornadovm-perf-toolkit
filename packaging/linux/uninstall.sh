#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
DATA="${XDG_DATA_HOME:-$HOME/.local/share}"
rm -rf "$DATA/tornadovm-perf-toolkit"
rm -f "$DATA/applications/tornadovm-perf-toolkit.desktop" "$DATA/icons/hicolor/256x256/apps/tornadovm-perf-toolkit.png"
for exe in tornadovm-perf-toolkit tornado-perf tornadovm-pulse tornadoviz; do rm -f "$HOME/.local/bin/$exe"; done
echo "Uninstalled (sessions and settings in your config/data folders were kept)."
