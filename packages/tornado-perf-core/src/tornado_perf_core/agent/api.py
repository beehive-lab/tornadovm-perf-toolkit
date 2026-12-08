# SPDX-License-Identifier: Apache-2.0
"""The agent API: the operations an AI agent uses to profile, read findings and verify changes.

One object, :class:`AgentApi`, with one entry point, :meth:`AgentApi.call` (tool name + JSON
arguments -> JSON result). The MCP server (:mod:`.mcp`) and ``tornado-perf agent call`` are thin
transports over it, and the tool definitions live in ``tools.json`` so that another edition (Java)
can serve the same tools.

What differs from the ``--json`` documents of the command line:

* **Asynchronous.** ``start_profile`` and ``rerun`` return a session id at once (or the result, if
  it is ready within ``wait_s``); ``job_status`` waits, reports progress, and returns the result.
* **Compact.** Results carry the decisions an agent makes next: the time breakdown, the top
  findings in one line each, before/after, and ``next_actions`` (ready-made calls of these tools).
  Full details are one call away (``findings`` with ``finding``, ``read_output``).
* **Errors to act on.** :class:`.errors.AgentError`: a code, the valid values, and a fix.
* **Bounded.** :class:`.policy.Policy` limits what is executed, for how long and how often.
"""
from __future__ import annotations

import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
from dataclasses import asdict
from importlib import resources
from pathlib import Path
from typing import Callable

from ..advisor import SEVERITY_ORDER, advise_session
from ..baselines import baseline_for, clear_baseline, is_baseline, reference_for, set_baseline
from ..commands import code_args, command_line
from ..comparison import _row, compare, diff, drop_covered
from ..discovery import discover
from ..goals import GOALS, availability, get_goal, goal_tools, goals_for
from ..projects import ProjectStore
from ..runner import Runner, plan_passes
from ..sessions import CANCELLED, COMPLETED, FAILED, PENDING, RUNNING, RunConfig, Session, SessionStore
from ..settings import Settings
from ..sweeps import SweepSpec, parse_values, sweep_result
from .errors import AgentError
from .policy import Policy

AGENT_API_VERSION = 1
DEFAULT_WAIT_S = 20.0
DEFAULT_REPEAT = 3  # measured launches of an agent's run or comparison, unless it says otherwise
OWNER_FILE = "agent-owner.json"  # in the session folder: which agent process runs it
CODE_MODES = ("classpath", "jar", "file", "module")  # what the agent API launches (no shell commands)
Progress = Callable[[float, float | None, str], None]


def tool_definitions() -> list[dict]:
    return json.loads(resources.files(__package__).joinpath("tools.json").read_text(encoding="utf-8"))["tools"]


def _ms(ns) -> float | None:
    return round(ns / 1e6, 3) if ns else None


def _r(x, digits=4):
    return round(x, digits) if isinstance(x, float) else x


