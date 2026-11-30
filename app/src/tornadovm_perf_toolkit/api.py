# SPDX-License-Identifier: Apache-2.0
"""Python side of the desktop UI.

Every public method of :class:`Api` is callable from JavaScript as
``window.pywebview.api.<name>(...)`` and returns JSON-serializable data. Errors are returned
as ``{"error": message}`` so the UI can show them instead of failing silently.
"""
from __future__ import annotations

import functools
import json
import os
import subprocess
import sys
import threading
import traceback
from collections import Counter
from pathlib import Path

import plotly.graph_objects as go

from tornado_perf_core.adapters import ADAPTERS, Artifact
from tornado_perf_core.comparison import compare
from tornado_perf_core.correlation import correlate
from tornado_perf_core.discovery import Environment, availability, discover
from tornado_perf_core.env.tool_probe import TOOLS
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import RunConfig, SessionStore
from tornado_perf_core.settings import Settings
from tornadoviz import MEMORY_TIMELINE_HELP, load_log
from tornadoviz.report import figures as viz_figures
from tornadovm_pulse import ProfileData, charts
from tornadovm_pulse.analysis import convert_time

IS_WINDOWS = sys.platform.startswith("win")
IS_MAC = sys.platform == "darwin"


def _fig(fig: go.Figure, theme: str) -> dict:
    fig.update_layout(template="plotly_dark" if theme == "dark" else "plotly_white",
                      paper_bgcolor="rgba(0,0,0,0)", plot_bgcolor="rgba(0,0,0,0)",
                      margin=dict(l=50, r=20, t=50, b=50), autosize=True)
    fig.layout.width = fig.layout.height = None
    return json.loads(fig.to_json())


def _records(df) -> list[dict]:
    return json.loads(df.to_json(orient="records"))


def safe(method):
    @functools.wraps(method)
    def wrapper(self, *args, **kwargs):
        try:
            return method(self, *args, **kwargs)
        except Exception as exc:  # shown in the UI
            traceback.print_exc()
            return {"error": str(exc) or exc.__class__.__name__}
    return wrapper


