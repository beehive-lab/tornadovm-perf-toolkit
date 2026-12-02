# -*- mode: python -*-
# SPDX-License-Identifier: Apache-2.0
# Build: pyinstaller packaging/pyinstaller/tornadovm-perf-toolkit.spec --noconfirm
# Produces a one-folder app (dist/TornadoVM Performance Toolkit[.app]). One-folder (not one-file)
# keeps every bundled library as a separate, replaceable file.
import sys
from PyInstaller.utils.hooks import collect_data_files, collect_submodules

APP = "TornadoVM Performance Toolkit"
datas = []
datas += collect_data_files("tornadovm_perf_toolkit")      # web/ (HTML, JS, CSS, logo)
datas += collect_data_files("tornado_perf_core")           # compat/*.toml
datas += collect_data_files("plotly")                      # plotly.js and validators
datas += collect_data_files("webview")                     # pywebview JS and platform libraries
hiddenimports = collect_submodules("webview.platforms") + collect_submodules("tornado_perf_core")

a = Analysis([SPECPATH + "/launch.py"], datas=datas, hiddenimports=hiddenimports,
             excludes=["tkinter", "matplotlib", "IPython", "streamlit", "PyQt5", "PyQt6", "PySide2", "PySide6",
                       "gi"],  # Qt and GTK are LGPL: never bundled (Linux uses the system GTK WebKit)
             noarchive=False)
pyz = PYZ(a.pure)
icon = {"darwin": SPECPATH + "/../macos/icon.icns", "win32": SPECPATH + "/../windows/icon.ico"}.get(sys.platform)
exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name="tornadovm-perf-toolkit", console=False,
          icon=icon if icon and __import__("os").path.exists(icon) else None)
coll = COLLECT(exe, a.binaries, a.datas, name=APP)
if sys.platform == "darwin":
    app = BUNDLE(coll, name=f"{APP}.app", bundle_identifier="org.beehive-lab.tornadovm-perf-toolkit",
                 icon=icon if icon and __import__("os").path.exists(icon) else None,
                 info_plist={"NSHighResolutionCapable": True, "LSMinimumSystemVersion": "11.0"})
