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
import sys
import threading
import time
from dataclasses import asdict
from importlib import resources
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
        handles = list(self.runner.handles.values())
        for h in handles:
            h.cancel()
        deadline = time.time() + timeout
        for h in handles:
            if h.thread:
                h.thread.join(max(0.0, deadline - time.time()))

    @property
    def env(self):
        if self._env is None:
            self._env = discover(self.settings)
        return self._env

    # --- tools: the machine ------------------------------------------------------------------------

    def t_environment(self, a, **_):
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
        out = []
        for p in self.projects.list():
            cfg = p.config
            out.append({"id": p.id, "name": p.name, "source": p.source, "folder": p.folder,
                        "main_class": cfg.get("main_class") or "", "jar": cfg.get("jar") or "",
                        "args": cfg.get("app_args") or [], "known_tasks": p.known_tasks})
        return {"projects": out, "allowed": self.policy.allow_projects}

    # --- tools: running ----------------------------------------------------------------------------

    def t_start_profile(self, a, progress=None, cancelled=None):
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
        if "warmup" in a:
            cfg.warmup_runs = a["warmup"]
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
        if a.get("dry_run"):
            return {"dry_run": True, "kind": kind, "targets": keys, "tools": tools, "launches": launches,
                    "time_limit_per_launch_s": cfg.timeout_s, "equivalent_command": command,
                    "program": _program(cfg)}
        with self._lock:
            self._check_busy()
            if kind == "run":
                session = self.runner.start(env, cfg, targets[0], tools)
            elif kind == "compare":
                session = self.runner.start_comparison(env, cfg, targets, tools)
            else:
                session = self.runner.start_sweep(env, cfg, targets, tools, spec)
            self.jobs[session.id] = {"total": launches if kind == "run" else len(targets) * (len(spec.values) if spec else 1),
                                     "started": time.time(), "command": command}
            self._write_owner(session.id)
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def t_rerun(self, a, progress=None, cancelled=None):
        old = self._session(a["session"])
        self._check_reusable(old)
        changes = a.get("changes") or {}
        overrides = {}
        mapping = {"args": "app_args", "jvm_options": "jvm_options", "tasks": "device_tasks", "repeat": "repetitions",
                   "warmup": "warmup_runs"}
        for key, field_name in mapping.items():
            if key in changes:
                overrides[field_name] = changes[key]
        if "jvm_options" in overrides:
            self.policy.check_jvm_options(overrides["jvm_options"])
        overrides["timeout_s"] = min(float(old.config.get("timeout_s") or self.policy.max_run_seconds),
                                     self.policy.max_run_seconds)
        overrides["env"] = {}
        cfg = RunConfig.from_dict({**old.config, **overrides})
        targets = self._targets_of(old)
        values = len((old.config.get("sweep") or {}).get("values") or []) or 1
        self.policy.check_launches(self._launches(cfg, old.tools, len(targets), values))
        with self._lock:
            self._check_busy()
            session = self.runner.rerun(self.env, old.id, overrides)
            total = (self._launches(cfg, old.tools, 1, 1) if session.kind == "run" else len(targets) * values)
            self.jobs[session.id] = {"total": total, "started": time.time(), "rerun_of": old.id}
            self._write_owner(session.id)
        return self._wait_view(session.id, a.get("wait_s"), progress, cancelled)

    def t_job_status(self, a, progress=None, cancelled=None):
        self._session(a["session"])
        return self._wait_view(a["session"], a.get("wait_s"), progress, cancelled, a.get("log_lines", 5))

    def t_cancel(self, a, **_):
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
                        return {"session": session.id, "target": run["target"], "run": run["session"],
                                "finding": f}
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
                                                     default=(None, None))[1]} for r in sw["rows"]],
                            "crossover": sw["crossover"], "best_value": sw["best_value"], "summary": sw["summary"]}
            advice = advise_session(self.sessions, session.id)
        else:
            out.update(_run_summary(session))
            advice = advise_session(self.sessions, session.id)
            before, against = (None, "")
            if job.get("rerun_of"):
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

        def add(tool, arguments, why, **extra):
            key = (tool, json.dumps(arguments, sort_keys=True))
            if key not in seen and len(actions) < 5:
                seen.add(key)
                actions.append({"tool": tool, "arguments": arguments, "why": why, **extra})

        if session.status == FAILED:
            if session.kind == "run":
                add("read_output", {"session": session.id, "tail": 80}, "See why the program failed.")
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

    def _check_reusable(self, session: Session) -> None:
        if session.origin:
            raise AgentError("untrusted-session", f"{session.id} was recorded elsewhere ({session.origin}); "
                                                  "the agent API does not run other people's commands.",
                             hint="A person can re-run it with `tornado-perf rerun --trust`.")
        if not self.policy.allow_rerun:
            raise AgentError("policy-denied", "This server does not re-run sessions.")
        if session.kind not in ("run", "comparison", "sweep") or session.config.get("mode", "classpath") not in CODE_MODES:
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

    def _check_busy(self) -> None:
        """Profiles running on this machine: this server's, and those of other processes on the same
        session folder (the desktop app, the command line, other agent servers)."""
        running = [sid for sid in self.runner.handles if not self.sessions.get(sid).parent]
        for s in self.sessions.list():
            if (s.status in (RUNNING, PENDING) and s.id not in running and not s.parent
                    and self._liveness(s) == "elsewhere"):
                running.append(s.id)
        groups = [sid for sid in running if self.sessions.get(sid).kind in ("comparison", "sweep")]
        # a comparison or sweep shows its current run as a separate session until that run ends
        count = len(groups) + max(0, len(running) - 2 * len(groups))
        if count >= self.policy.max_concurrent:
            raise AgentError("busy", f"{count} profile(s) running; the limit is {self.policy.max_concurrent} "
                                     "(measurements running at the same time disturb each other).",
                             fix={"tool": "job_status", "arguments": {"session": running[0], "wait_s": 30}},
                             valid=running)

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
        if g.mode != kind:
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
        per_run = max(1, int(cfg.repetitions or 1)) + max(0, int(cfg.warmup_runs or 0)) + max(0, extra)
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
            "device_tasks", "baseline_args", "working_dir", "repetitions", "warmup_runs", "timeout_s")
    return {k: v for k, v in asdict(cfg).items() if k in keys and v not in ("", [], None)}


def _run_summary(session: Session) -> dict:
    row = _row(session)
    out: dict = {"target": {"key": session.target.get("key"), "label": session.target.get("label")},
                 "wall_time_s": _r(session.wall_time_s), "repetitions": len(session.wall_times),
                 "noise_cv": _r(session.wall_time_cv, 3)}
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


def _top_id(advice: dict) -> str:
    items, _ = _brief_findings(advice, "low", 1)
    return items[0]["id"] if items else ""


def _compact_diff(d: dict, before: Session, after: Session, against: str) -> dict:
    wall = next((r for r in d["rows"] if r["metric"].startswith("Wall")), None)
    noise = max(before.wall_time_cv or 0, after.wall_time_cv or 0)
    change = wall["change"] if wall else None
    significant = None
    if change is not None:
        significant = abs(change) >= 0.03 and (not noise or abs(change) >= 2 * noise)
    return {"before": before.id, "after": after.id, "against": against, "summary": d["summary"],
            "wall_change": _r(change, 4), "significant": significant,
            "noise_measured": bool(before.wall_time_cv is not None and after.wall_time_cv is not None),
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