class Api:
    def __init__(self, settings_file: Path | None = None):
        self._settings_file = settings_file
        self._settings = Settings.load(settings_file)
        self._lock = threading.Lock()
        self._env: Environment | None = None
        self._store = SessionStore(self._settings.sessions_path)
        self._runner = Runner(self._store)
        self._window = None  # set by main.py; used for native file dialogs
        self._profiles: dict[str, ProfileData] = {}
        self._viz: dict[str, object] = {}

    def _attach(self, window) -> None:
        self._window = window

    # -- environment -------------------------------------------------------------------------

    def _environment(self, refresh: bool = False) -> Environment:
        with self._lock:
            if self._env is None or refresh:
                self._env = discover(self._settings)
            return self._env

    @safe
    def get_system(self, refresh: bool = False) -> dict:
        env = self._environment(refresh)
        return {"environment": env.to_dict(), "tools": [c.to_dict() for c in availability(env)],
                "tool_names": {a.id: a.name for a in ADAPTERS.values()},
                "manual": {a.id: a.instructions(None) for a in ADAPTERS.values() if a.manual_capture}}

    # -- settings ----------------------------------------------------------------------------

    @safe
    def get_settings(self) -> dict:
        return {"settings": self._settings.to_dict(), "tools": [{"id": t.id, "name": t.name} for t in TOOLS]}

    @safe
    def save_settings(self, data: dict) -> dict:
        self._settings.update({k: v for k, v in data.items() if k != "sessions_path"})
        self._settings.save(self._settings_file)
        self._store = SessionStore(self._settings.sessions_path)
        self._runner = Runner(self._store)
        return self.get_system(refresh=True)

    # -- dialogs and OS integration -----------------------------------------------------------

    @safe
    def choose_path(self, kind: str = "file", title: str = "") -> dict:
        if self._window is None:
            return {"path": ""}
        import webview
        dialog = {"file": webview.OPEN_DIALOG, "folder": webview.FOLDER_DIALOG,
                  "save": webview.SAVE_DIALOG}[kind]
        result = self._window.create_file_dialog(dialog)
        if not result:
            return {"path": ""}
        return {"path": result if isinstance(result, str) else result[0]}

    @safe
    def open_path(self, path: str) -> dict:
        """Open a file or folder with the OS default application."""
        _open_with_os(path)
        return {"ok": True}

    @safe
    def open_artifact(self, session_id: str, rel_path: str, tool: str) -> dict:
        path = (self._store.path(session_id) / rel_path).resolve()
        if self._store.path(session_id).resolve() not in path.parents:
            raise ValueError("Artifact is outside the session folder")
        adapter = ADAPTERS.get(tool)
        status = self._environment().tools.get(tool)
        command = adapter.native_command(path, status.path if status else "") if adapter else []
        if command:
            try:
                _spawn(command)
                return {"ok": True, "how": command[0]}
            except OSError:
                pass  # fall back to the OS default application
        _open_with_os(str(path))
        return {"ok": True, "how": "default application"}

    @safe
    def launch_tool_gui(self, tool: str) -> dict:
        status = self._environment().tools.get(tool)
        if not status or not status.installed:
            raise ValueError("Tool not installed")
        exe = Path(status.path)
        gui = {"rgp": "RadeonDeveloperPanel", "nsight-systems": "nsys-ui", "vtune": "vtune-gui",
               "uprof": "AMDuProf"}.get(tool)
        candidate = exe.with_name(gui + (".exe" if IS_WINDOWS else "")) if gui else exe
        _spawn([str(candidate if candidate.exists() else exe)])
        return {"ok": True}

    # -- runs ------------------------------------------------------------------------------------

    @safe
    def start_run(self, config: dict, target_keys: list[str], tools: list[str]) -> dict:
        env = self._environment()
        cfg = RunConfig.from_dict(config)
        targets = [env.target(k) for k in target_keys]
        if not targets or any(t is None for t in targets):
            raise ValueError("Choose at least one valid target.")
        if len(targets) == 1:
            session = self._runner.start(env, cfg, targets[0], tools)
        else:
            session = self._runner.start_comparison(env, cfg, targets, tools)
        return {"session": session.id, "kind": session.kind}

    @safe
    def run_status(self, session_id: str) -> dict:
        session = self._store.get(session_id)
        handle = self._runner.handles.get(session_id)
        log = list(handle.log[-200:]) if handle else []
        if handle and handle.child:
            log = list(handle.child.log[-200:])
        children = [self._store.get(c).to_dict() for c in session.children]
        return {"session": session.to_dict(), "running": handle is not None, "log": log, "children": children}

    @safe
    def cancel_run(self, session_id: str) -> dict:
        self._runner.cancel(session_id)
        return {"ok": True}

    # -- sessions --------------------------------------------------------------------------------

    @safe
    def list_sessions(self) -> dict:
        return {"sessions": [{"id": s.id, "name": s.name, "kind": s.kind, "status": s.status, "created": s.created,
                              "target": s.target.get("label", ""), "tools": s.tools, "parent": s.parent,
                              "wall_time_s": s.wall_time_s} for s in self._store.list()],
                "folder": str(self._store.root)}

    @safe
    def get_session(self, session_id: str, theme: str = "light") -> dict:
        session = self._store.get(session_id)
        data = {"session": session.to_dict(), "folder": str(self._store.path(session_id)),
                "correlation": correlate(session), "figures": {}}
        flame = next((a for a in session.artifacts if a["tool"] == "async-profiler" and a["kind"] == "flamegraph"),
                     None)
        if flame:
            data["figures"]["flame"] = _fig(_icicle((self._store.path(session_id) / flame["path"]).read_text(
                errors="replace")), theme)
        return data

    @safe
    def delete_session(self, session_id: str) -> dict:
        if session_id in self._runner.handles:
            raise ValueError("Session is still running")
        session = self._store.get(session_id)
        for child in session.children:
            self._store.delete(child)
        self._store.delete(session_id)
        return {"ok": True}

    @safe
    def export_session(self, session_id: str, dest: str) -> dict:
        return {"path": str(self._store.export_zip(session_id, Path(dest)))}

    @safe
    def import_into_session(self, path: str, tool: str = "", session_id: str = "") -> dict:
        if path.lower().endswith(".zip"):
            return {"session": self._store.import_zip(Path(path)).id}
        session = self._store.import_file(Path(path), tool or None, session_id or None)
        return {"session": session.id}

    # -- comparison --------------------------------------------------------------------------------

    @safe
    def get_comparison(self, session_ids: list[str], theme: str = "light") -> dict:
        sessions = []
        for sid in session_ids:
            s = self._store.get(sid)
            sessions += [self._store.get(c) for c in s.children] if s.kind == "comparison" else [s]
        result = compare(sessions)
        rows = result["rows"]
        labels = [r["label"] for r in rows]
        fig = go.Figure()
        for key, name, color in (("kernel_time_ns", "Kernel", "#1f77b4"), ("copy_in_time_ns", "Copy-In", "#2ca02c"),
                                 ("copy_out_time_ns", "Copy-Out", "#d62728"),
                                 ("dispatch_time_ns", "Dispatch", "#ff7f0e"),
                                 ("compile_time_ns", "Compilation", "#9467bd"),
                                 ("other_time_ns", "Other TornadoVM", "#8c8c8c")):
            fig.add_bar(name=name, x=labels, y=[convert_time(r[key] or 0, "ms") for r in rows], marker_color=color)
        fig.update_layout(barmode="stack", title="TornadoVM time (ms)", yaxis_title="ms")
        wall = go.Figure(go.Bar(x=labels, y=[r["wall_time_s"] or 0 for r in rows], marker_color="#3b82f6",
                                text=[f"{r['speedup']:.2f}x" if r["speedup"] else "" for r in rows],
                                textposition="outside"))
        wall.update_layout(title="Wall time (s), label = speedup vs. Java", yaxis_title="s")
        result["figures"] = {"breakdown": _fig(fig, theme), "wall": _fig(wall, theme)}
        return result

    # -- TornadoPulse / TornadoViz views ------------------------------------------------------

    def _profile(self, path: str) -> ProfileData:
        if path not in self._profiles:
            self._profiles[path] = ProfileData.from_file(path)
        return self._profiles[path]

    def _session_file(self, session_id: str, kind: str) -> str:
        session = self._store.get(session_id)
        art = next((a for a in session.artifacts if a["kind"] == kind), None)
        if not art:
            raise ValueError(f"Session has no {kind} data")
        return str(self._store.path(session_id) / art["path"])

    @safe
    def pulse_view(self, path: str = "", session_id: str = "", unit: str = "ms", graph: str = "",
                   theme: str = "light") -> dict:
        path = path or self._session_file(session_id, "profile")
        profile = self._profile(path)
        figs = {k: _fig(v, theme) for k, v in charts.all_figures(profile, unit).items()}
        graphs = profile.task_graphs
        graph = graph if graph in graphs else (graphs[0] if graphs else "")
        if graph:
            figs["task_graph"] = _fig(charts.task_graph_breakdown(profile, graph, unit), theme)
        totals = {k: (convert_time(v, unit) if k.endswith("_time") else v) for k, v in profile.totals().items()}
        copy = profile.copy_analysis()
        copy[f"Total Time ({unit})"] = convert_time(copy.pop("Total Time (ns)"), unit)
        breakdown = profile.execution_breakdown()
        for col in [c for c in breakdown.columns if c.endswith("Time")]:
            breakdown[col] = convert_time(breakdown[col], unit)
        fw = profile.first_vs_warm()
        for col in ("first", "warm_mean"):
            fw[col] = convert_time(fw[col], unit)
        return {"path": path, "unit": unit, "graphs": graphs, "graph": graph, "figures": figs, "totals": totals,
                "devices": profile.devices, "backends": profile.backends, "help": charts.HELP,
                "tables": {"copy": _records(copy), "breakdown": _records(breakdown), "first_vs_warm": _records(fw),
                           "summary": _records(profile.summary().describe().reset_index())}}

    @safe
    def pulse_csv(self, path: str, dest: str) -> dict:
        Path(dest).write_text(self._profile(path).to_csv(), encoding="utf-8")
        return {"path": dest}

    @safe
    def viz_view(self, path: str = "", session_id: str = "", theme: str = "light") -> dict:
        path = path or self._session_file(session_id, "bytecodes")
        if path not in self._viz:
            self._viz[path] = load_log(Path(path).read_text(encoding="utf-8", errors="replace"))
        viz = self._viz[path]
        figs = {k: _fig(v, theme) for k, v in viz_figures(viz).items()}
        return {"path": path, "metrics": viz.summary_metrics(), "figures": figs, "help": MEMORY_TIMELINE_HELP,
                "tasks": _records(viz.generate_task_summary()),
                "bytecodes": _records(viz.get_detailed_bytecode_view().head(2000)),
                "devices": sorted({g.device for g in viz.task_graphs})}