class AgentApi:
    def __init__(self, settings: Settings | None = None, policy: Policy | None = None, wait_forever: bool = False):
        self.settings = settings or Settings.load()
        self.policy = policy or Policy()
        self.sessions = SessionStore(self.settings.sessions_path)
        self.projects = ProjectStore(self.settings.projects_path)
        self.runner = Runner(self.sessions)
        self.wait_forever = wait_forever  # one-shot command line: the process ends with the call
        self.jobs: dict[str, dict] = {}  # session id -> {"total", "started", "rerun_of"}
        self.remote_jobs: dict = {}  # job id -> RemoteJob
        self._env = None
        self._lock = threading.Lock()
        self._defs = {d["name"]: d for d in tool_definitions()}

    # --- entry point ------------------------------------------------------------------------------

    def call(self, name: str, arguments: dict | None = None, progress: Progress | None = None,
             cancelled: threading.Event | None = None) -> dict:
        """Run one tool. Raises :class:`AgentError`; any other exception becomes ``internal``."""
        if name not in self._defs:
            raise AgentError("unknown-tool", f"No tool {name!r}.", valid=sorted(self._defs))
        args = dict(arguments or {})
        _validate(args, self._defs[name]["inputSchema"], name)
        handler = getattr(self, "t_" + name)
        try:
            result = handler(args, progress=progress, cancelled=cancelled)
        except AgentError:
            raise
        except (ValueError, FileNotFoundError) as exc:  # the toolkit's own errors are worded for people
            raise AgentError("cannot-run" if name in ("start_profile", "rerun") else "invalid-argument",
                             str(exc)) from exc
        return {"agent_api": AGENT_API_VERSION, **result}

    def shutdown(self, timeout: float = 10.0) -> None:
        """Stop every running profile (and its program); called when the client goes away."""
        for job in self.remote_jobs.values():
            if job.running:
                job.cancel()
        handles = list(self.runner.handles.values())
        for h in handles:
            h.cancel()
        deadline = time.time() + timeout  # the runner drops a handle once its session is saved
        while time.time() < deadline and any(h.session_id in self.runner.handles for h in handles):
            time.sleep(0.05)

    @property
    def env(self):
        if self._env is None:
            self._env = discover(self.settings)
        return self._env

    # --- tools: the machine ------------------------------------------------------------------------

    def t_environment(self, a, **_):
        if a.get("host"):
            from ..remote import run_remote
            data = self._remote_call(a["host"], ["system"], run_remote)
            env = data.get("environment", {})
            return {"host": a["host"],
                    "tornado": {k: env.get("tornado", {}).get(k) for k in ("found", "version", "errors")},
                    "targets": [{"key": t.get("key"), "label": t.get("label"), "type": t.get("device_type"),
                                 "backend": t.get("backend")} for t in env.get("targets", [])],
                    "tools": {"installed": sorted(k for k, v in env.get("tools", {}).items() if v.get("installed")),
                              "missing": sorted(k for k, v in env.get("tools", {}).items() if not v.get("installed"))}}
        if a.get("refresh"):
            self._env = None
        env = self.env
        tools = sorted(env.tools.values(), key=lambda t: t.id)
        return {
            "tornado": {"found": env.tornado.found, "version": env.tornado.version, "errors": env.tornado.errors},
            "jdk": {"found": env.jdk.found, "version": f"{env.jdk.vendor} {env.jdk.version}".strip()},
            "os": f"{env.hardware.os} {env.hardware.arch}",
            "targets": [{"key": t.key, "label": t.label, "type": t.device_type, "backend": t.backend,
                         **({"default": True} if t.is_default else {})} for t in env.targets],
            "tools": {"installed": [t.id for t in tools if t.installed],
                      "missing": [t.id for t in tools if not t.installed]},
            "limits": self.policy.describe(),
        }

    def t_goals(self, a, **_):
        kind = a.get("kind", "code")
        out = []
        for g in goals_for(kind):
            avail = availability(g.id, self.env)
            item = {"id": g.id, "question": g.question, "kind": g.mode, "available": avail["available"]}
            if avail["note"]:
                item["note"] = avail["note"]
            if g.id != "custom":
                item["records"] = goal_tools(g.id, kind, self.env, self.env.targets) if kind == "code" else list(
                    getattr(g, kind))
            out.append(item)
        return {"goals": out, "hint": "start_profile with goal=<id> and kind=<kind>."}

    def t_projects(self, a, **_):
        if a.get("host"):
            from ..remote import run_remote
            rows = self._remote_call(a["host"], ["project", "list"], run_remote).get("projects", [])
        else:
            rows = [p.to_dict() for p in self.projects.list()]
        out = []
        for p in rows:
            cfg = p.get("config") or {}
            out.append({"id": p["id"], "name": p.get("name"), "source": p.get("source"), "folder": p.get("folder"),
                        "main_class": cfg.get("main_class") or "", "jar": cfg.get("jar") or "",
                        "args": cfg.get("app_args") or [], "known_tasks": p.get("known_tasks") or [],
                        "buildable": p.get("source") in ("maven", "gradle")})
        return {"projects": out, "allowed": self.policy.allow_projects, **({"host": a["host"]} if a.get("host") else {})}

    def t_apps(self, a, **_):
        from ..apps import check, choices, load_recipes, resolve
        out = []
        for r in load_recipes(self.sessions.root).values():
            values = resolve(r)
            out.append({"id": r.id, "name": r.name, "description": r.description,
                        "depths": [{"id": d.id, "name": d.name, "description": d.description} for d in r.depths.values()],
                        "settings": [{"id": x.id, "label": x.label, "kind": x.kind, "value": values.get(x.id, ""),
                                      **({"choices": choices(x)[:20]} if x.kind == "file" else {})}
                                     for x in r.settings],
                        "problems": check(r, values)})
        return {"apps": out, "allowed": self.policy.allow_apps,
                "hint": "record_app with app=<id>; settings of kind folder/file take the values found here, "
                        "a listed choice, or a path in the folders this server may run programs from."}

    def t_record_app(self, a, progress=None, cancelled=None):
        from ..apps import choices, default_value, load_recipes, trace_config
        from ..trace import TraceConfig, start_trace
        if not self.policy.allow_apps:
            raise AgentError("policy-denied", "This server does not record apps.")
        recipes = load_recipes(self.sessions.root)
        if a["app"] not in recipes:
            raise AgentError("invalid-argument", f"No app {a['app']!r}.", valid=sorted(recipes))
        recipe = recipes[a["app"]]
        depth = a.get("depth", "overview")
        if depth not in recipe.depths:
            raise AgentError("invalid-argument", f"{recipe.name} has no depth {depth!r}.", valid=list(recipe.depths))
        kinds = {x.id: x for x in recipe.settings}
        values = {}
        for key, value in (a.get("settings") or {}).items():
            if key not in kinds:
                raise AgentError("invalid-argument", f"{recipe.name} has no setting {key!r}.", valid=sorted(kinds))
            setting, value = kinds[key], str(value)
            if setting.kind in ("file", "folder") and value not in (default_value(setting), *choices(setting)):
                # a folder can hold the app's launcher: only paths the person allowed
                self.policy.check_path(value)
            values[key] = value
        try:
            cfg = trace_config(recipe, depth, values, self.env, name=a.get("name") or "")
        except ValueError as exc:
            raise AgentError("cannot-run", str(exc), hint="See the apps tool for the settings and what was found.") \
                from exc
        cfg["timeout_s"] = min(float(cfg.get("timeout_s") or self.policy.max_run_seconds), self.policy.max_run_seconds)
        if a.get("dry_run"):
            return {"dry_run": True, "app": recipe.id, "depth": depth, "argv": cfg["argv"], "sources": cfg["sources"],
                    "settings": cfg["app_values"], "time_limit_s": cfg["timeout_s"]}
        with self._lock:
            self._check_busy(["", *(t.key for t in self.env.targets)])
            session = start_trace(self.runner, self.env, TraceConfig.from_dict(cfg))
            self.jobs[session.id] = {"total": 1, "started": time.time()}
            self._write_owner(session.id)
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def t_jvms(self, a, **_):
        from ..attach import list_jvms
        try:
            procs = list_jvms(self.env)
        except ValueError as exc:
            raise AgentError("cannot-run", str(exc)) from exc
        own = os.getpid()
        return {"jvms": [p.to_dict() for p in procs if p.pid != own], "allowed": self.policy.allow_attach,
                "hint": "attach with pid=<pid> records it with JFR for duration_s seconds."}

    def t_attach(self, a, progress=None, cancelled=None):
        from ..attach import list_jvms, run_attach
        if not self.policy.allow_attach:
            raise AgentError("policy-denied", "This server does not attach to running JVMs.")
        try:
            procs = {p.pid: p for p in list_jvms(self.env) if p.pid != os.getpid()}
        except ValueError as exc:
            raise AgentError("cannot-run", str(exc)) from exc
        pid = a["pid"]
        if pid not in procs:
            raise AgentError("invalid-argument", f"No JVM with pid {pid} of this user (see the jvms tool).",
                             valid=[str(p) for p in sorted(procs)])
        goal = a.get("goal", "quick")
        tools = goal_tools(goal, "jvm", self.env)
        refused = [t for t in tools if t != "jfr"] if not self.policy.attach_agents else []
        tools = [t for t in tools if t not in refused]
        if not tools:
            raise AgentError("cannot-run", "JFR is not available here (it needs a JDK).")
        duration = min(float(a.get("duration_s", 30.0)), self.policy.max_run_seconds)
        with self._lock:
            self._check_busy(["", *(t.key for t in self.env.targets)])
            session = run_attach(self.runner, self.env, pid, procs[pid].main, tools, duration, name=a.get("name") or "")
            self.jobs[session.id] = {"total": 1, "started": time.time()}
            self._write_owner(session.id)
        result = self._wait_view(session.id, a.get("wait_s", max(DEFAULT_WAIT_S, duration + 10)), progress, cancelled)
        if refused:
            result["note"] = (result.get("note", "") + " " if result.get("note") else "") + (
                f"Not recorded: {', '.join(refused)} (it loads an agent into the JVM; the server allows it with "
                "attach_agents in its policy).")
        return result

    # --- tools: running ----------------------------------------------------------------------------

    def t_start_profile(self, a, progress=None, cancelled=None):
        if a.get("host"):
            return self._start_remote(a, progress, cancelled)
        env = self.env
        sources = [k for k in ("project", "app", "from_session") if a.get(k)]
        if len(sources) != 1:
            raise AgentError("app-missing", "Give exactly one of project, app or from_session.",
                             hint="See the projects tool, or an earlier session id from sessions.")
        default_targets: list[str] = []
        if a.get("project"):
            if not self.policy.allow_projects:
                raise AgentError("policy-denied", "This server does not run projects.")
            cfg = self._project(a["project"]).run_config()
        elif a.get("from_session"):
            old = self._session(a["from_session"])
            self._check_reusable(old)
            cfg = RunConfig.from_dict(old.config)
            default_targets = self._targets_of(old)
        else:
            self.policy.check_app(a["app"])
            cfg = _app_config(a["app"])
        if a.get("name"):
            cfg.name = a["name"]
        elif cfg.name in ("", "run", "cli"):
            cfg.name = "agent"
        if "args" in a:
            cfg.app_args = list(a["args"])
        if "baseline_args" in a:
            cfg.baseline_args = list(a["baseline_args"])
        if "tasks" in a:
            cfg.device_tasks = list(a["tasks"])
        if "jvm_options" in a:
            self.policy.check_jvm_options(a["jvm_options"])
            cfg.jvm_options = [*cfg.jvm_options, *a["jvm_options"]]
        if "repeat" in a:
            cfg.repetitions = a["repeat"]
        if "max_repeat" in a:
            cfg.max_repetitions = a["max_repeat"]
        if "warmup" in a:
            cfg.warmup_runs = a["warmup"]
        if "tool_options" in a:
            cfg.tool_options = _tool_options({**(cfg.tool_options or {}), **a["tool_options"]})
        cfg.timeout_s = min(cfg.timeout_s or self.policy.max_run_seconds, self.policy.max_run_seconds)
        cfg.env = {}  # nothing injected into the program's environment through the agent API

        keys = a.get("targets") or default_targets
        if not keys:
            raise AgentError("invalid-argument", "Give targets (device keys).", valid=[t.key for t in env.targets])
        targets = [self._target(k) for k in keys]
        goal = a.get("goal")
        kind = a.get("kind") or (get_goal(goal).mode if goal and goal in _goal_ids() else
                                 ("run" if len(targets) == 1 else "compare"))
        if kind == "run" and len(targets) != 1:
            raise AgentError("invalid-argument", "kind run takes one target.", hint="Use kind compare for several.",
                             fix={"tool": "start_profile", "arguments": {**_public(a), "kind": "compare"}})
        if "repeat" not in a and kind != "sweep":
            cfg.repetitions = max(int(cfg.repetitions or 1), DEFAULT_REPEAT)  # enough to test before/after
        tools = self._tools(a, kind, targets)
        spec = None
        if kind == "sweep":
            spec = self._sweep_spec(a, cfg, targets)
        launches = self._launches(cfg, tools, len(targets), len(spec.values) if spec else 1)
        self.policy.check_launches(launches)
        sweep_dict = None
        if spec:
            sweep_dict = {"parameter": spec.parameter, "values": ",".join(spec.values), "where": spec.where,
                          "template": spec.template}
        command = command_line(code_args(kind, {**asdict(cfg), "project": ""}, keys, goal or "", tools, sweep_dict))
        built = None
        if a.get("build") and not a.get("dry_run"):
            built = self._build(cfg.project, progress, cancelled)
        if a.get("dry_run"):
            return {"dry_run": True, "kind": kind, "targets": keys, "tools": tools, "launches": launches,
                    "time_limit_per_launch_s": cfg.timeout_s, "equivalent_command": command,
                    "program": _program(cfg)}
        with self._lock:
            self._check_busy(list(keys))
            if kind == "run":
                session = self.runner.start(env, cfg, targets[0], tools)
            elif kind == "compare":
                session = self.runner.start_comparison(env, cfg, targets, tools)
            else:
                session = self.runner.start_sweep(env, cfg, targets, tools, spec)
            self.jobs[session.id] = {"total": launches if kind == "run" else len(targets) * (len(spec.values) if spec else 1),
                                     "started": time.time(), "command": command}
            self._write_owner(session.id)
            if built:
                self.jobs[session.id]["build"] = built
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def t_rerun(self, a, progress=None, cancelled=None):
        old = self._session(a["session"])
        if old.origin.startswith("remote:"):
            host = old.origin.split(":", 1)[1]
            return self._start_remote({"host": host, "from_session": old.id, "wait_s": a.get("wait_s"),
                                       **({"repeat": a["changes"]["repeat"]} if "repeat" in (a.get("changes") or {})
                                          else {})}, progress, cancelled)
        self._check_reusable(old, rerun=True)
        changes = a.get("changes") or {}
        if old.kind == "trace":
            return self._rerun_trace(old, a, progress, cancelled)
        overrides = {}
        mapping = {"args": "app_args", "jvm_options": "jvm_options", "tasks": "device_tasks", "repeat": "repetitions",
                   "max_repeat": "max_repetitions", "warmup": "warmup_runs"}
        for key, field_name in mapping.items():
            if key in changes:
                overrides[field_name] = changes[key]
        if "jvm_options" in overrides:
            self.policy.check_jvm_options(overrides["jvm_options"])
        if "tool_options" in changes:
            overrides["tool_options"] = _tool_options({**(old.config.get("tool_options") or {}), **changes["tool_options"]})
        overrides["timeout_s"] = min(float(old.config.get("timeout_s") or self.policy.max_run_seconds),
                                     self.policy.max_run_seconds)
        overrides["env"] = {}
        cfg = RunConfig.from_dict({**old.config, **overrides})
        targets = self._targets_of(old)
        values = len((old.config.get("sweep") or {}).get("values") or []) or 1
        self.policy.check_launches(self._launches(cfg, old.tools, len(targets), values))
        compare_with = self._session(a["compare_with"]).id if a.get("compare_with") else None
        built = self._build(old.project, progress, cancelled) if a.get("build") else None
        with self._lock:
            self._check_busy(list(targets))
            session = self.runner.rerun(self.env, old.id, overrides)
            total = (self._launches(cfg, old.tools, 1, 1) if session.kind == "run" else len(targets) * values)
            self.jobs[session.id] = {"total": total, "started": time.time(), "rerun_of": old.id}
            if compare_with:
                self.jobs[session.id]["compare_with"] = compare_with
            if built:
                self.jobs[session.id]["build"] = built
            self._write_owner(session.id)
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def _rerun_trace(self, old: Session, a: dict, progress, cancelled) -> dict:
        if a.get("changes") or a.get("build"):
            raise AgentError("invalid-argument", "An app recording is re-run as it was; record_app takes other settings.")
        with self._lock:
            self._check_busy(["", *(t.key for t in self.env.targets)])
            timeout = min(float(old.config.get("timeout_s") or self.policy.max_run_seconds), self.policy.max_run_seconds)
            session = self.runner.rerun(self.env, old.id, {"timeout_s": timeout})
            self.jobs[session.id] = {"total": 1, "started": time.time(), "rerun_of": old.id}
            self._write_owner(session.id)
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def t_job_status(self, a, progress=None, cancelled=None):
        if a["session"] in self.remote_jobs:
            return self._remote_view(a["session"], a.get("wait_s"), progress, cancelled)
        self._session(a["session"])
        return self._wait_view(a["session"], a.get("wait_s"), progress, cancelled, a.get("log_lines", 5))

    def t_cancel(self, a, **_):
        job = self.remote_jobs.get(a["session"])
        if job:
            job.cancel()
            return {"session": job.id, "status": "cancelled", "host": job.host,
                    "note": "The local ssh was stopped; the run on the host ends within its time limit."}
        session = self._session(a["session"])
        if session.id not in self.runner.handles:
            where = self._liveness(session)
            if where == "elsewhere":
                owner = self._owner(session.id)
                raise AgentError("not-finished", f"{session.id} is running in another process"
                                 + (f" (pid {owner['pid']})" if owner else "") + "; it can only be stopped there.",
                                 hint="The desktop app, the command line or another agent server started it.",
                                 fix={"tool": "job_status", "arguments": {"session": session.id, "wait_s": 30}})
            return {"session": session.id, "status": "interrupted" if where == "dead" else session.status,
                    "note": "Not running."}
        self.runner.cancel(session.id)
        handle = self.runner.handles.get(session.id)
        if handle and handle.thread:
            handle.thread.join(15)
        return {"session": session.id, "status": self.sessions.get(session.id).status}

    # --- tools: results ----------------------------------------------------------------------------

    def t_findings(self, a, **_):
        session = self._session(a["session"])
        self._require_finished(session)
        advice = advise_session(self.sessions, session.id)
        if a.get("finding"):
            for run in advice["runs"]:
                for f in run["findings"]:
                    if f["id"] == a["finding"]:
                        from .hints import code_hints
                        return {"session": session.id, "target": run["target"], "run": run["session"],
                                "finding": f, "code": code_hints(f, self._source_roots(session, a.get("sources")))}
            raise AgentError("unknown-finding", f"No finding {a['finding']!r} in {session.id}.",
                             valid=sorted({f["id"] for r in advice["runs"] for f in r["findings"]}))
        brief, more = _brief_findings(advice, a.get("min_severity", "low"), a.get("limit", 5))
        return {"session": session.id, "findings": brief, "more": more,
                "next_actions": self._next_actions(session, advice)}

    def t_diff(self, a, **_):
        after = self._session(a["after"])
        if a.get("before"):
            before, against = self._session(a["before"]), "given"
        else:
            before, against = self._reference(after)
            if before is None:
                raise AgentError("invalid-argument", "No baseline or previous run to compare with.",
                                 hint="Give before, or pin one with the baseline tool.")
        for s in (before, after):
            if s.kind not in ("run", "trace", "attach", "import"):
                raise AgentError("invalid-argument", f"{s.id} is a {s.kind}; diff compares single runs.",
                                 valid=s.children)
        return {"diff": _compact_diff(diff(before, after), before, after, against)}

    def t_sessions(self, a, **_):
        rows = []
        for s in self.sessions.list():
            if s.parent or (a.get("project") and s.project != a["project"]) or (a.get("kind") and s.kind != a["kind"]):
                continue
            rows.append({"session": s.id, "kind": s.kind, "status": s.status, "created": s.created,
                         "target": s.target.get("key") or "", "wall_time_s": _r(s.wall_time_s),
                         "project": s.project or None})
        limit = a.get("limit", 10)
        return {"sessions": rows[:limit], "more": max(0, len(rows) - limit)}

    def t_baseline(self, a, **_):
        session = self._session(a["session"])
        action = a.get("action", "show")
        if action == "set":
            self._require_finished(session)
            set_baseline(self.sessions, session.id)
            return {"baseline": session.id}
        if action == "clear":
            clear_baseline(self.sessions, session.id)
            return {"baseline": None}
        base = baseline_for(self.sessions, session)
        return {"baseline": session.id if is_baseline(self.sessions, session) else (base.id if base else None)}

    def t_read_output(self, a, **_):
        session = self._session(a["session"])
        if session.children:
            raise AgentError("invalid-argument", f"{session.id} is a {session.kind}; read the output of one of its runs.",
                             valid=session.children)
        index = a.get("pass", 1)
        if index > max(1, len(session.passes)):
            raise AgentError("invalid-argument", f"{session.id} has {len(session.passes)} pass(es).",
                             valid=list(range(1, len(session.passes) + 1)))
        log = self.sessions.path(session.id) / f"pass-{index}" / "stdout.log"
        try:
            lines = log.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            lines = []
        if a.get("grep"):
            try:
                pattern = re.compile(a["grep"])
            except re.error as exc:
                raise AgentError("invalid-argument", f"grep is not a valid regular expression: {exc}") from exc
            lines = [x for x in lines if pattern.search(x)]
        tail = a.get("tail", 40)
        return {"session": session.id, "pass": index, "lines": [x[:400] for x in lines[-tail:]],
                "omitted": max(0, len(lines) - tail)}

    # --- waiting, progress and results -----------------------------------------------------------

    def _wait_view(self, sid: str, wait_s, progress, cancelled, log_lines: int = 5) -> dict:
        wait = DEFAULT_WAIT_S if wait_s is None else float(wait_s)
        wait = min(wait, self.policy.max_wait_s)
        deadline = time.time() + wait
        while True:
            here = sid in self.runner.handles
            if not here and self._liveness(self.sessions.get(sid)) != "elsewhere":
                break
            if self.wait_forever and here:  # one-shot command line: its own run must end before it exits
                deadline = time.time() + 1
            if time.time() >= deadline or (cancelled and cancelled.is_set()):
                break
            if progress and here:
                p = self._progress(sid)
                progress(p["done"], p["total"], p["current"])
            time.sleep(0.2 if here else 0.5)
        return self._view(sid, log_lines)

    def _progress(self, sid: str) -> dict:
        job = self.jobs.get(sid, {})
        handle = self.runner.handles.get(sid)
        session = self.sessions.get(sid)
        if session.kind in ("comparison", "sweep"):
            done = len(session.children)
            child = handle.child if handle else None
            current = f"run {done + 1} of {job.get('total', '?')}"
            if child and child.log:
                current += ": " + _last_marker(child.log)
        else:
            log = handle.log if handle else []
            marks = [x for x in log if x.startswith("--- launch")]
            done = max(0, len(marks) - 1) if marks else 0
            current = _last_marker(log) or "starting"
        return {"done": done, "total": job.get("total"), "current": current,
                "elapsed_s": round(time.time() - job["started"], 1) if "started" in job else None}

    def _view(self, sid: str, log_lines: int = 5) -> dict:
        session = self.sessions.get(sid)
        running = sid in self.runner.handles
        if running:
            handle = self.runner.handles.get(sid)
            log = handle.log if handle else []
            if handle and handle.child:
                log = handle.child.log
            return {"session": sid, "kind": session.kind, "status": RUNNING, "progress": self._progress(sid),
                    "recent_output": [x[:300] for x in log[-log_lines:]] if log_lines else [],
                    "next_actions": [{"tool": "job_status", "arguments": {"session": sid, "wait_s": 30},
                                      "why": "Wait for the result."},
                                     {"tool": "cancel", "arguments": {"session": sid}, "why": "Stop it."}]}
        if session.status in (RUNNING, PENDING):
            if self._liveness(session) == "elsewhere":
                owner = self._owner(sid)
                return {"session": sid, "kind": session.kind, "status": RUNNING, "elsewhere": True,
                        "note": "Running in another process (" + (f"agent server, pid {owner['pid']}" if owner else
                                                                 "the desktop app or the command line")
                                + "); progress is not available here.",
                        "next_actions": [{"tool": "job_status", "arguments": {"session": sid, "wait_s": 30},
                                          "why": "Wait for the result."}]}
            return {"session": sid, "kind": session.kind, "status": "interrupted",
                    "note": "It was running in a process that has ended; its results are incomplete.",
                    "next_actions": [{"tool": "rerun", "arguments": {"session": sid}, "why": "Run it again."}]}
        return self._result(session)

    def _result(self, session: Session) -> dict:
        job = self.jobs.get(session.id, {})
        out: dict = {"session": session.id, "kind": session.kind, "status": session.status}
        if session.message:
            out["message"] = session.message[-1200:]
        if session.status == FAILED and session.kind == "run":
            out["output_tail"] = self.t_read_output({"session": session.id, "tail": 15})["lines"]
        if session.status == CANCELLED:
            out["note"] = "Cancelled; results may be partial."
        if session.kind == "comparison":
            children = [self.sessions.get(c) for c in session.children]
            comp = compare(children)
            out["comparison"] = {
                "rows": [{"target": c.target.get("key"), "label": r["label"], "status": r["status"],
                          "wall_time_s": _r(r["wall_time_s"]), "cv": _r(r["wall_time_cv"], 3),
                          "speedup": _r(r.get("speedup"), 3)} for c, r in zip(children, comp["rows"])],
                "baseline": comp.get("baseline"),
            }
            advice = advise_session(self.sessions, session.id)
            out["comparison"]["hints"] = [h["text"] for h in drop_covered(comp["hints"], advice)][:5]
        elif session.kind == "sweep":
            children = [self.sessions.get(c) for c in session.children]
            sw = sweep_result(session, children)
            out["sweep"] = {"parameter": sw["spec"]["parameter"], "values": sw["values"],
                            "targets": [t["key"] for t in sw["targets"]],
                            "rows": [{"value": r["value"], "times_s": {k: _r(v) for k, v in r["times"].items()},
                                      "fastest": min(((v, k) for k, v in r["times"].items() if v),
                                                     default=(None, None))[1],
                                      **_sweep_point(children, r["value"])} for r in sw["rows"]],
                            "crossover": sw["crossover"], "best_value": sw["best_value"], "summary": sw["summary"]}
            advice = advise_session(self.sessions, session.id)
        else:
            out.update(_run_summary(session))
            app = session.summaries.get("app") or {}
            if app:
                out["app"] = {
                    "metrics": [{"metric": r["metric"], "value": _r(r.get("value"), 3), "unit": r.get("unit")}
                                for r in (app.get("metrics") or {}).get("rows", [])][:10],
                    "phases": [{"phase": p["phase"], "steps": p["steps"], "median_ms": _ms(p.get("median_ns")),
                                "p90_ms": _ms(p.get("p90_ns")), "first_ms": _ms(p.get("first_ns"))}
                               for p in (app.get("steps") or {}).get("phases", [])]}
            advice = advise_session(self.sessions, session.id)
            before, against = (None, "")
            if job.get("compare_with"):
                before, against = self.sessions.get(job["compare_with"]), "given"
            elif job.get("rerun_of") and self.sessions.get(job["rerun_of"]).kind == session.kind:
                before, against = self.sessions.get(job["rerun_of"]), "rerun_of"
                ref, ref_kind = reference_for(self.sessions, session)
                if ref_kind == "baseline" and ref:
                    before, against = ref, "baseline"
            else:
                before, against = self._reference(session)
            if before is not None and session.status == COMPLETED:
                out["diff"] = _compact_diff(diff(before, session), before, session, against)
            out["is_baseline"] = is_baseline(self.sessions, session)
        brief, more = _brief_findings(advice, "low", 5)
        out["findings"] = brief
        if more:
            out["more_findings"] = more
        out["next_actions"] = self._next_actions(session, advice)
        more = _more_launches(out.get("diff"))
        if more:
            out["next_actions"] = [more, *out["next_actions"]][:5]
        if job.get("build"):
            out["build"] = job["build"]
        if job.get("command"):
            out["equivalent_command"] = job["command"]
        return out

    def _next_actions(self, session: Session, advice: dict) -> list[dict]:
        """Ready-made calls for what to try next: the findings' next goals and experiments, then the
        before/after check of a code change."""
        actions: list[dict] = []
        seen = set()
        keys = self._targets_of(session)
        all_keys = [t.key for t in self.env.targets]

        host = session.origin.split(":", 1)[1] if session.origin.startswith("remote:") else ""

        def add(tool, arguments, why, **extra):
            if host and tool == "start_profile":
                arguments = {**arguments, "host": host}
            key = (tool, json.dumps(arguments, sort_keys=True))
            if key not in seen and len(actions) < 5:
                seen.add(key)
                actions.append({"tool": tool, "arguments": arguments, "why": why, **extra})

        if session.status == FAILED:
            if session.kind == "run":
                add("read_output", {"session": session.id, "tail": 80}, "See why the program failed.")
            return actions
        if session.kind == "trace" and session.config.get("app") and session.status == COMPLETED:
            depths = {"breakdown": "detailed", "kernels": "detailed", "java": "java"}
            for run in advice["runs"]:
                for f in run["findings"]:
                    depth = depths.get((f.get("next") or {}).get("goal"))
                    if f["severity"] != "info" and depth and depth != session.config.get("app_depth"):
                        add("record_app", {"app": session.config["app"], "depth": depth,
                                           "settings": session.config.get("app_values") or {}},
                            f"{f['title']}: record at depth {depth}.")
            add("rerun", {"session": session.id}, "After a change to the app, record again: the result has a "
                                                  "before/after diff.")
            return actions
        if session.kind not in ("run", "comparison", "sweep") or session.status != COMPLETED:
            return actions
        has_size = any("{size}" in a for a in [*(session.config.get("app_args") or []),
                                                *(session.config.get("baseline_args") or [])])
        changes_code = False
        for run in advice["runs"]:
            run_keys = [self.sessions.get(run["session"]).target.get("key")] if session.kind == "comparison" else keys
            for f in run["findings"]:
                if f["severity"] == "info":
                    continue
                if f.get("tasks"):
                    changes_code = True
                why = f"{f['title']}: {f['next']['label']}" if f.get("next") else f["title"]
                nxt = (f.get("next") or {}).get("goal")
                try_kind = (f.get("try_it") or {}).get("kind")
                if try_kind == "repetitions":
                    add("rerun", {"session": session.id, "changes": {"repeat": 5}},
                        f"{f['title']}: measure again with 5 repetitions.")
                if nxt == "devices" or try_kind == "compare-devices":
                    add("start_profile", {"from_session": session.id, "goal": "devices", "kind": "compare",
                                          "targets": all_keys}, why if nxt == "devices" else
                        f"{f['title']}: compare all devices.")
                elif try_kind == "parameter-sweep" and session.kind == "run":
                    has_wg = any("{wg}" in x for x in session.config.get("app_args") or [])
                    add("start_profile", {"from_session": session.id, "kind": "sweep", "targets": keys,
                                          "sweep": {"param": "wg", "values": "32,64,128,256"}},
                        f"{f['title']}: sweep the work-group size.",
                        **({} if has_wg else {"needs": "args with a {wg} placeholder for the local work size the "
                                                        "program passes to WorkerGrid.setLocalWork (see the code "
                                                        "hints of this finding)"}))
                elif nxt == "size" or try_kind == "size-sweep":
                    args = {"from_session": session.id, "goal": "size", "kind": "sweep",
                            "targets": list(dict.fromkeys([*run_keys, "java"])),
                            "sweep": {"param": "size", "values": "256..16384x4"}}
                    extra = {} if has_size else {"needs": "args with a {size} placeholder where the program takes "
                                                          "its input size (set args)"}
                    add("start_profile", args, why, **extra)
                elif nxt and nxt in _goal_ids() and get_goal(nxt).mode == "run" and session.kind == "run":
                    add("start_profile", {"from_session": session.id, "goal": nxt, "kind": "run"}, why)
                elif nxt and session.kind == "comparison" and get_goal(nxt).mode == "run" and run_keys[0]:
                    add("start_profile", {"from_session": run["session"], "goal": nxt, "kind": "run"}, why)
        if changes_code and session.kind == "run":
            add("findings", {"session": session.id, "finding": _top_id(advice)},
                "Details and prompt_context of the top finding, for a code change.")
            if self._buildable(session.project):
                add("rerun", {"session": session.id, "build": True},
                    "After changing the code, build and run again: the result has a before/after diff.")
            else:
                add("rerun", {"session": session.id},
                    "After changing the code (and rebuilding), run again: the result has a before/after diff.")
        return actions

    # --- helpers ---------------------------------------------------------------------------------

    def _reference(self, session: Session) -> tuple[Session | None, str]:
        """The baseline or previous run; for a program without a project, the previous completed run
        of the same program on the same device."""
        ref, kind = reference_for(self.sessions, session)
        if ref is not None or session.project or session.kind != "run":
            return ref, kind
        same = ("name", "mode", "main_class", "jar", "java_file", "classpath")
        for s in self.sessions.list():  # newest first
            if (s.id != session.id and s.kind == "run" and s.status == COMPLETED and not s.project
                    and s.created <= session.created and s.target.get("key") == session.target.get("key")
                    and s.name == session.name and all(s.config.get(k) == session.config.get(k) for k in same)):
                return s, "previous"
        return None, ""

    def _check_host(self, host: str) -> None:
        if host not in self.policy.remote_hosts:
            raise AgentError("policy-denied", f"This server does not run on {host!r}.",
                             hint="A person can allow a host with --allow-host HOST (ssh destination).",
                             valid=self.policy.remote_hosts)

    def _remote_call(self, host: str, args: list[str], run_remote) -> dict:
        self._check_host(host)
        try:
            return run_remote(host, args, self.settings.remote_command or "tornado-perf", timeout=120)
        except (ValueError, OSError, subprocess.SubprocessError) as exc:
            raise AgentError("cannot-run", str(exc)) from exc

    def _start_remote(self, a: dict, progress, cancelled) -> dict:
        from .remote import RemoteJob
        host = a["host"]
        self._check_host(host)
        if a.get("app") or a.get("build") or a.get("jvm_options"):
            raise AgentError("policy-denied", "On a remote host the agent API runs projects registered there and "
                                              "sessions recorded there, without programs given by path, builds or "
                                              "JVM options.", hint=f"See projects with host={host!r}.")
        if a.get("project"):
            if a.get("args") is not None:
                raise AgentError("invalid-argument", "A project runs with its own arguments.")
            cfg = {"project": a["project"]}
            keys = a.get("targets") or []
        elif a.get("from_session"):
            old = self._session(a["from_session"])
            if old.origin != f"remote:{host}":
                raise AgentError("untrusted-session", f"{old.id} was not recorded on {host}.",
                                 hint="Re-run a session on the host it was recorded on.")
            cfg = {k: v for k, v in old.config.items() if k != "sweep"}
            for key, field_name in (("args", "app_args"), ("baseline_args", "baseline_args")):
                if key in a:
                    cfg[field_name] = list(a[key])
            keys = a.get("targets") or self._targets_of(old)
        else:
            raise AgentError("app-missing", "Give project (registered on the host) or from_session.")
        if not keys:
            raise AgentError("invalid-argument", "Give targets (device keys on the host).",
                             fix={"tool": "environment", "arguments": {"host": host}})
        if "tasks" in a:
            cfg["device_tasks"] = list(a["tasks"])
        cfg["repetitions"] = a.get("repeat", cfg.get("repetitions") or 3)
        if "warmup" in a:
            cfg["warmup_runs"] = a["warmup"]
        goal = a.get("goal") or ""
        if goal and goal not in _goal_ids():
            raise AgentError("unknown-goal", f"No goal {goal!r}.", valid=sorted(_goal_ids()))
        kind = a.get("kind") or (get_goal(goal).mode if goal else ("run" if len(keys) == 1 else "compare"))
        sweep = None
        values = 1
        if kind == "sweep":
            sw = a.get("sweep") or {}
            if not sw.get("values"):
                raise AgentError("invalid-argument", "kind sweep needs sweep.values.")
            vals = parse_values(sw["values"]) if isinstance(sw["values"], str) else [str(v) for v in sw["values"]]
            values = len(vals)
            sweep = {"parameter": sw.get("param") or "size", "values": ",".join(vals), "where": sw.get("where", "arg"),
                     "template": sw.get("template", "")}
        per_run = int(cfg.get("repetitions") or 1) + int(cfg.get("warmup_runs") or 0)
        self.policy.check_launches(per_run * len(keys) * values)
        args = code_args(kind, cfg, keys, goal, a.get("tools"), sweep)
        if a.get("dry_run"):
            return {"dry_run": True, "host": host, "kind": kind, "targets": keys, "launches": per_run * len(keys) * values,
                    "equivalent_command": command_line(args, host=host)}
        if any(j.running and j.host == host for j in self.remote_jobs.values()):
            raise AgentError("busy", f"A profile is already running on {host}.",
                             valid=[j.id for j in self.remote_jobs.values() if j.running and j.host == host])
        job = RemoteJob(host, args, self.settings.remote_command or "tornado-perf", self.sessions,
                        per_run * len(keys) * values).start()
        self.remote_jobs[job.id] = job
        self.jobs[job.id] = {"started": time.time(), "command": command_line(args, host=host)}
        return self._remote_view(job.id, a.get("wait_s"), progress, cancelled)

    def _remote_view(self, jid: str, wait_s, progress, cancelled) -> dict:
        job = self.remote_jobs[jid]
        wait = min(DEFAULT_WAIT_S if wait_s is None else float(wait_s), self.policy.max_wait_s)
        deadline = time.time() + wait
        while job.running and not (cancelled and cancelled.is_set()):
            if time.time() >= deadline and not self.wait_forever:
                break
            if progress:
                progress(0, None, f"running on {job.host}")
            time.sleep(0.5)
        if job.running:
            return {"session": jid, "status": RUNNING, "host": job.host,
                    "elapsed_s": round(time.time() - job.started, 1),
                    "note": f"Running on {job.host}; the session is copied here when it ends.",
                    "next_actions": [{"tool": "job_status", "arguments": {"session": jid, "wait_s": 60},
                                      "why": "Wait for the result."},
                                     {"tool": "cancel", "arguments": {"session": jid}, "why": "Stop waiting."}]}
        if job.error:
            raise job.error
        out = self._result(job.session)
        out["remote"] = {"host": job.host, "job": jid, "session": (job.remote.get("session") or {}).get("id")}
        out["equivalent_command"] = self.jobs.get(jid, {}).get("command", "")
        return out

    def _source_roots(self, session: Session, given: str | None) -> list[Path]:
        """Where the program's Java sources are: the given folder (in the allowed folders), the project's
        folder, or the program's working folder."""
        if given:
            self.policy.check_path(given)
            return [Path(given).expanduser().resolve()]
        if session.project:
            try:
                return [Path(self.projects.get(session.project).folder)]
            except (FileNotFoundError, ValueError):
                pass
        wd = (session.config or {}).get("working_dir")
        return [Path(wd)] if wd else []

    def _buildable(self, project_id: str) -> bool:
        try:
            return bool(project_id) and self.projects.get(project_id).source in ("maven", "gradle")
        except (FileNotFoundError, ValueError):
            return False

    def _build(self, project_id: str, progress, cancelled) -> dict:
        from .build import build
        if not project_id:
            raise AgentError("invalid-argument", "build needs a registered project; this program has none.",
                             hint="Build it yourself, or register it with `tornado-perf project create FOLDER`.")
        self._check_busy()  # do not build (and load the machine) while something is measured
        if progress:
            progress(0, None, "building")
        return build(self._project(project_id), self.policy.max_build_seconds, cancelled)

    def _write_owner(self, sid: str) -> None:
        try:
            (self.sessions.path(sid) / OWNER_FILE).write_text(
                json.dumps({"pid": os.getpid(), "host": socket.gethostname()}), encoding="utf-8")
        except OSError:
            pass

    def _owner(self, sid: str) -> dict | None:
        try:
            data = json.loads((self.sessions.path(sid) / OWNER_FILE).read_text(encoding="utf-8"))
            return data if isinstance(data.get("pid"), int) else None
        except (OSError, ValueError, AttributeError):
            return None

    def _liveness(self, session: Session) -> str:
        """here: this process runs it; elsewhere: another process does; dead: it was left running by a
        process that has ended; finished: not running."""
        if session.id in self.runner.handles:
            return "here"
        if session.status not in (RUNNING, PENDING):
            return "finished"
        owner = self._owner(session.id)
        if owner and owner.get("host") == socket.gethostname() and not sys.platform.startswith("win"):
            if owner["pid"] == os.getpid():
                return "dead"  # ours, but no longer in the runner (e.g. a failed start)
            try:
                os.kill(owner["pid"], 0)
            except ProcessLookupError:
                return "dead"
            except (PermissionError, OSError):
                pass
            return "elsewhere"
        from ..measure_lock import MeasureLock
        lock = MeasureLock(self.sessions.root, (session.target or {}).get("key", ""))
        if lock.holder().get("session") == session.id and lock.busy() is not None:
            return "elsewhere"  # it holds the measurement lock now
        # Started by the desktop app or the command line: each launch ends within its time limit
        # (the runner stops it), and every launch writes files in the session folder when it starts.
        # So longer than one run's launches since the last write means the process has gone.
        cfg = session.config or {}
        launches = int(cfg.get("repetitions") or 1) + int(cfg.get("warmup_runs") or 0) + max(1, len(session.tools))
        bound = float(cfg.get("timeout_s") or 3600) * launches + 120
        return "elsewhere" if time.time() - self._last_activity(session.id) < bound else "dead"

    def _last_activity(self, sid: str) -> float:
        newest = 0.0
        for root, _, files in os.walk(self.sessions.path(sid)):
            for name in [*files, "."]:
                try:
                    newest = max(newest, os.stat(os.path.join(root, name)).st_mtime)
                except OSError:
                    pass
        return newest

    def _session(self, sid: str) -> Session:
        if not sid or not self.sessions.valid_ids([sid]):
            raise AgentError("unknown-session", f"No session {sid!r}.", hint="See the sessions tool.")
        try:
            return self.sessions.get(sid)
        except (FileNotFoundError, ValueError) as exc:
            raise AgentError("unknown-session", f"No session {sid!r}.", hint="See the sessions tool.") from exc

    def _project(self, pid: str):
        try:
            return self.projects.get(pid)
        except (FileNotFoundError, ValueError) as exc:
            raise AgentError("unknown-project", f"No project {pid!r}.",
                             valid=[p.id for p in self.projects.list()]) from exc

    def _target(self, key: str):
        target = self.env.target(key)
        if target is None:
            raise AgentError("unknown-target", f"No target {key!r} on this machine.",
                             valid=[t.key for t in self.env.targets])
        return target

    def _targets_of(self, session: Session) -> list[str]:
        if session.children:
            return list(dict.fromkeys(self.sessions.get(c).target.get("key", "") for c in session.children))
        return [session.target["key"]] if session.target.get("key") else []

    def _check_reusable(self, session: Session, rerun: bool = False) -> None:
        if session.origin:
            raise AgentError("untrusted-session", f"{session.id} was recorded elsewhere ({session.origin}); "
                                                  "the agent API does not run other people's commands.",
                             hint="A person can re-run it with `tornado-perf rerun --trust`.")
        if not self.policy.allow_rerun:
            raise AgentError("policy-denied", "This server does not re-run sessions.")
        if rerun and session.kind == "trace" and session.config.get("app") and session.config.get("argv"):
            pass  # an app recipe's recording: its recorded command, settings checked when it was recorded
        elif session.kind not in ("run", "comparison", "sweep") or session.config.get("mode", "classpath") not in CODE_MODES:
            raise AgentError("policy-denied", f"{session.id} is a {session.kind} "
                                              f"({session.config.get('mode') or 'no program'}); the agent API re-runs "
                                              "Java programs it launched (run, compare, sweep), not traces or commands.")
        if self._liveness(session) in ("here", "elsewhere"):
            raise AgentError("not-finished", f"{session.id} is still running.",
                             fix={"tool": "job_status", "arguments": {"session": session.id}})

    def _require_finished(self, session: Session) -> None:
        if self._liveness(session) in ("here", "elsewhere"):
            raise AgentError("not-finished", f"{session.id} is still running.",
                             fix={"tool": "job_status", "arguments": {"session": session.id, "wait_s": 30}})

    def _check_busy(self, devices: list[str] | None = None) -> None:
        """One measurement at a time on this machine: this server's profiles, and the measurement lock
        that every process on the same session folder takes (the desktop app, the command line, other
        agent servers). A comparison or sweep of another process can start between two of its runs:
        its other runs then wait for the lock. With per-device locks (TORNADO_PERF_LOCK_SCOPE=device),
        only the devices it will use (``devices``; "" for recordings and attaches; None: a build, which
        then does not wait)."""
        from ..measure_lock import MeasureLock, lock_scope
        if lock_scope() == "device":
            if devices is None:
                return
            wanted = {MeasureLock(self.sessions.root, d).device for d in devices}
            running = [sid for sid in self.runner.handles if not self.sessions.get(sid).parent
                       and MeasureLock(self.sessions.root, (self.sessions.get(sid).target or {}).get("key", "")).device
                       in wanted]
            for device in devices:
                holder = MeasureLock(self.sessions.root, device).busy() if not running else None
                if holder is not None:
                    running = [holder.get("session") or "?"]
        else:
            running = [sid for sid in self.runner.handles if not self.sessions.get(sid).parent]
            if not running:
                holder = MeasureLock(self.sessions.root).busy()
                if holder is not None:
                    running = [holder.get("session") or "?"]
        if running:
            who = running[0]
            raise AgentError("busy", f"Another profile is measuring on this machine ({who}); measurements "
                                     "running at the same time disturb each other.",
                             fix={"tool": "job_status", "arguments": {"session": who, "wait_s": 30}}
                             if who != "?" else None, valid=running)

    def _tools(self, a: dict, kind: str, targets) -> list[str]:
        if a.get("tools"):
            return list(a["tools"])
        goal = a.get("goal")
        if not goal:
            plain_java = all(t.backend == "java" for t in targets)
            return ["jfr"] if plain_java else ["tornado-profiler"]
        if goal not in _goal_ids():
            raise AgentError("unknown-goal", f"No goal {goal!r}.", valid=sorted(_goal_ids()))
        g = get_goal(goal)
        if "code" not in g.targets:
            raise AgentError("unknown-goal", f"The goal {goal!r} is not for programs started here.",
                             valid=[x.id for x in goals_for("code")])
        if g.mode != kind and not (kind == "sweep" and g.mode == "run"):  # a sweep runs the goal at every value
            raise AgentError("goal-needs-kind", f"The goal {goal!r} needs kind {g.mode}.",
                             fix={"tool": "start_profile", "arguments": {**_public(a), "kind": g.mode}})
        tools = goal_tools(goal, "code", self.env, targets)
        if not tools:
            raise AgentError("cannot-run", f"None of the data sources of {goal!r} are installed here.",
                             hint="See environment.tools.")
        return tools

    def _sweep_spec(self, a: dict, cfg: RunConfig, targets) -> SweepSpec:
        sw = a.get("sweep")
        if not sw:
            raise AgentError("invalid-argument", "kind sweep needs sweep.values (and a {size} placeholder in args).")
        values = sw["values"]
        values = parse_values(values) if isinstance(values, str) else [str(v) for v in values]
        spec = SweepSpec(sw.get("param") or "size", values, where=sw.get("where", "arg"),
                         template=sw.get("template", ""))
        if spec.where == "arg":
            token = "{" + spec.parameter + "}"
            if not any(token in x for x in [*cfg.app_args, *cfg.baseline_args, *cfg.jvm_options]):
                raise AgentError("invalid-argument", f"The program arguments have no {token} placeholder.",
                                 hint=f"Set args with {token} where the program takes the value, e.g. "
                                      f'["--size", "{token}"]. Current args: {cfg.app_args}')
        return spec

    @staticmethod
    def _launches(cfg: RunConfig, tools: list[str], targets: int, values: int) -> int:
        try:
            extra = len(plan_passes(tools, cfg.combine_passes)) - 1
        except (KeyError, ValueError):
            extra = 0
        measured = max(1, int(cfg.repetitions or 1), int(cfg.max_repetitions or 0))
        per_run = measured + max(0, int(cfg.warmup_runs or 0)) + max(0, extra)
        return per_run * targets * values


