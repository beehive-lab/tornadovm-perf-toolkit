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

from tornado_perf_core.adapters import ADAPTERS
from tornado_perf_core.advisor import advise_session
from tornado_perf_core.comparison import compare, diff, drop_covered
from tornado_perf_core.projects import Project, ProjectStore, detect
from tornado_perf_core.report import PALETTE
from tornado_perf_core.correlation import correlate
from tornado_perf_core.discovery import Environment, availability, discover
from tornado_perf_core.env.jdk_probe import jdk_home
from tornado_perf_core.env.tool_probe import TOOLS
from tornado_perf_core.env.tornado_probe import strip_ansi
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import RunConfig, SessionStore
from tornado_perf_core.sweeps import SweepSpec, parse_values, sweep_result
from tornado_perf_core.settings import Settings
from tornadoviz import MEMORY_TIMELINE_HELP, load_log
from tornadoviz.report import figures as viz_figures
from tornadovm_pulse import ProfileData, charts
from tornadovm_pulse.analysis import convert_time

IS_WINDOWS = sys.platform.startswith("win")
IS_MAC = sys.platform == "darwin"


# Chart palette: validated for colour-vision deficiencies on both surfaces, slot 1 = TornadoVM purple.
CHART_COLORWAY = PALETTE  # the same series colours as the HTML report
CHART_THEME = {
    "light": {"text": "#17151A", "muted": "#5E5866", "grid": "#E6E5E7"},
    "dark": {"text": "#F1EFF3", "muted": "#B3A9BF", "grid": "#3A3442"},
}


def _fig(fig: go.Figure, theme: str) -> dict:
    t = CHART_THEME["dark" if theme == "dark" else "light"]
    own = fig.layout.margin  # a chart that needs more room (e.g. slanted labels) keeps it
    margin = {side: max(getattr(own, side) or 0, default)
              for side, default in (("l", 50), ("r", 20), ("t", 50), ("b", 50))}
    fig.update_layout(template="plotly_dark" if theme == "dark" else "plotly_white",
                      paper_bgcolor="rgba(0,0,0,0)", plot_bgcolor="rgba(0,0,0,0)", colorway=CHART_COLORWAY,
                      font=dict(family="system-ui, -apple-system, Segoe UI, Roboto, sans-serif", color=t["text"]),
                      margin=margin, autosize=True)
    if fig.layout.bargap is None:  # few bars should not fill the whole width
        from tornadovm_pulse.charts import fit_bars
        fit_bars(fig)
    fig.update_xaxes(gridcolor=t["grid"], linecolor=t["grid"], zerolinecolor=t["grid"])
    fig.update_yaxes(gridcolor=t["grid"], linecolor=t["grid"], zerolinecolor=t["grid"])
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
            if not isinstance(exc, ValueError):  # a refused input is expected: only its message
                traceback.print_exc()
            return {"error": str(exc) or exc.__class__.__name__}
    return wrapper


def _checked_java_home(data: dict, saved: str = "") -> dict:
    """The JDK home of the settings, as the JDK folder (with bin/java); a folder that is no JDK is refused,
    since TornadoVM would then pick a Java of its own. Empty: use JAVA_HOME / the java on PATH. Only a
    changed value is checked: a saved one that stopped being a JDK must not block saving other settings
    (the system view says the JDK is missing)."""
    if not str(data.get("java_home") or "").strip() or str(data["java_home"]).strip() == (saved or "").strip():
        return {}
    given = os.path.expanduser(str(data["java_home"]).strip())
    home = jdk_home(given)
    if not home:
        raise ValueError(f"JDK home: {given} is not a JDK (it has no bin/java). Choose the JDK folder, the one "
                         "with bin/ inside, or leave it empty to use JAVA_HOME.")
    return {"java_home": home}