def _icicle(collapsed: str, max_nodes: int = 3000) -> go.Figure:
    """Flame graph (icicle) from async-profiler collapsed stacks, limited to the heaviest frames."""
    counts: Counter = Counter()
    for line in collapsed.splitlines():
        stack, _, n = line.rpartition(" ")
        if stack and n.isdigit():
            frames = stack.split(";")
            for depth in range(1, len(frames) + 1):
                counts[";".join(frames[:depth])] += int(n)
    keep = dict(counts.most_common(max_nodes))
    ids = [k for k in keep if k.rsplit(";", 1)[0] in keep or ";" not in k]
    fig = go.Figure(go.Icicle(ids=ids, labels=[i.rsplit(";", 1)[-1] for i in ids],
                              parents=[i.rsplit(";", 1)[0] if ";" in i else "" for i in ids],
                              values=[keep[i] for i in ids], branchvalues="total", tiling=dict(orientation="v"),
                              hovertemplate="%{label}<br>%{value} samples<extra></extra>"))
    fig.update_layout(title="async-profiler flame graph (heaviest frames)", height=600)
    return fig


def _spawn(command: list[str]) -> None:
    kwargs: dict = {"stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
    if IS_WINDOWS:
        kwargs["creationflags"] = getattr(subprocess, "DETACHED_PROCESS", 0)
    else:
        kwargs["start_new_session"] = True
    subprocess.Popen(command, **kwargs)


def _open_with_os(path: str) -> None:
    if IS_WINDOWS:
        os.startfile(path)  # type: ignore[attr-defined]
    elif IS_MAC:
        _spawn(["open", path])
    else:
        _spawn(["xdg-open", path])