# --- shaping ------------------------------------------------------------------------------------


def _goal_ids() -> set[str]:
    return {g.id for g in GOALS}


def _public(a: dict) -> dict:
    return {k: v for k, v in a.items() if k not in ("wait_s", "dry_run")}


def _last_marker(log: list[str]) -> str:
    for line in reversed(log):
        if line.startswith("--- launch"):
            return line.strip("- ").strip()
    return ""


def _app_config(app: dict) -> RunConfig:
    cfg = RunConfig(name="agent", working_dir=app.get("cwd", ""), launcher=app.get("launcher") or "tornado")
    if app.get("jar"):
        cfg.mode, cfg.jar = "jar", app["jar"]
    elif app.get("java_file"):
        cfg.mode, cfg.java_file = "file", app["java_file"]
    else:
        if not app.get("main_class"):
            raise AgentError("invalid-argument", "app needs main_class with classpath.")
        cfg.classpath, cfg.main_class = app.get("classpath", ""), app["main_class"]
    return cfg


def _program(cfg: RunConfig) -> dict:
    keys = ("mode", "launcher", "classpath", "main_class", "jar", "java_file", "app_args", "jvm_options",
            "device_tasks", "baseline_args", "working_dir", "repetitions", "max_repetitions", "warmup_runs", "timeout_s")
    return {k: v for k, v in asdict(cfg).items() if k in keys and v not in ("", [], None)
            and not (k == "max_repetitions" and not v)}


