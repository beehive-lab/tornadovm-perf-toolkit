# SPDX-License-Identifier: Apache-2.0
"""The native menu bar: File, View, Help.

On macOS the menus appear in the system menu bar, on Windows and Linux in the window. The
actions reuse the bridge API (``Api``) and steer the page through ``evaluate_js``.
"""
from __future__ import annotations

import json
import sys
import webbrowser
from typing import Callable

from . import __version__

DOCS = "https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/"
ISSUES = "https://github.com/beehive-lab/tornadovm-perf-toolkit/issues"

VIEWS = [("Home", "home"), ("1 · Java profiling", "java"), ("2 · TornadoVM profiling", "tornado"), None,
         ("Sessions", "sessions"), ("Compare", "compare"), ("Sweeps", "sweeps"), None,
         ("TornadoPulse", "pulse"), ("TornadoViz", "viz"), None, ("System", "system"), ("Settings", "settings")]


class MenuActions:
    """What the menu items do; ``window`` is a pywebview window (or a stand-in in tests)."""

    def __init__(self, api, get_window: Callable, open_url: Callable[[str], object] = webbrowser.open):
        self.api = api
        self.get_window = get_window
        self.open_url = open_url

    # -- page helpers ----------------------------------------------------------------------------
    def js(self, code: str):
        window = self.get_window()
        return window.evaluate_js(code) if window else None

    def go(self, view: str, arg=None) -> None:
        self.js(f"go({json.dumps(view)}{', ' + json.dumps(arg) if arg is not None else ''})")

    def toast(self, message: str, kind: str = "info") -> None:
        self.js(f"toast({json.dumps(message)}, {json.dumps(kind)})")

    def current_session(self) -> str:
        sid = self.js("(state.view === 'sessions' && state.selectedSession) || ''")
        if not sid:
            self.toast("Open a session first (Results → Sessions), then use this again.")
        return sid or ""

    # -- File ------------------------------------------------------------------------------------
    def open_recording(self) -> None:
        path = self.api.choose_path("file", "Open a recording").get("path")
        if not path:
            return
        result = self.api.import_into_session(path)
        if "error" in result:
            self.toast(f"Could not open {path}: {result['error']}", "error")
        else:
            self.go("sessions", result["session"])

    def import_into_session(self) -> None:
        sid = self.current_session()
        if not sid:
            return
        path = self.api.choose_path("file", "Add a file to this session").get("path")
        if path:
            result = self.api.import_into_session(path, "", sid)
            if "error" in result:
                self.toast(result["error"], "error")
            else:
                self.go("sessions", sid)

    def export_session(self) -> None:
        sid = self.current_session()
        if not sid:
            return
        dest = self.api.choose_path("save", "Export the session (zip)").get("path")
        if dest:
            result = self.api.export_session(sid, dest)
            note = " ".join(result.get("notes") or [])
            self.toast(result.get("error") or f"Exported to {result.get('path', dest)}" + (f". {note}" if note else ""),
                       "error" if "error" in result else "info")

    def save_report(self) -> None:
        sid = self.current_session()
        if not sid:
            return
        dest = self.api.choose_path("save", "Save an HTML report").get("path")
        if dest:
            result = self.api.save_report(sid, dest)
            self.toast(result.get("error") or f"Report saved to {result.get('path', dest)}",
                       "error" if "error" in result else "info")

    def open_sessions_folder(self) -> None:
        self.api.open_path(str(self.api._store.root))

    def quit(self) -> None:
        window = self.get_window()
        if window:
            window.destroy()

    # -- View / Help -----------------------------------------------------------------------------
    def theme(self, choice: str) -> None:
        self.js(f"setTheme({json.dumps(choice)})")

    def reload(self) -> None:
        self.js("location.reload()")

    def about(self) -> None:
        self.toast(f"TornadoVM Performance Toolkit {__version__} · Apache-2.0 · runs locally, no server")


def build_menu(actions: MenuActions, platform: str = sys.platform) -> list:
    from webview.menu import Menu, MenuAction, MenuSeparator

    def views():
        items = []
        for entry in VIEWS:
            if entry is None:
                items.append(MenuSeparator())
            else:
                label, view = entry
                items.append(MenuAction(label, lambda v=view: actions.go(v)))
        return items

    return [
        Menu("File", [
            MenuAction("Open recording…", actions.open_recording),
            MenuAction("Add file to this session…", actions.import_into_session),
            MenuSeparator(),
            MenuAction("Export session…", actions.export_session),
            MenuAction("Save HTML report…", actions.save_report),
            MenuSeparator(),
            MenuAction("Open sessions folder", actions.open_sessions_folder),
            MenuSeparator(),
            MenuAction("Quit", actions.quit),
        ]),
        # macOS: pywebview already adds Edit and View menus, so the pages go in "Go" (as in Finder)
        Menu("Go" if platform == "darwin" else "View", views() + [
            MenuSeparator(),
            Menu("Theme", [MenuAction("Auto – follow the system", lambda: actions.theme("auto")),
                           MenuAction("Light", lambda: actions.theme("light")),
                           MenuAction("Dark", lambda: actions.theme("dark"))]),
            MenuAction("Reload", actions.reload),
        ]),
        Menu("Help", [
            MenuAction("Tutorial and options", lambda: actions.open_url(DOCS + "TUTORIAL.md")),
            MenuAction("Getting started", lambda: actions.open_url(DOCS + "GETTING_STARTED.md")),
            MenuAction("Command line – tornado-perf", lambda: actions.open_url(DOCS + "CLI_CONTRACT.md")),
            MenuSeparator(),
            MenuAction("Report an issue", lambda: actions.open_url(ISSUES)),
            MenuAction("About", actions.about),
        ]),
    ]


def put_file_first(main_menu) -> bool:
    """macOS: move "File" right after the application menu (pywebview appends custom menus after
    its own Edit and View). Works on an NSMenu, or anything with the same few methods."""
    items = list(main_menu.itemArray())
    titles = [str(i.title()) for i in items]
    if "File" not in titles or titles.index("File") == 1:
        return "File" in titles
    item = items[titles.index("File")]
    main_menu.removeItem_(item)
    main_menu.insertItem_atIndex_(item, 1)
    return True


def keep_file_first(browser_view_cls) -> None:
    """macOS: pywebview rebuilds the menu bar (at start and when a window becomes key) with its own
    Edit and View menus first and ours appended. Wrap that step so "File" always comes right
    after the application menu: App, File, Edit, View, Go, Help."""
    original = browser_view_cls._recreate_menus
    if getattr(original, "_file_first", False):
        return

    def recreate_menus(self, user_menu):
        menu = original(self, user_menu)
        try:
            put_file_first(menu)
        except Exception:  # cosmetic: never break the window over menu order
            pass
        return menu

    recreate_menus._file_first = True
    browser_view_cls._recreate_menus = recreate_menus


def order_mac_menu() -> None:
    """Call before webview.start on macOS (a no-op elsewhere or with another pywebview)."""
    if sys.platform != "darwin":
        return
    try:
        from webview.platforms import cocoa
        keep_file_first(cocoa.BrowserView)
    except Exception:
        pass
