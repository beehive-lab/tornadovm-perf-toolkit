#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Install the TornadoVM Performance Toolkit for the current user on Linux.
#
# The window uses the system GTK WebKit through PyGObject (both LGPL). They are NOT bundled:
# they come from the distribution, so install them first, e.g.
#   Debian/Ubuntu: sudo apt install python3-venv python3-gi gir1.2-webkit2-4.1
#   Fedora:        sudo dnf install python3-gobject webkit2gtk4.1
#   Arch:          sudo pacman -S python-gobject webkit2gtk-4.1
#
# Usage: ./install.sh [WHEEL_DIR]   (default: the folder containing this script)
set -euo pipefail
WHEELS="${1:-$(cd "$(dirname "$0")" && pwd)}"
PREFIX="${XDG_DATA_HOME:-$HOME/.local/share}/tornadovm-perf-toolkit"
BIN="$HOME/.local/bin"
PY="$(command -v python3)"

if ! "$PY" -c "import sys; sys.exit(sys.version_info < (3, 10))"; then
  echo "$PY is Python $("$PY" -c 'import platform; print(platform.python_version())'); the toolkit needs 3.10 or later" >&2
  echo "(Ubuntu 22.04+, Debian 12+, Fedora 36+). On older systems use the command-line tools with pip in a newer Python." >&2
  exit 1
fi

if ! "$PY" -c "import gi; gi.require_version('WebKit2', '4.1')" 2>/dev/null && \
   ! "$PY" -c "import gi; gi.require_version('WebKit2', '4.0')" 2>/dev/null; then
  echo "PyGObject with WebKit2GTK is missing; install it with your package manager (see the top of this script)." >&2
  echo "The command-line tools (tornado-perf, tornadovm-pulse, tornadoviz) will still be installed." >&2
fi

"$PY" -m venv --system-site-packages "$PREFIX/venv"   # system site-packages: use the distro's PyGObject
"$PREFIX/venv/bin/pip" install --upgrade --quiet pip
# The toolkit's own four packages are installed from these wheel files, never from PyPI (a package
# with the same name and a higher version there must not win); only their dependencies come from PyPI.
OWN=()
for name in tornadovm_pulse tornadoviz tornado_perf_core tornadovm_perf_toolkit; do
  whl=( "$WHEELS"/"$name"-*.whl )
  if [ ! -f "${whl[0]}" ]; then echo "Missing $name-*.whl in $WHEELS" >&2; exit 1; fi
  OWN+=( "${whl[0]}" )
done
"$PREFIX/venv/bin/pip" install --quiet "${OWN[@]}"
# a rebuild keeps the version number: replace the toolkit's own packages even when pip thinks they are current
"$PREFIX/venv/bin/pip" install --quiet --force-reinstall --no-deps "${OWN[@]}"

mkdir -p "$BIN"
for exe in tornadovm-perf-toolkit tornado-perf tornadovm-pulse tornadoviz; do
  ln -sf "$PREFIX/venv/bin/$exe" "$BIN/$exe"
done

ICON_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/icons/hicolor/256x256/apps"
mkdir -p "$ICON_DIR" "${XDG_DATA_HOME:-$HOME/.local/share}/applications"
"$PREFIX/venv/bin/python" - "$ICON_DIR/tornadovm-perf-toolkit.png" <<'PY'
import shutil, sys
from importlib import resources
shutil.copy(resources.files("tornadovm_perf_toolkit").joinpath("web/logo.png"), sys.argv[1])
PY
cat > "${XDG_DATA_HOME:-$HOME/.local/share}/applications/tornadovm-perf-toolkit.desktop" <<DESKTOP
[Desktop Entry]
Type=Application
Name=TornadoVM Performance Toolkit
Comment=Performance analysis of TornadoVM applications on GPUs and multi-core CPUs
Exec=$BIN/tornadovm-perf-toolkit
Icon=tornadovm-perf-toolkit
Categories=Development;Profiling;
Terminal=false
DESKTOP
echo "Installed. Start it from your application menu or run: tornadovm-perf-toolkit"