def _run_summary(session: Session) -> dict:
    row = _row(session)
    out: dict = {"target": {"key": session.target.get("key"), "label": session.target.get("label")},
                 "wall_time_s": _r(session.wall_time_s), "repetitions": len(session.wall_times),
                 "noise_cv": _r(session.wall_time_cv, 3)}
    load = (session.environment or {}).get("load")
    if load and load.get("load1", 0) > 0.5 * load.get("cpus", 1):
        out["warnings"] = [f"The machine was busy when this was measured (load {load['load1']} on {load['cpus']} "
                           "CPUs): other programs may have disturbed the numbers."]
    gpu = (session.environment or {}).get("gpu") or {}
    if gpu.get("before"):
        first = gpu["before"][0]
        out["gpu"] = {k: first.get(k) for k in ("pstate", "sm_clock_mhz", "sm_clock_max_mhz", "power_limit_w",
                                                "temperature_c") if first.get(k) is not None}
        from ..env.gpu_state import THROTTLE_NAMES, THROTTLED_S
        held = {r: v for r, v in (gpu.get("throttled_s") or {}).items() if v >= THROTTLED_S}
        if held:
            out["gpu"]["throttled_s"] = held
            out.setdefault("warnings", []).append(
                "The GPU was held back while it was busy in this run (" + ", ".join(f"{THROTTLE_NAMES.get(r, r)} {v:.1f} s"
                                                                      for r, v in sorted(held.items()))
                + "): kernel times depend on its power and thermal state; compare runs made in the same state.")
    pulse = session.summaries.get("tornado-profiler")
    if pulse:
        m = pulse.get("metrics", {})
        tg = m.get("task_graph_time") or 0
        parts = {"kernel": m.get("kernel_time"), "copy_in": m.get("copy_in_time"), "copy_out": m.get("copy_out_time"),
                 "dispatch": m.get("dispatch_time"), "compile": m.get("compile_time")}
        out["breakdown"] = {
            "task_graph_ms": _ms(tg), "executions": pulse.get("executions"),
            "share": {k: round(v / tg, 3) for k, v in parts.items() if v and tg},
            "first_to_warm": _r(row.get("first_to_warm"), 2),
            "energy_j": _r(m.get("energy_j"), 4),
            "kernels": [{"task": k["name"], "method": k.get("method"), "time_ms": _ms(k.get("time_ns"))}
                        for k in sorted(pulse.get("kernels", []), key=lambda k: -(k.get("time_ns") or 0))[:5]],
        }
    elif session.summaries:
        out["sources"] = sorted(session.summaries)
    return out


