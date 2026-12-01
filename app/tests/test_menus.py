# SPDX-License-Identifier: Apache-2.0
"""The native menu bar: structure and what the actions do (with a stand-in window)."""
import pytest

pytest.importorskip("webview")

from tornadovm_perf_toolkit.menus import MenuActions, build_menu  # noqa: E402


class FakeWindow:
    def __init__(self, view="sessions", session="s-1"):
        self.calls, self.destroyed = [], False
        self.view, self.session = view, session

    def evaluate_js(self, code):
        self.calls.append(code)
        if code.startswith("(state.view"):
            return self.session if self.view == "sessions" else ""
        return None

    def destroy(self):
        self.destroyed = True


class FakeApi:
    def __init__(self, path="/tmp/rec.json"):
        self.path, self.done = path, []

        class Store:
            root = "/data/sessions"
        self._store = Store()

    def choose_path(self, kind="file", title=""):
        return {"path": self.path}

    def import_into_session(self, path, tool="", session_id=""):
        self.done.append(("import", path, session_id))
        return {"session": session_id or "new-1"}

    def export_session(self, sid, dest):
        self.done.append(("export", sid, dest))
        return {"path": dest}

    def save_report(self, sid, dest):
        self.done.append(("report", sid, dest))
        return {"path": dest}

    def open_path(self, path):
        self.done.append(("open", path))


def test_menu_structure():
    menus = build_menu(MenuActions(FakeApi(), lambda: None))
    assert [m.title for m in menus] == ["File", "View", "Help"]
    file_items = [getattr(i, "title", None) for i in menus[0].items]
    assert "Open recording…" in file_items and "Export session…" in file_items and "Quit" in file_items
    view_items = [getattr(i, "title", None) for i in menus[1].items]
    assert "1 · Java profiling" in view_items and "2 · TornadoVM profiling" in view_items


def test_file_actions():
    window, api = FakeWindow(), FakeApi()
    actions = MenuActions(api, lambda: window)
    actions.open_recording()
    assert api.done[-1] == ("import", "/tmp/rec.json", "") and window.calls[-1] == 'go("sessions", "new-1")'
    actions.export_session()
    assert api.done[-1] == ("export", "s-1", "/tmp/rec.json") and "Exported" in window.calls[-1]
    actions.save_report()
    assert api.done[-1][0] == "report"
    actions.open_sessions_folder()
    assert api.done[-1] == ("open", "/data/sessions")
    actions.quit()
    assert window.destroyed


def test_session_actions_need_an_open_session():
    window, api = FakeWindow(view="home"), FakeApi()
    MenuActions(api, lambda: window).export_session()
    assert not api.done and "Open a session first" in window.calls[-1]


def test_view_and_help():
    window, opened = FakeWindow(), []
    actions = MenuActions(FakeApi(), lambda: window, open_url=opened.append)
    actions.go("java")
    actions.theme("dark")
    assert window.calls[-2:] == ['go("java")', 'setTheme("dark")']
    help_menu = build_menu(actions)[2]
    help_menu.items[0].function()
    assert opened[-1].endswith("docs/TUTORIAL.md")


def test_macos_names_and_order():
    from tornadovm_perf_toolkit.menus import put_file_first
    assert [m.title for m in build_menu(MenuActions(FakeApi(), lambda: None), platform="darwin")] == ["File", "Go", "Help"]

    class Item:
        def __init__(self, t):
            self.t = t

        def title(self):
            return self.t

    class Bar:
        def __init__(self, titles):
            self.items = [Item(t) for t in titles]

        def itemArray(self):
            return self.items

        def removeItem_(self, item):
            self.items.remove(item)

        def insertItem_atIndex_(self, item, i):
            self.items.insert(i, item)

    bar = Bar(["TornadoVM Performance Toolkit", "Edit", "View", "File", "Go", "Help"])
    assert put_file_first(bar)
    assert [i.title() for i in bar.items] == ["TornadoVM Performance Toolkit", "File", "Edit", "View", "Go", "Help"]


def test_file_stays_first_when_the_menu_bar_is_rebuilt():
    from tornadovm_perf_toolkit.menus import keep_file_first

    class Item:
        def __init__(self, t):
            self.t = t

        def title(self):
            return self.t

    class Bar:
        def __init__(self, titles):
            self.items = [Item(t) for t in titles]

        def itemArray(self):
            return self.items

        def removeItem_(self, item):
            self.items.remove(item)

        def insertItem_atIndex_(self, item, i):
            self.items.insert(i, item)

    class BrowserView:  # stands in for pywebview's cocoa.BrowserView
        builds = 0

        def _recreate_menus(self, user_menu):
            BrowserView.builds += 1
            return Bar(["App", "Edit", "View", *[m.title for m in user_menu]])

    keep_file_first(BrowserView)
    keep_file_first(BrowserView)  # idempotent
    user_menu = build_menu(MenuActions(FakeApi(), lambda: None), platform="darwin")
    for _ in range(2):  # at start, and again when the window becomes key
        titles = [i.title() for i in BrowserView()._recreate_menus(user_menu).items]
        assert titles == ["App", "File", "Edit", "View", "Go", "Help"]
    assert BrowserView.builds == 2


@pytest.mark.parametrize("platform", ["linux", "win32", "darwin"])
def test_labels_make_valid_gtk_action_names(platform):
    """pywebview's GTK backend turns each label into a Gio action name ("app._<Menu>_<Label>", spaces
    become "_"). GLib rejects ":" and "(...)" in it (read as an action target) and aborts the whole app on start."""
    from webview.menu import Menu, MenuAction

    def names(items, prefix=""):
        for item in items:
            if isinstance(item, Menu):
                yield from names(item.items, f"{prefix}_{item.title}")
            elif isinstance(item, MenuAction):
                yield item.title, f"app.{prefix}_{item.title}".replace(" ", "_")

    try:  # GLib's own parser when PyGObject is there; else the characters it is known to reject
        from gi.repository import Gio, GLib

        def valid(name):
            try:
                Gio.Action.parse_detailed_name(name)
                return True
            except GLib.Error:
                return False
    except ImportError:
        def valid(name):
            return not any(c in name for c in ":()")

    bad = [t for t, n in names(build_menu(MenuActions(FakeApi(), lambda: None), platform=platform))
           if not valid(n) or any(c in t for c in ":()")]
    assert bad == []