class Api:
    def __init__(self, settings_file: Path | None = None):
        self._settings_file = settings_file
        self._settings = Settings.load(settings_file)
        self._lock = threading.Lock()
        self._env: Environment | None = None
        self._store = SessionStore(self._settings.sessions_path)
        self._projects = ProjectStore(self._settings.projects_path)
        self._runner = Runner(self._store)
        self._window = None  # set by main.py; used for native file dialogs
        self._profiles: dict[str, ProfileData] = {}
        self._viz: dict[str, object] = {}
        self._jobs: dict[str, dict] = {}  # GPU server runs started from New profile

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
        old_root, old_dir = self._settings.sessions_path, self._settings.sessions_dir
        running = list(self._runner.handles)
        data = {**data, **_checked_java_home(data, self._settings.java_home)}
        self._settings.update(data)
        if self._settings.sessions_path != old_root and running:
            self._settings.update({"sessions_dir": old_dir})
            raise ValueError("A run is in progress: change the sessions folder after it has finished.")
        self._settings.save(self._settings_file)
        if self._settings.sessions_path != old_root:
            # one Runner for the app's lifetime: it knows the runs in progress (cancel, status)
            self._store = SessionStore(self._settings.sessions_path)
            self._runner.store = self._store
        self._projects = ProjectStore(self._settings.projects_path)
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
    def start_sweep(self, config: dict, target_keys: list[str], tools: list[str], spec: dict) -> dict:
        env = self._environment()
        targets = [env.target(k) for k in target_keys]
        if not targets or any(t is None for t in targets):
            raise ValueError("Choose at least one valid target.")
        values = spec.get("values")
        values = parse_values(values) if isinstance(values, str) else values
        sweep = SweepSpec(parameter=spec.get("parameter") or "size", values=values,
                          where=spec.get("where") or "arg", template=spec.get("template") or "")
        session = self._runner.start_sweep(env, RunConfig.from_dict(config), targets, tools, sweep)
        return {"session": session.id, "kind": session.kind}

    @safe
    def get_sweep(self, session_id: str, theme: str = "light") -> dict:
        parent = self._store.get(session_id)
        result = sweep_result(parent, [self._store.get(c) for c in parent.children])
        fig = go.Figure()
        for t in result["targets"]:
            fig.add_scatter(x=result["values"], y=[r["times"].get(t["key"]) for r in result["rows"]], name=t["label"],
                            mode="lines+markers", line=dict(width=2), marker=dict(size=8),
                            hovertemplate="%{x}: %{y:.3f} s<extra>" + t["label"] + "</extra>")
        param = result["spec"]["parameter"]
        fig.update_layout(title=f"Wall time by {param} (s)", xaxis_title=param, yaxis_title="seconds",
                          xaxis_type="category", hovermode="x unified")
        result["figure"] = _fig(fig, theme)
        result["session"] = parent.to_dict()
        return result

    # -- trace ------------------------------------------------------------------------------------

    @safe
    def start_trace(self, config: dict) -> dict:
        from tornado_perf_core.trace import TraceConfig, start_trace
        session = start_trace(self._runner, self._environment(), TraceConfig.from_dict(config))
        return {"session": session.id, "kind": session.kind}

    @safe
    def stop_trace(self, session_id: str) -> dict:
        from tornado_perf_core.trace import stop_trace
        return {"ok": stop_trace(self._runner, session_id)}

    @safe
    def prepare_collect(self, name: str, sources: list[str]) -> dict:
        from tornado_perf_core.trace import prepare_collect
        session, how = prepare_collect(self._runner, self._environment(), name, sources)
        return {"session": session.id, "instructions": how}

    @safe
    def finish_collect(self, session_id: str) -> dict:
        from tornado_perf_core.trace import finish_collect
        session = finish_collect(self._runner, self._environment(), session_id)
        return {"session": session.id, "status": session.status, "message": session.message}

    @safe
    def list_jvms(self) -> dict:
        from tornado_perf_core.attach import list_jvms
        return {"jvms": [p.to_dict() for p in list_jvms(self._environment())]}

    @safe
    def jvm_command(self, pid: int) -> dict:
        from tornado_perf_core.attach import jvm_command
        return jvm_command(self._environment(), int(pid))

    @safe
    def start_attach(self, pid: int, main: str, tools: list[str], duration_s: float) -> dict:
        from tornado_perf_core.attach import run_attach
        session = run_attach(self._runner, self._environment(), int(pid), main, tools, float(duration_s))
        return {"session": session.id, "kind": session.kind}

    # -- goals, commands, GPU servers -------------------------------------------------------------

    @safe
    def get_goals(self) -> dict:
        from tornado_perf_core.goals import GOALS, availability
        env = self._environment()
        return {"goals": [{**g.to_dict(), **availability(g.id, env)} for g in GOALS]}

    @safe
    def goal_tools(self, goal_id: str, kind: str, target_keys: list[str] | None = None) -> dict:
        from tornado_perf_core.goals import goal_tools
        env = self._environment()
        targets = [t for t in (env.target(k) for k in target_keys or []) if t is not None]
        return {"tools": goal_tools(goal_id, kind, env, targets)}

    @safe
    def profile_command(self, kind: str, payload: dict) -> dict:
        """The tornado-perf command for a New profile form: shown by "Copy as command" and used
        to start the same profile on a GPU server."""
        from tornado_perf_core.commands import app_args, code_args, command_line, jvm_args
        host = payload.get("host") or ""
        goal = payload.get("goal") or ""
        if kind == "code":
            cfg = dict(payload.get("cfg") or {})
            if host and cfg.get("project"):
                cfg["project"] = ""  # projects live on this machine: send the application itself
            args = code_args(payload.get("mode") or "run", cfg, payload.get("targets") or [], goal,
                             payload.get("tools"), payload.get("sweep"))
        elif kind == "app":
            args = app_args(payload.get("trace") or {}, goal, payload.get("sources"))
        elif kind == "jvm":
            args = jvm_args(int(payload["pid"]), goal, payload.get("tools"), float(payload.get("duration") or 30))
        else:
            raise ValueError(f"Unknown target kind {kind!r}")
        return {"args": args, "command": command_line(args, host)}

    @safe
    def start_remote(self, host: str, args: list[str]) -> dict:
        """Run ``tornado-perf ARGS`` on a GPU server in the background; the session is copied here."""
        from tornado_perf_core.remote import remote_session
        if host not in (self._settings.remote_hosts or []):
            raise ValueError(f"{host} is not one of the GPU servers in Settings.")
        job = f"job-{len(self._jobs) + 1}"
        self._jobs[job] = {"running": True, "session": "", "error": ""}

        def work():
            try:
                session, _ = remote_session(host, list(args), self._store, self._settings.remote_command or "tornado-perf")
                self._jobs[job].update(session=session.id)
            except Exception as exc:  # noqa: BLE001 - shown in the UI
                self._jobs[job].update(error=str(exc))
            finally:
                self._jobs[job]["running"] = False

        threading.Thread(target=work, daemon=True).start()
        return {"job": job}

    @safe
    def job_status(self, job: str) -> dict:
        if job not in self._jobs:
            raise ValueError("Unknown job")
        return dict(self._jobs[job])

    # -- apps (recipes) ---------------------------------------------------------------------------

    def _app_values_file(self) -> Path:
        return self._store.root.parent / "apps.json"

    def _app_values(self) -> dict:
        try:
            return json.loads(self._app_values_file().read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}

    @safe
    def list_apps(self) -> dict:
        from tornado_perf_core.apps import check, choices, load_recipes, resolve
        saved = self._app_values()
        sessions = [s for s in self._store.list() if s.project.startswith("app:") and not s.parent]
        out = []
        for recipe in load_recipes(self._store.root).values():
            values = resolve(recipe, saved.get(recipe.id))
            mine = [s for s in sessions if s.project == f"app:{recipe.id}"]
            out.append({**recipe.to_dict(values), "problems": check(recipe, values),
                        "choices": {st.id: choices(st) for st in recipe.settings if st.kind == "file"},
                        "recordings": len(mine), "last": mine[0].created if mine else ""})
        return {"apps": out}

    @safe
    def save_app_values(self, app_id: str, values: dict) -> dict:
        data = self._app_values()
        data[app_id] = {k: str(v) for k, v in values.items()}
        path = self._app_values_file()
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(data, indent=2), encoding="utf-8")
        return {"ok": True}

    @safe
    def record_app(self, app_id: str, depth: str, values: dict) -> dict:
        from tornado_perf_core.apps import load_recipes, trace_config
        from tornado_perf_core.trace import TraceConfig, start_trace
        recipes = load_recipes(self._store.root)
        if app_id not in recipes:
            raise ValueError(f"Unknown app {app_id!r}")
        self.save_app_values(app_id, values)
        env = self._environment()
        cfg = trace_config(recipes[app_id], depth, values, env)
        session = start_trace(self._runner, env, TraceConfig.from_dict(cfg))
        return {"session": session.id, "kind": session.kind}

    @safe
    def app_view(self, session_id: str, theme: str = "light") -> dict:
        """The inside of an app recording: its metrics, phases, task graphs and per-step chart."""
        session = self._store.get(session_id)
        app = session.summaries.get("app") or {}
        steps = (app.get("steps") or {}).get("steps") or []
        figures = {}
        if steps:
            unit = (app.get("steps") or {}).get("unit", "step")
            fig = go.Figure()
            x = [s["index"] for s in steps]
            other = [max(0.0, s["time_ns"] - s["kernel_ns"] - s["copy_in_ns"] - s["copy_out_ns"] - s["dispatch_ns"])
                     for s in steps]
            for key, label in (("kernel_ns", "Kernels"), ("copy_in_ns", "Copy-in"), ("copy_out_ns", "Copy-out"),
                               ("dispatch_ns", "Dispatch")):
                fig.add_bar(x=x, y=[s[key] / 1e6 for s in steps], name=label,
                            hovertemplate=f"{unit} %{{x}}: %{{y:.3f}} ms<extra>{label}</extra>")
            fig.add_bar(x=x, y=[o / 1e6 for o in other], name="Other TornadoVM",
                        hovertemplate=f"{unit} %{{x}}: %{{y:.3f}} ms<extra>Other</extra>")
            # phase sections: a dotted line where a phase starts, its name centred above it
            phases = [s["phase"] for s in steps]
            starts = [i for i, p in enumerate(phases) if i == 0 or p != phases[i - 1]] + [len(phases)]
            for a, b in zip(starts, starts[1:]):
                if a:
                    fig.add_vline(x=a - 0.5, line_dash="dot", line_width=1)
                fig.add_annotation(x=(a + b - 1) / 2, y=1.04, yref="paper", text=phases[a], showarrow=False,
                                   font=dict(size=12))
            times = sorted(s["time_ns"] for s in steps)
            log = times[-1] > 10 * (times[len(times) // 2] or 1)  # e.g. the first token compiles
            fig.update_layout(barmode="stack", title=f"Device time per {unit} (ms)" + (", log scale" if log else ""),
                              xaxis_title=unit, yaxis_title="ms", yaxis_type="log" if log else "linear",
                              margin=dict(t=70))
            figures["steps"] = _fig(fig, theme)
        return {"app": app, "session": {"id": session.id, "name": session.name, "status": session.status,
                                        "target": session.target, "message": session.message,
                                        "has_bytecodes": any(a["kind"] == "bytecodes" for a in session.artifacts),
                                        "has_profile": any(a["kind"] == "profile" for a in session.artifacts)},
                "figures": figures}

    # -- baselines -------------------------------------------------------------------------------

    @safe
    def set_baseline(self, session_id: str) -> dict:
        from tornado_perf_core.baselines import set_baseline
        set_baseline(self._store, session_id)
        return {"ok": True}

    @safe
    def clear_baseline(self, session_id: str) -> dict:
        from tornado_perf_core.baselines import clear_baseline
        clear_baseline(self._store, session_id)
        return {"ok": True}

    @safe
    def remote_list(self, host: str) -> dict:
        from tornado_perf_core.remote import list_remote
        return {"host": host, "sessions": list_remote(host, self._settings.remote_command or "tornado-perf")}

    @safe
    def remote_fetch(self, host: str, session_id: str) -> dict:
        from tornado_perf_core.remote import fetch_by_id
        session = fetch_by_id(host, session_id, self._store, self._settings.remote_command or "tornado-perf")
        return {"session": session.id}

    @safe
    def save_report(self, session_id: str, dest: str) -> dict:
        from tornado_perf_core.report import render_session
        Path(dest).write_text(render_session(self._store, session_id), encoding="utf-8")
        return {"path": dest}

    @safe
    def run_status(self, session_id: str) -> dict:
        session = self._store.get(session_id)
        handle = self._runner.handles.get(session_id)
        log = list(handle.log[-200:]) if handle else []
        if handle and handle.child:
            log = list(handle.child.log[-200:])
        children = [self._store.get(c).to_dict() for c in session.children]
        if handle is None and session.project:
            self._learn(session)
        return {"session": session.to_dict(), "running": handle is not None, "log": [strip_ansi(x) for x in log],
                "children": children}

    def _learn(self, session) -> None:
        try:
            project = self._projects.get(session.project)
        except (FileNotFoundError, ValueError):  # traces group by name, not by a saved project
            return
        for s in [session, *[self._store.get(c) for c in session.children]]:
            project = self._projects.learn_tasks(project, s)

    @safe
    def cancel_run(self, session_id: str) -> dict:
        self._runner.cancel(session_id)
        return {"ok": True}

    @safe
    def rerun(self, session_id: str, overrides: dict | None = None, trust: bool = False) -> dict:
        """Re-run a session. One recorded elsewhere returns ``confirm`` (its command) unless
        ``trust`` is set: the page shows the command and asks first."""
        from tornado_perf_core.runner import UntrustedRerun
        try:
            session = self._runner.rerun(self._environment(), session_id, overrides or {}, trusted=bool(trust))
        except UntrustedRerun as exc:
            return {"confirm": exc.preview}
        return {"session": session.id, "kind": session.kind}

    # -- projects --------------------------------------------------------------------------------

    @safe
    def list_projects(self) -> dict:
        return {"projects": [p.to_dict() for p in self._projects.list()]}

    @safe
    def get_project(self, project_id: str) -> dict:
        project = self._projects.get(project_id)
        history = self._projects.history(project_id, self._store)
        return {"project": project.to_dict(),
                "history": [{"id": s.id, "name": s.name, "kind": s.kind, "status": s.status, "created": s.created,
                             "target": s.target.get("label", ""), "wall_time_s": s.wall_time_s,
                             "wall_time_cv": s.wall_time_cv} for s in history]}

    @safe
    def create_project(self, path: str, name: str = "") -> dict:
        project = detect(path)
        if name:
            project.name = name
        return {"project": self._projects.save(project).to_dict()}

    @safe
    def save_project(self, data: dict) -> dict:
        project = Project.from_dict(data)
        return {"project": self._projects.save(project).to_dict()}

    @safe
    def delete_project(self, project_id: str) -> dict:
        self._projects.delete(project_id)
        return {"ok": True}

    @safe
    def examples(self) -> dict:
        from importlib import resources
        folder = resources.files(__package__).joinpath("examples")
        return {"profile": str(folder / "sample-profile.json"), "bytecodes": str(folder / "sample-bytecodes.log"),
                "matmul": str(folder / "MatMul.java")}

    @safe
    def create_example_project(self) -> dict:
        """Copy MatMul.java to the user's data folder, try to compile it, and create a project for it."""
        import shutil
        from importlib import resources
        env = self._environment()
        dest = self._settings.projects_path.parent / "examples" / "matmul"
        (dest / "classes").mkdir(parents=True, exist_ok=True)
        src = dest / "MatMul.java"
        src.write_bytes(resources.files(__package__).joinpath("examples/MatMul.java").read_bytes())
        notes = []
        api_jars = []
        if env.tornado.sdk:
            api_jars = sorted(Path(env.tornado.sdk).rglob("tornado-api*.jar"))
        javac = shutil.which("javac", path=str(Path(env.jdk.home) / "bin")) if env.jdk.home else shutil.which("javac")
        compile_cmd = ["javac", "-cp", str(api_jars[0]) if api_jars else "<TornadoVM>/tornado-api.jar",
                       "-d", str(dest / "classes"), str(src)]
        if javac and api_jars:
            from tornado_perf_core.env.command import run
            res = run([javac, *compile_cmd[1:]], timeout=180)
            notes.append("Compiled MatMul.java." if res.ok else "Compilation failed: " + res.output[-400:])
        else:
            notes.append("Compile it before running: " + " ".join(compile_cmd))
        cfg = RunConfig(name="MatMul example", classpath=str(dest / "classes"), main_class="MatMul",
                        app_args=["1024", "20"], device_tasks=["s0.t0"], baseline_args=["--sequential"],
                        repetitions=3, warmup_runs=1, working_dir=str(dest))
        from dataclasses import asdict
        project = Project(id="", name="MatMul example", source="manual", folder=str(dest), config=asdict(cfg),
                          main_classes=["MatMul"], known_tasks=["s0.t0"], notes=notes)
        return {"project": self._projects.save(project).to_dict()}

    # -- advice and before/after ---------------------------------------------------------------

    @safe
    def advise(self, session_id: str) -> dict:
        return advise_session(self._store, session_id)

    @safe
    def get_diff(self, session_id: str, before_id: str = "") -> dict:
        from tornado_perf_core.baselines import reference_for
        after = self._store.get(session_id)
        if before_id:
            before, against = self._store.get(before_id), "chosen"
        else:
            before, against = reference_for(self._store, after)
        if before is None:
            return {"diff": None}
        return {"diff": diff(before, after), "against": against,
                "before": {"id": before.id, "created": before.created, "name": before.name}}

    # -- sessions --------------------------------------------------------------------------------

    @safe
    def list_sessions(self) -> dict:
        from tornado_perf_core.baselines import is_baseline
        return {"sessions": [{"id": s.id, "name": s.name, "kind": s.kind, "status": s.status, "created": s.created,
                              "target": s.target.get("label", ""), "tools": s.tools, "parent": s.parent,
                              "project": s.project, "is_baseline": is_baseline(self._store, s),
                              "wall_time_s": s.wall_time_s} for s in self._store.list()],
                "folder": str(self._store.root)}

    @safe
    def get_session(self, session_id: str, theme: str = "light") -> dict:
        session = self._store.get(session_id)
        data = {"session": session.to_dict(), "folder": str(self._store.path(session_id)),
                "correlation": correlate(session), "figures": {}, "log_tail": []}
        out = self._store.path(session_id) / "pass-1" / "stdout.log"
        if out.is_file():
            with open(out, "rb") as fh:
                fh.seek(max(0, out.stat().st_size - 20_000))
                data["log_tail"] = strip_ansi(fh.read().decode("utf-8", errors="replace")).splitlines()[-60:]
        flame = next((a for a in session.artifacts if a["tool"] == "async-profiler" and a["kind"] == "flamegraph"),
                     None)
        if flame:
            data["figures"]["flame"] = _fig(_icicle((self._store.path(session_id) / flame["path"]).read_text(
                errors="replace")), theme)
        return data

    def _running(self) -> set[str]:
        return {sid for sid, h in self._runner.handles.items()
                if getattr(h, "thread", None) is None or h.thread.is_alive()}

    @safe
    def delete_session(self, session_id: str) -> dict:
        return self.delete_sessions([session_id])

    @safe
    def cleanup_plan(self, ids: list | None = None, failed: bool = False, older_than_days=None) -> dict:
        """What deleting would remove (and what a rule keeps, with the reason); deletes nothing."""
        from tornado_perf_core.cleanup import human_bytes, plan
        days = float(older_than_days) if older_than_days not in (None, "") else None
        result = plan(self._store, list(ids or []), failed=bool(failed), older_than_days=days,
                      running=self._running()).to_dict()
        result["size"] = human_bytes(result["bytes"])
        return result

    @safe
    def delete_sessions(self, ids: list) -> dict:
        """Delete these sessions (a comparison or sweep with its runs); clears their baselines."""
        from tornado_perf_core.cleanup import apply, human_bytes, plan
        if not ids:
            raise ValueError("Nothing selected.")
        todo = plan(self._store, list(ids), running=self._running())
        done = apply(self._store, todo)
        return {"ok": True, **done, "size": human_bytes(done["bytes"])}

    @safe
    def export_session(self, session_id: str, dest: str) -> dict:
        from tornado_perf_core.launch import _jdk_tool
        notes: list[str] = []
        path = self._store.export_zip(session_id, Path(dest), jfr_tool=_jdk_tool(self._environment(), "jfr"),
                                      notes=notes)
        return {"path": str(path), "notes": notes}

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
        for (key, name), color in zip((("kernel_time_ns", "Kernel"), ("copy_in_time_ns", "Copy-In"),
                                       ("copy_out_time_ns", "Copy-Out"), ("dispatch_time_ns", "Dispatch"),
                                       ("compile_time_ns", "Compilation"), ("other_time_ns", "Other TornadoVM")),
                                      CHART_COLORWAY):
            fig.add_bar(name=name, x=labels, y=[convert_time(r[key] or 0, "ms") for r in rows], marker_color=color)
        fig.update_layout(barmode="stack", title="TornadoVM time (ms)", yaxis_title="ms")
        wall = go.Figure(go.Bar(x=labels, y=[r["wall_time_s"] or 0 for r in rows], marker_color=CHART_COLORWAY[0],
                                text=[f"{r['speedup']:.2f}x" if r["speedup"] else "" for r in rows],
                                textposition="outside"))
        wall.update_layout(title="Wall time (s), label = speedup vs. Java", yaxis_title="s")
        result["figures"] = {"breakdown": _fig(fig, theme), "wall": _fig(wall, theme)}
        if len(session_ids) == 1:
            result["advice"] = advise_session(self._store, session_ids[0])
            result["hints"] = drop_covered(result["hints"], result["advice"])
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
            text = Path(path).read_text(encoding="utf-8", errors="replace")
            viz = load_log(text)
            if not viz.task_graphs:
                sample = [ln for ln in strip_ansi(text).splitlines() if "bc:" in ln or "bytecode" in ln.lower()][:3]
                raise ValueError(f"No TornadoVM bytecode sections were found in {Path(path).name}. "
                                 + ("Lines that look like bytecodes: " + " | ".join(sample) if sample
                                    else "The file has no bytecode lines (bc: ...)."))
            self._viz[path] = viz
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