def _brief_findings(advice: dict, min_severity: str, limit: int) -> tuple[list[dict], int]:
    cutoff = SEVERITY_ORDER[min_severity]
    items = []
    many = len(advice["runs"]) > 1
    for run in advice["runs"]:
        for f in run["findings"]:
            if SEVERITY_ORDER[f["severity"]] > cutoff:
                continue
            item = {"id": f["id"], "severity": f["severity"], "title": f["title"],
                    "impact": _r(f.get("impact_share"), 3), "fix": _clip(f["fix"], 280),
                    "methods": sorted({t["method"] for t in f.get("tasks") or [] if t.get("method")})}
            if many:
                item["run"], item["target"] = run["session"], run["target"]
            items.append(item)
    items.sort(key=lambda x: (SEVERITY_ORDER[x["severity"]], -(x["impact"] or 0)))
    return items[:limit], max(0, len(items) - limit)


def _more_launches(d: dict | None) -> dict | None:
    """When a before/after is not conclusive, the call that measures the program again with more launches
    (the code on disk now, compared with the same reference)."""
    if not d:
        return None
    test = d.get("test") or {}
    n = max(test.get("n") or [0])
    if test.get("p_value") is None:  # single launches: even a "significant" change may be noise
        repeat, why = 3, "Measured with single launches: run again with 3 to test the change."
    elif not d.get("significant") and test["p_value"] < 0.2 and n < 15:
        return {"tool": "rerun", "arguments": {"session": d["after"], "changes": {"repeat": 5, "max_repeat": 15},
                                               "compare_with": d["before"]},
                "why": f"Not conclusive yet (p = {test['p_value']}): run the current code again, launching until its "
                       "mean is known within 1% (5 to 15 launches), compared with the same reference."}
    else:
        return None
    return {"tool": "rerun", "arguments": {"session": d["after"], "changes": {"repeat": repeat},
                                           "compare_with": d["before"]}, "why": why}


