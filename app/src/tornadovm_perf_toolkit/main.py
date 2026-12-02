# SPDX-License-Identifier: Apache-2.0
"""Desktop entry point: a native window (pywebview) showing local HTML/JS.

No web server is started: the page is loaded from local files (file:// URL) and calls Python
through pywebview's in-process bridge (``window.pywebview.api``).
"""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from importlib import resources
from pathlib import Path

from platformdirs import user_cache_dir

from . import __version__
from .api import Api

APP_TITLE = "TornadoVM Performance Toolkit"


def prepare_web_dir(dest: Path | None = None) -> Path:
    """Copy the UI files and Plotly.js (from the installed plotly package) to a local folder."""
    dest = dest or Path(user_cache_dir("tornadovm-perf-toolkit")) / f"web-{__version__}"
    dest.mkdir(parents=True, exist_ok=True)
    web = resources.files(__package__).joinpath("web")
    for item in web.iterdir():
        if item.is_file():
            target = dest / item.name
            data = item.read_bytes()
            if not target.exists() or target.read_bytes() != data:
                target.write_bytes(data)
    plotly_js = dest / "plotly.min.js"
    if not plotly_js.exists():
        from plotly.offline import get_plotlyjs
        plotly_js.write_text(get_plotlyjs(), encoding="utf-8")
    return dest


def set_app_identity(icon: Path) -> None:
    """Show the toolkit's name and icon instead of Python's when running from source.

    Installed builds (PyInstaller .app / .exe) carry the icon themselves; this only matters when the
    app is started with ``tornadovm-perf-toolkit`` from a Python environment. Best effort: any failure
    leaves the default icon.
    """
    try:
        if sys.platform == "darwin":
            from AppKit import NSApplication, NSImage  # PyObjC (MIT), installed with pywebview on macOS
            from Foundation import NSBundle
            info = NSBundle.mainBundle().infoDictionary()
            if info is not None:
                info["CFBundleName"] = APP_TITLE  # menu-bar and Dock name instead of "Python"
            image = NSImage.alloc().initWithContentsOfFile_(str(icon))
            if image is not None:
                NSApplication.sharedApplication().setApplicationIconImage_(image)
        elif sys.platform.startswith("win"):
            import ctypes
            # Own taskbar group (and icon) instead of python.exe's.
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("BeehiveLab.TornadoVMPerformanceToolkit")
    except Exception:  # cosmetic only
        pass


# Variables an app started from the Dock / Finder / a desktop menu needs from the user's shell.
SHELL_VARIABLES = ("PATH", "JAVA_HOME", "TORNADOVM_HOME", "TORNADO_SDK", "ROCM_PATH", "CUDA_HOME",
                   "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "JITLLM_ROOT")


def load_shell_environment(timeout: float = 10.0) -> list[str]:
    """When not started from a terminal (macOS Dock/Finder, Linux desktop menu), take the
    variables above from the user's login shell, as VS Code and other editors do: otherwise
    TornadoVM, the JDK and tools like jitLLM's launcher are not found. Returns what was set."""
    if sys.platform.startswith("win") or os.environ.get("TERM") or os.environ.get("TORNADO_PERF_NO_SHELL_ENV"):
        return []
    shell = os.environ.get("SHELL") or ("/bin/zsh" if sys.platform == "darwin" else "/bin/bash")
    marker = "__TORNADO_PERF_ENV__"
    try:
        out = subprocess.run([shell, "-ilc", f"echo {marker}; env -0"], capture_output=True, timeout=timeout,
                             stdin=subprocess.DEVNULL).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    _, _, tail = out.partition(marker.encode() + b"\n")
    changed = []
    for item in tail.split(b"\0"):
        name, sep, value = item.decode("utf-8", errors="replace").partition("=")
        if sep and name in SHELL_VARIABLES and value and os.environ.get(name) != value:
            os.environ[name] = value
            changed.append(name)
    return changed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="tornadovm-perf-toolkit", description=APP_TITLE)
    parser.add_argument("--settings", type=Path, help="settings.json to use")
    parser.add_argument("--debug", action="store_true", help="enable the web inspector")
    parser.add_argument("--web-dir", type=Path, help=argparse.SUPPRESS)
    parser.add_argument("--import", dest="import_file", type=Path, metavar="FILE",
                        help="import a profiler output / bytecode log / session zip and show it "
                             "(used by TornadoInsight and other tools to hand over results)")
    parser.add_argument("--session", help="open this session id")
    parser.add_argument("--self-test", action="store_true",
                        help="check the installation without opening a window, then exit")
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test(args)
    load_shell_environment()

    try:
        import webview
    except ImportError:
        print("pywebview is not installed: pip install pywebview", file=sys.stderr)
        return 1

    web_dir = prepare_web_dir(args.web_dir)
    api = Api(args.settings)
    start = ""
    if args.import_file:
        result = api.import_into_session(str(args.import_file.resolve()))
        if "error" in result:
            print(f"Import failed: {result['error']}", file=sys.stderr)
        else:
            start = f"#sessions={result['session']}"
    elif args.session:
        start = f"#sessions={args.session}"
    window = webview.create_window(APP_TITLE, url=(web_dir / "index.html").as_uri() + start, js_api=api,
                                   width=1400, height=900, min_size=(960, 640),
                                   text_select=True)  # users copy paths, commands and numbers
    api._attach(window)
    icon = web_dir / "icon.png"
    set_app_identity(icon)
    # http_server=False: load from file://, never start pywebview's built-in HTTP server.
    # icon: used by the GTK/Qt backends (Linux); macOS and Windows are handled in set_app_identity.
    from .menus import MenuActions, build_menu, order_mac_menu
    menu = build_menu(MenuActions(api, lambda: window))  # File, View/Go, Help (macOS: the system menu bar)
    order_mac_menu()  # macOS: File right after the app menu, also when pywebview rebuilds the menu bar
    webview.start(debug=args.debug, http_server=False, private_mode=True, icon=str(icon), menu=menu)
    return 0


def self_test(args) -> int:
    """Used by the packaging CI: the frozen app must find its UI files, Plotly.js and the matrix."""
    import json
    web_dir = prepare_web_dir(args.web_dir)
    required = ["index.html", "app.js", "style.css", "plotly.min.js"]
    missing = [f for f in required if not (web_dir / f).is_file()]
    api = Api(args.settings)
    system = api.get_system()
    apps = api.list_apps()  # the recipes (tornado_perf_core/recipes/*.toml) must be bundled
    ok = not missing and "error" not in system and bool(apps.get("apps"))
    print(json.dumps({"ok": ok, "web_dir": str(web_dir), "missing": missing,
                      "apps": [a["id"] for a in apps.get("apps", [])],
                      "tools": [t["id"] for t in system.get("tools", [])],
                      "error": system.get("error")}, indent=2))
    try:
        import webview  # noqa: F401
    except ImportError:
        print("warning: pywebview is not importable; the window cannot open", file=sys.stderr)
    return 0 if ok else 1


def clean_web_cache() -> None:
    shutil.rmtree(Path(user_cache_dir("tornadovm-perf-toolkit")), ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