def _tool_options(options: dict) -> dict:
    from ..tool_options import check_tool_options, valid_options
    try:
        return check_tool_options(options)
    except ValueError as exc:
        raise AgentError("invalid-argument", str(exc), valid=valid_options()) from None


def _sweep_point(children: list[Session], value: str) -> dict:
    """A sweep value's sessions (for findings and diff) and kernel times per target: with a run goal
    such as kernels, each value is a full profile."""
    point = [c for c in children if c.config.get("sweep_value", "") == value]
    out = {"sessions": {c.target.get("key", ""): c.id for c in point}}
    kernel = {c.target.get("key", ""): _ms(c.summaries.get("tornado-profiler", {}).get("metrics", {}).get("kernel_time"))
              for c in point if c.summaries.get("tornado-profiler", {}).get("metrics", {}).get("kernel_time")}
    if kernel:
        out["kernel_ms"] = kernel
    return out


def _top_id(advice: dict) -> str:
    items, _ = _brief_findings(advice, "low", 1)
    return items[0]["id"] if items else ""


def _compact_diff(d: dict, before: Session, after: Session, against: str) -> dict:
    from .stats import compare_times
    wall = next((r for r in d["rows"] if r["metric"].startswith("Wall")), None)
    change = wall["change"] if wall else None
    test = compare_times(before.wall_times, after.wall_times)
    significant = test["significant"]
    if significant is None and change is not None:  # single launches: the advisor's rule of thumb
        noise = max(before.wall_time_cv or 0, after.wall_time_cv or 0)
        significant = abs(change) >= 0.03 and (not noise or abs(change) >= 2 * noise)
        test["method"] = "threshold (change of 3% and twice the noise); repeat >= 3 for a test"
    return {"before": before.id, "after": after.id, "against": against, "summary": d["summary"],
            "wall_change": _r(change, 4), "significant": significant, "test": test,
            "metrics": [{"metric": r["metric"], "unit": r["unit"], "before": _r(r["before"]), "after": _r(r["after"]),
                         "change": _r(r["change"], 4), "verdict": r["verdict"]} for r in d["rows"]],
            "tasks": [{"task": t["task"], "change": _r(t["change"], 4)} for t in d["tasks"]][:10]}


def _clip(text: str, n: int) -> str:
    text = " ".join((text or "").split())
    return text if len(text) <= n else text[: n - 1] + "…"


# --- arguments ----------------------------------------------------------------------------------

_TYPES = {"object": dict, "string": str, "integer": int, "number": (int, float), "boolean": bool, "array": list}


def _validate(value, schema: dict, where: str) -> None:
    """The subset of JSON Schema the tool definitions use, with errors that name the valid values."""
    types = schema.get("type")
    if types:
        types = types if isinstance(types, list) else [types]
        ok = any(isinstance(value, _TYPES[t]) and not (t in ("integer", "number") and isinstance(value, bool))
                 for t in types)
        if not ok:
            raise AgentError("invalid-argument", f"{where} must be {' or '.join(types)}.")
    if "enum" in schema and value not in schema["enum"]:
        raise AgentError("invalid-argument", f"{where} must be one of {schema['enum']}.", valid=schema["enum"])
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            raise AgentError("invalid-argument", f"{where} must be at least {schema['minimum']}.")
        if "maximum" in schema and value > schema["maximum"]:
            raise AgentError("invalid-argument", f"{where} must be at most {schema['maximum']}.")
    if isinstance(value, dict) and schema.get("properties") is not None:
        props = schema["properties"]
        for key in schema.get("required", []):
            if key not in value:
                raise AgentError("invalid-argument", f"{where}.{key} is required.")
        if schema.get("additionalProperties") is False:
            unknown = sorted(set(value) - set(props))
            if unknown:
                raise AgentError("invalid-argument", f"{where}: unknown argument(s) {', '.join(unknown)}.",
                                 valid=sorted(props))
        for key, sub in value.items():
            if key in props:
                _validate(sub, props[key], f"{where}.{key}")
    if isinstance(value, list) and "items" in schema:
        for i, item in enumerate(value):
            _validate(item, schema["items"], f"{where}[{i}]")


def trim(result: dict, limit: int) -> dict:
    """Keep a result under ``limit`` characters of JSON by shortening its longest lists."""
    text = json.dumps(result, default=str)
    if len(text) <= limit:
        return result
    result = json.loads(text)
    for _ in range(40):
        lists = []

        def walk(node, path):
            if isinstance(node, list) and len(node) > 1:
                lists.append((len(json.dumps(node, default=str)), path, node))
            children = node.items() if isinstance(node, dict) else enumerate(node) if isinstance(node, list) else []
            for k, v in children:
                walk(v, path + [k])

        walk(result, [])
        if not lists:
            break
        _, path, node = max(lists, key=lambda x: x[0])
        del node[max(1, len(node) // 2):]
        result.setdefault("truncated", []).append(".".join(map(str, path)))
        if len(json.dumps(result, default=str)) <= limit:
            break
    result["truncated"] = sorted(set(result.get("truncated", [])))
    return result


__all__ = ["AgentApi", "AgentError", "Policy", "tool_definitions", "trim", "AGENT_API_VERSION"]
