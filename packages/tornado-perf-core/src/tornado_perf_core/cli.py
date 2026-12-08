# SPDX-License-Identifier: Apache-2.0
"""``tornado-perf``: command-line access to discovery, projects, runs, comparison, advice and validation.

    tornado-perf system [--json]
    tornado-perf project create PATH [--name NAME]          # Maven/Gradle folder, JAR, or classes folder
    tornado-perf project list | show ID
    tornado-perf run --target ptx:0:0 [--project ID | -- -cp app.jar demo.Main 1024] [--repeat 5 --warmup 1]
    tornado-perf compare --target ptx:0:0 --target opencl:1:1 --target java [--project ID | -- APP]
    tornado-perf sweep --param size --values 128..4096x2 --target java --target ptx:0:0 [--project ID | -- APP {size}]
    tornado-perf run --target ptx:0:0 --jmh benchmarks.jar -- "MatMul.*" -f 1     # JMH benchmarks
    tornado-perf trace [--ready-url URL | --ready-port N | --ready-log TEXT] [--workload CMD]
                       [--stop exit|after-workload|after-time|manual] [--source ...] -- YOUR START COMMAND
    tornado-perf collect prepare NAME [--goal G | --source ...]   /   tornado-perf collect finish SESSION
    tornado-perf jvms | attach --pid PID [--tool jfr --tool async-profiler] [--duration 30]
    tornado-perf report SESSION --html report.html
    tornado-perf gate --target ptx:0:0 [--baseline baseline.zip] [--threshold 0.05] [--save-baseline new.zip]
                      [--report report.html] [--project ID | -- APP]            # CI regression check
    tornado-perf remote HOST run|compare|sweep ...   /   remote HOST list   /   remote HOST fetch SESSION
    tornado-perf baseline set|clear|show SESSION                # pin the reference for before/after and gate
    tornado-perf goals                                          # list goals (--goal for run/compare/sweep/trace/attach)
    tornado-perf app list   /   tornado-perf app record jitllm [--depth overview|detailed|java] [--set model=FILE]
    tornado-perf rerun SESSION
    tornado-perf advise SESSION
    tornado-perf diff BEFORE AFTER                           # before/after of two runs (AFTER may be "latest")
    tornado-perf import FILE
    tornado-perf sessions [--project ID]
    tornado-perf validate [--out DIR] [-- APP]
    tornado-perf mcp [--allow-root DIR] [--policy FILE]      # agent API: MCP server on stdin/stdout
    tornado-perf agent tools   /   tornado-perf agent call TOOL '{"json": "arguments"}'

``--json`` (before the command) prints one JSON document on stdout instead of text; this is the
contract used by TornadoInsight and CI scripts (see docs/CLI_CONTRACT.md).
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from .advisor import advise_session
from .baselines import baseline_for, clear_baseline, is_baseline, reference_for, set_baseline
from .goals import GOALS, get_goal, goal_tools
from .comparison import compare, diff, drop_covered
from .discovery import availability, discover
from .projects import ProjectStore, detect
from .runner import Runner
from .sessions import RunConfig, SessionStore
from .settings import Settings
from .sweeps import SweepSpec, parse_values, sweep_result
from .validation import DEFAULT_APP, validate, write_report

class CliError(ValueError):
    """An error for the user, with a stable code for ``--json`` (``error_code``)."""

    def __init__(self, message: str, code: str = "error"):
        super().__init__(message)
        self.code = code


STATE_ICON = {"ready": "✔", "partial": "◐", "incompatible": "✖", "not_installed": "○"}
CONTRACT_VERSION = 1


class Ctx:
    def __init__(self, args, settings: Settings):
        self.args = args
        self.settings = settings
        self.json = args.json
        self.sessions = SessionStore(settings.sessions_path)
        self.projects = ProjectStore(settings.projects_path)

    def out(self, data: dict, text: str = "") -> None:
        if self.json:
            print(json.dumps({"contract": CONTRACT_VERSION, **data}, indent=2, default=str))
        elif text:
            print(text)


def _app_config(args, name: str, ctx: Ctx | None = None) -> RunConfig:
    if getattr(args, "jmh", None):
        rest = list(args.app or [])
        if rest and rest[0] == "--":
            rest = rest[1:]
        cfg = RunConfig(name=name, mode="jmh", jar=args.jmh, jmh_args=rest)
    elif getattr(args, "project", None) and ctx:
        cfg = ctx.projects.get(args.project).run_config()
    else:
        rest = list(args.app or [])
        if rest and rest[0] == "--":
            rest = rest[1:]
        cfg = RunConfig(name=name, args_style="positional" if args.positional else "params")
        if rest[:1] == ["-jar"] and len(rest) > 1:
            cfg.mode, cfg.jar, cfg.app_args = "jar", rest[1], rest[2:]
        elif rest[:1] == ["-m"] and len(rest) > 1:
            cfg.mode, cfg.module, cfg.app_args = "module", rest[1], rest[2:]
        elif rest and rest[0].endswith((".java", ".class")):
            cfg.mode, cfg.java_file, cfg.app_args = "file", rest[0], rest[1:]
        elif rest[:1] in (["-cp"], ["-classpath"]) and len(rest) > 2:
            cfg.classpath, cfg.main_class, cfg.app_args = rest[1], rest[2], rest[3:]
        elif rest:
            cfg.main_class, cfg.app_args = rest[0], rest[1:]
        else:
            raise CliError("Give the application after `--` (e.g. -- -cp app.jar demo.Main 1024) or --project ID",
                           "app-missing")
    if args.task:
        cfg.device_tasks = args.task
    if args.jvm:
        cfg.jvm_options = [*cfg.jvm_options, *args.jvm]
    if args.combine:
        cfg.combine_passes = True
    if getattr(args, "tool_option", None):
        from .tool_options import check_tool_options, parse_tool_option
        options = {k: dict(v) for k, v in (cfg.tool_options or {}).items()}
        for text in args.tool_option:
            tool, key, value = parse_tool_option(text)
            options.setdefault(tool, {})[key] = value
        cfg.tool_options = check_tool_options(options)
    if args.repeat:
        cfg.repetitions = args.repeat
    if getattr(args, "max_repeat", None):
        cfg.max_repetitions = args.max_repeat
    if args.warmup is not None:
        cfg.warmup_runs = args.warmup
    if getattr(args, "launcher", None):
        cfg.launcher = args.launcher
    if getattr(args, "baseline_arg", None):
        cfg.baseline_args = args.baseline_arg
    return cfg


def _tools(args, kind: str, env, targets, mode: str = "run") -> list[str]:
    """--tool wins; otherwise the --goal decides; otherwise the TornadoVM profiler (JFR when every
    target is plain Java: Java profiling)."""
    if getattr(args, "tool", None):
        return args.tool
    goal_id = getattr(args, "goal", None)
    if not goal_id:
        plain_java = bool(targets) and all(t.backend == "java" for t in targets)
        return ["tornado-profiler"] if kind == "code" and not plain_java else ["jfr"]
    goal = get_goal(goal_id)
    if kind == "code" and goal.mode != mode and not (mode == "sweep" and goal.mode == "run"):  # a sweep runs it per value
        command = {"run": "run", "compare": "compare", "sweep": "sweep"}[goal.mode]
        raise ValueError(f"The goal '{goal.name}' needs `tornado-perf {command}`.")
    tools = goal_tools(goal_id, kind, env, targets)
    if not tools:
        raise ValueError(f"None of the data sources of '{goal.name}' are available here.")
    return tools


def _target(env, key):
    target = env.target(key)
    if not target:
        raise CliError(f"Unknown target {key!r}; run `tornado-perf system` to list targets.", "unknown-target")
    return target


def _learn(ctx: Ctx, session_ids: list[str]) -> None:
    for sid in session_ids:
        s = ctx.sessions.get(sid)
        if s.project:
            try:
                ctx.projects.learn_tasks(ctx.projects.get(s.project), s)
            except (FileNotFoundError, ValueError):  # traces group by name, not by a saved project
                pass


def cmd_system(ctx: Ctx) -> int:
    env = discover(ctx.settings)
    cards = availability(env)
    if ctx.json:
        ctx.out({"environment": env.to_dict(), "tools": [c.to_dict() for c in cards]})
        return 0
    hw = env.hardware
    print(f"OS        {hw.os} {hw.os_release} ({hw.arch})")
    print(f"CPU       {hw.cpu_model} — {hw.cores_physical or '?'} cores / {hw.cores_logical} threads")
    for gpu in hw.gpus:
        print(f"GPU       {gpu.name} [{gpu.vendor}]")
    print(f"TornadoVM {'%s at %s' % (env.tornado.version or '?', env.tornado.sdk) if env.tornado.found else 'not found'}")
    for err in env.tornado.errors:
        print(f"          ! {err}")
    print(f"JDK       {env.jdk.vendor} {env.jdk.version}" if env.jdk.found else "JDK       not found")
    print("\nTargets")
    for t in env.targets:
        print(f"  {t.key:<12} {t.label}  ({t.vendor} {t.device_type}{', ' + t.runtime if t.runtime else ''})")
    print("\nTools")
    for card in cards:
        version = f" {card.status.version}" if card.status.version else ""
        print(f"  {STATE_ICON[card.state]} {card.name}{version}: {card.summary}")
        if card.state == "not_installed" and card.install.get("url"):
            print(f"      install: {card.install['url']}")
    return 0


def cmd_project(ctx: Ctx) -> int:
    a = ctx.args
    if a.action == "create":
        project = detect(a.path, run_build_tool=not a.no_build_tool)
        if a.name:
            project.name = a.name
        ctx.projects.save(project)
        ctx.out({"project": project.to_dict()},
                f"Created project {project.id} ({project.source})\n"
                f"  main class: {project.config.get('main_class') or project.config.get('jar') or '?'}\n"
                + "".join(f"  note: {n}\n" for n in project.notes))
    elif a.action == "list":
        projects = ctx.projects.list()
        ctx.out({"projects": [p.to_dict() for p in projects]},
                "\n".join(f"{p.id:<36} {p.source:<8} {p.name}" for p in projects) or "No projects.")
    elif a.action == "show":
        p = ctx.projects.get(a.path)
        history = ctx.projects.history(p.id, ctx.sessions)
        ctx.out({"project": p.to_dict(), "sessions": [s.id for s in history]},
                json.dumps(p.to_dict(), indent=2) + "\n" + "\n".join(f"  {s.id} {s.status}" for s in history))
    return 0


def _session_result(ctx: Ctx, session) -> dict:
    data = {"session": session.to_dict(), "folder": str(ctx.sessions.path(session.id)),
            "advice": advise_session(ctx.sessions, session.id)}
    if session.kind == "comparison":
        data["comparison"] = compare([ctx.sessions.get(c) for c in session.children])
    elif session.kind == "sweep":
        data["sweep"] = sweep_result(session, [ctx.sessions.get(c) for c in session.children])
    else:
        reference, kind = reference_for(ctx.sessions, session)
        if reference:
            data["diff"] = {**diff(reference, session), "against": kind}
        data["is_baseline"] = is_baseline(ctx.sessions, session)
    return data


def _print_findings(advice: dict) -> None:
    for run in advice["runs"]:
        for f in run["findings"]:
            if f["severity"] == "info":
                continue
            impact = f" ({f['impact_share']:.0%} of time)" if f.get("impact_share") else ""
            print(f"[{f['severity']}] {run['target']}: {f['title']}{impact}\n         → {f['fix']}")


def cmd_run(ctx: Ctx) -> int:
    env = discover(ctx.settings)
    target = _target(env, ctx.args.target)
    session = Runner(ctx.sessions).start(env, _app_config(ctx.args, "cli", ctx), target,
                                         _tools(ctx.args, "code", env, [target]), wait=True)
    _learn(ctx, [session.id])
    data = _session_result(ctx, session)
    if not ctx.json:
        wall = f"{session.wall_time_s:.3f} s (median of {len(session.wall_times)})" if session.wall_time_s else "-"
        print(f"{session.status}: session {session.id}\n  wall time {wall}")
        if session.message:
            print(f"  {session.message}")
        if "diff" in data:
            print(f"  vs previous run: {data['diff']['summary']}")
        _print_findings(data["advice"])
    else:
        ctx.out(data)
    return 0 if session.status == "completed" else 1


def cmd_compare(ctx: Ctx) -> int:
    env = discover(ctx.settings)
    targets = [_target(env, k) for k in ctx.args.target]
    parent = Runner(ctx.sessions).start_comparison(env, _app_config(ctx.args, "cli", ctx), targets,
                                                   _tools(ctx.args, "code", env, targets, "compare"), wait=True)
    _learn(ctx, parent.children)
    data = _session_result(ctx, parent)
    if ctx.json:
        ctx.out(data)
        return 0
    for row in data["comparison"]["rows"]:
        speed = f"{row['speedup']:.2f}x" if row["speedup"] else "-"
        wall = f"{row['wall_time_s']:.3f} s" if row["wall_time_s"] else "-"
        print(f"{row['label']:<50} {wall:>12} {speed:>8}  {row['status']}")
    for hint in drop_covered(data["comparison"]["hints"], data["advice"]):
        print(f"[{hint['level']}] {hint['target'] + ': ' if hint['target'] else ''}{hint['text']}")
    _print_findings(data["advice"])
    return 0


def cmd_sweep(ctx: Ctx) -> int:
    a = ctx.args
    env = discover(ctx.settings)
    spec = SweepSpec(a.param, parse_values(a.values), where=a.where, template=a.template or "")
    targets = [_target(env, k) for k in a.target]
    parent = Runner(ctx.sessions).start_sweep(env, _app_config(a, "cli", ctx), targets,
                                              _tools(a, "code", env, targets, "sweep"), spec, wait=True)
    _learn(ctx, parent.children)
    data = _session_result(ctx, parent)
    if ctx.json:
        ctx.out(data)
        return 0
    result = data["sweep"]
    header = f"{spec.parameter:>10} " + " ".join(f"{t['label'][:22]:>24}" for t in result["targets"])
    print(header)
    for row in result["rows"]:
        cells = []
        for t in result["targets"]:
            value = row["times"][t["key"]]
            cells.append(f"{value:.3f} s" if value else "-")
        print(f"{row['value']:>10} " + " ".join(f"{c:>24}" for c in cells))
    for line in result["summary"]:
        print(line)
    return 0


def cmd_trace(ctx: Ctx) -> int:
    import shlex as _shlex
    from .trace import TraceConfig, start_trace
    a = ctx.args
    rest = list(a.command_args or [])
    if rest and rest[0] == "--":
        rest = rest[1:]
    command = a.command or (_shlex.join(rest) if rest else "")
    ready, value = "none", ""
    for kind in ("url", "port", "log"):
        if getattr(a, f"ready_{kind}"):
            ready, value = kind, getattr(a, f"ready_{kind}")
    cfg = TraceConfig(name=a.name or "trace", command=command, shell=a.shell, working_dir=a.cwd or "",
                      sources=a.source or (goal_tools(a.goal, "app") if a.goal else ["tornado-profiler", "jfr"]),
                      ready=ready, ready_value=str(value),
                      workload=a.workload or "", stop=a.stop, stop_after_s=a.duration, project=a.group or "")
    session = start_trace(Runner(ctx.sessions), discover(ctx.settings), cfg, wait=True)
    data = _session_result(ctx, session)
    ctx.out(data, f"{session.status}: session {session.id} · device: {session.target.get('label', '?')}"
            + (f"\n  {session.message}" if session.message else ""))
    if not ctx.json:
        _print_findings(data["advice"])
    return 0 if session.status == "completed" else 1


def cmd_app(ctx: Ctx) -> int:
    from .apps import check, choices, load_recipes, resolve, trace_config
    from .trace import TraceConfig, start_trace
    a = ctx.args
    recipes = load_recipes(ctx.sessions.root)
    if a.action == "list":
        rows = []
        for r in recipes.values():
            values = resolve(r)
            rows.append({**r.to_dict(values), "problems": check(r, values),
                         "choices": {s.id: choices(s) for s in r.settings if s.kind == "file"}})
        ctx.out({"apps": rows}, "\n".join(
            f"{x['id']:<10} {x['name']:<10} depths: {', '.join(d['id'] for d in x['depths'])}"
            + (f"\n           ! {' '.join(x['problems'])}" if x["problems"] else "") for x in rows))
        return 0
    if not a.app or a.app not in recipes:
        raise ValueError(f"Choose an app: {', '.join(recipes)}")
    values = {}
    for item in a.set or []:
        key, sep, value = item.partition("=")
        if not sep:
            raise ValueError(f"--set expects KEY=VALUE, not {item!r}")
        values[key] = value
    env = discover(ctx.settings)
    cfg = trace_config(recipes[a.app], a.depth, values, env, name=a.name or "")
    session = start_trace(Runner(ctx.sessions), env, TraceConfig.from_dict(cfg), wait=True)
    data = _session_result(ctx, session)
    app = session.summaries.get("app", {})
    lines = [f"{session.status}: session {session.id} · {session.target.get('label', '?')}"]
    if session.message:
        lines.append(f"  {session.message}")
    for row in (app.get("metrics") or {}).get("rows", []):
        lines.append(f"  {row['metric']:<28} {row['value'] or 0:>10.2f} {row['unit']:<6} {row['detail']}")
    for ph in (app.get("steps") or {}).get("phases", []):
        lines.append(f"  {ph['phase']:<10} {ph['steps']:>5} steps · first {ph['first_ns'] / 1e6:.1f} ms · "
                     f"median {ph['median_ns'] / 1e6:.2f} ms · p90 {ph['p90_ns'] / 1e6:.2f} ms (device time)")
    ctx.out(data, "\n".join(lines))
    if not ctx.json:
        _print_findings(data["advice"])
    return 0 if session.status == "completed" else 1


def cmd_collect(ctx: Ctx) -> int:
    from .trace import finish_collect, prepare_collect
    a = ctx.args
    runner = Runner(ctx.sessions)
    env = discover(ctx.settings)
    if a.action == "prepare":
        sources = a.source or (goal_tools(a.goal, "app") if a.goal else ["tornado-profiler", "jfr"])
        session, how = prepare_collect(runner, env, a.target or "collect", sources)
        text = (f"Session {session.id} is waiting. Start your application with these JVM settings:\n\n"
                f"  {how['posix_shell']}\n\n(PowerShell: {how['powershell']})\n(IDE VM options: {how['jvm_options']})\n")
        if how["needs_output"]:
            text += f"\nSend the application's output to: {how['output_file']}\n"
        text += f"\nWhen the application has stopped: tornado-perf collect finish {session.id}"
        ctx.out({"session": session.to_dict(), "instructions": how}, text)
        return 0
    session = finish_collect(runner, env, a.target)
    data = _session_result(ctx, session)
    ctx.out(data, f"{session.status}: session {session.id}" + (f"\n  {session.message}" if session.message else ""))
    if not ctx.json:
        _print_findings(data["advice"])
    return 0 if session.status == "completed" else 1


def cmd_jvms(ctx: Ctx) -> int:
    from .attach import jvm_command, list_jvms
    if ctx.args.command_of:
        info = jvm_command(discover(ctx.settings), ctx.args.command_of)
        ctx.out({"command": info}, info["command"] + "".join(f"\n# {n}" for n in info["notes"])
                + (f"\n# working directory: {info['working_dir']}" if info["working_dir"] else ""))
        return 0
    procs = list_jvms(discover(ctx.settings))
    ctx.out({"jvms": [p.to_dict() for p in procs]},
            "\n".join(f"{p.pid:>8}  {'[TornadoVM] ' if p.tornado else ''}{p.main}" for p in procs) or "No JVMs found.")
    return 0


def cmd_attach(ctx: Ctx) -> int:
    from .attach import list_jvms, run_attach
    env = discover(ctx.settings)
    main = next((p.main for p in list_jvms(env) if p.pid == ctx.args.pid), "")
    if not main:
        raise ValueError(f"No JVM with pid {ctx.args.pid} (see `tornado-perf jvms`).")
    session = run_attach(Runner(ctx.sessions), env, ctx.args.pid, main, _tools(ctx.args, "jvm", env, []),
                         ctx.args.duration, wait=True)
    data = _session_result(ctx, session)
    ctx.out(data, f"{session.status}: session {session.id}" + (f"\n  {session.message}" if session.message else ""))
    if not ctx.json:
        _print_findings(data["advice"])
    return 0 if session.status == "completed" else 1


def cmd_report(ctx: Ctx) -> int:
    from .report import render_session
    out = Path(ctx.args.html)
    out.write_text(render_session(ctx.sessions, ctx.args.session), encoding="utf-8")
    ctx.out({"report": str(out)}, f"Report written to {out}")
    return 0


def cmd_gate(ctx: Ctx) -> int:
    """Run, compare with a baseline, write a report, and fail (exit 2) on a wall-time regression."""
    from .report import render_session
    a = ctx.args
    baseline = None
    if a.baseline:
        if a.baseline.endswith(".zip"):
            if Path(a.baseline).is_file():  # a missing baseline file means: first run, nothing to compare
                baseline = ctx.sessions.import_zip(Path(a.baseline), exist_ok=True)
        else:
            baseline = ctx.sessions.get(a.baseline)
    env = discover(ctx.settings)
    cfg = _app_config(a, "gate", ctx)
    if cfg.repetitions < 3 and not a.repeat:
        cfg.repetitions = 3  # a gate needs a median and the noise
    target = _target(env, a.target)
    session = Runner(ctx.sessions).start(env, cfg, target, _tools(a, "code", env, [target]), wait=True)
    if baseline is None:
        baseline = baseline_for(ctx.sessions, session)  # the pinned baseline of this project and device
    result = {"session": session.to_dict(), "baseline": baseline.id if baseline else None, "regression": False}
    code = 0 if session.status == "completed" else 1
    if baseline and code == 0:
        d = diff(baseline, session)
        result["diff"] = d
        wall = next((r for r in d["rows"] if r["metric"].startswith("Wall")), None)
        noise = max(baseline.wall_time_cv or 0, session.wall_time_cv or 0)
        if wall and wall["change"] is not None and wall["change"] > max(a.threshold, 2 * noise):
            result["regression"] = True
            code = 2
    if a.report:
        Path(a.report).write_text(render_session(ctx.sessions, session.id, baseline), encoding="utf-8")
        result["report"] = a.report
    if a.save_baseline and session.status == "completed":
        ctx.sessions.export_zip(session.id, Path(a.save_baseline))
        result["saved_baseline"] = a.save_baseline
    text = [f"{session.status}: session {session.id}"]
    if "diff" in result:
        text.append(result["diff"]["summary"])
    if result["regression"]:
        text.append(f"REGRESSION: wall time grew by more than {a.threshold:.0%} (and more than the noise).")
    elif baseline is None:
        text.append("No baseline given: nothing to compare (use --save-baseline to create one).")
    ctx.out(result, "\n".join(text))
    return code


def cmd_remote(ctx: Ctx) -> int:
    from .remote import fetch_by_id, list_remote, remote_session
    a = ctx.args
    command = ctx.settings.remote_command or "tornado-perf"
    if a.action == "list":
        sessions = list_remote(a.host, command)
        ctx.out({"host": a.host, "sessions": sessions},
                "\n".join(f"{s['id']:<48} {s['kind']:<10} {s['status']:<10} {s['name']}" for s in sessions))
        return 0
    if a.action == "fetch":
        if not a.rest:
            raise ValueError("Give the remote session id: remote HOST fetch SESSION")
        session = fetch_by_id(a.host, a.rest[0], ctx.sessions, command)
        ctx.out({"session": session.to_dict(), "folder": str(ctx.sessions.path(session.id))},
                f"Fetched {session.id} from {a.host}")
        return 0
    session, remote = remote_session(a.host, [a.action, *a.rest], ctx.sessions, command)
    data = _session_result(ctx, session)
    data["remote"] = {"host": a.host, "session": remote.get("session", {}).get("id")}
    ctx.out(data, f"{session.status}: session {session.id} (captured on {a.host}, copied to {data['folder']})")
    if not ctx.json:
        _print_findings(data["advice"])
    return 0 if session.status == "completed" else 1


def cmd_baseline(ctx: Ctx) -> int:
    a = ctx.args
    session = ctx.sessions.get(a.session)
    if a.action == "set":
        set_baseline(ctx.sessions, a.session)
        ctx.out({"baseline": a.session}, f"{a.session} is now the baseline for {session.project or session.name} "
                                         f"on {session.target.get('label', '?')}")
    elif a.action == "clear":
        clear_baseline(ctx.sessions, a.session)
        ctx.out({"baseline": None}, "Baseline cleared.")
    else:
        base = baseline_for(ctx.sessions, session)
        current = a.session if is_baseline(ctx.sessions, session) else (base.id if base else None)
        ctx.out({"baseline": current}, current or "No baseline for this project and device.")
    return 0


def cmd_goals(ctx: Ctx) -> int:
    ctx.out({"goals": [g.to_dict() for g in GOALS]},
            "\n".join(f"{g.id:<10} {g.name:<26} [{', '.join(g.targets)}]  {g.question}" for g in GOALS))
    return 0


def cmd_rerun(ctx: Ctx) -> int:
    env = discover(ctx.settings)
    session = Runner(ctx.sessions).rerun(env, ctx.args.session, wait=True, trusted=ctx.args.trust)
    _learn(ctx, [session.id, *session.children])
    data = _session_result(ctx, session)
    ctx.out(data, f"{session.status}: session {session.id}"
            + (f"\n  vs previous run: {data['diff']['summary']}" if "diff" in data else ""))
    return 0 if session.status == "completed" else 1


def cmd_advise(ctx: Ctx) -> int:
    advice = advise_session(ctx.sessions, ctx.args.session)
    if ctx.json:
        ctx.out({"advice": advice})
    else:
        _print_findings(advice)
    return 0


def cmd_diff(ctx: Ctx) -> int:
    after = ctx.sessions.get(ctx.args.after) if ctx.args.after != "latest" else None
    before = ctx.sessions.get(ctx.args.before)
    if after is None:
        candidates = [s for s in ctx.sessions.list() if s.project == before.project and s.kind == "run"
                      and s.target.get("key") == before.target.get("key") and s.id != before.id]
        if not candidates:
            raise CliError("No later run of the same project and device.", "nothing-to-compare")
        after = candidates[0]
    result = diff(before, after)
    def cell(v):
        return "-" if v is None else f"{v:,.4g}"

    lines = []
    for r in result["rows"]:
        change = "" if r["change"] is None else f"{r['change']:+.1%}"
        lines.append(f"{r['metric']:<28} {cell(r['before']):>12} → {cell(r['after']):<12} {r['unit']:<3} {change}")
    text = "\n".join(lines) + f"\n{result['summary']}"
    ctx.out({"diff": result}, text)
    if ctx.args.fail_above is not None:
        wall = next((r for r in result["rows"] if r["metric"].startswith("Wall")), None)
        if wall and wall["change"] is not None and wall["change"] > ctx.args.fail_above:
            print(f"Regression: wall time +{wall['change']:.1%} > {ctx.args.fail_above:.1%}", file=sys.stderr)
            return 2
    return 0


def cmd_import(ctx: Ctx) -> int:
    session = ctx.sessions.import_file(Path(ctx.args.file), tool=ctx.args.tool)
    ctx.out({"session": session.to_dict(), "advice": advise_session(ctx.sessions, session.id)},
            f"Imported into session {session.id}")
    return 0


def _days(text: str) -> float:
    """30, 30d, 12h, 2w -> days."""
    m = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*([dhw]?)\s*", text or "")
    if not m:
        raise argparse.ArgumentTypeError(f"{text!r}: use e.g. 30d, 12h or 2w")
    return float(m[1]) * {"": 1, "d": 1, "h": 1 / 24, "w": 7}[m[2]]


def cmd_sessions_delete(ctx: Ctx) -> int:
    from .cleanup import apply, human_bytes, plan
    a = ctx.args
    if not (a.ids or a.failed or a.older_than is not None):
        raise ValueError("Say what to delete: session ids, --failed and/or --older-than (e.g. 30d).")
    todo = plan(ctx.sessions, a.ids, failed=a.failed, older_than_days=a.older_than)
    lines = [f"{d['id']:<48} {d['status']:<10} {human_bytes(d['bytes']):>9}  {d['reason']}" for d in todo.delete]
    lines += [f"keep {k['id']:<43} {k['reason']}" for k in todo.keep]
    summary = f"{len(todo.delete)} session(s), {human_bytes(todo.bytes)}"
    if a.dry_run or not todo.delete:
        ctx.out({"dry_run": True, **todo.to_dict()}, "\n".join(lines + [f"Would delete {summary}." if todo.delete
                                                                         else "Nothing to delete."]))
        return 0
    if not a.yes:
        if ctx.json or not sys.stdin.isatty():
            raise ValueError("Add --yes to delete without asking (or --dry-run to see what would go).")
        print("\n".join(lines))
        if input(f"Delete {summary}? [y/N] ").strip().lower() not in ("y", "yes"):
            print("Nothing deleted.")
            return 1
    done = apply(ctx.sessions, todo)
    ctx.out({**todo.to_dict(), **done}, f"Deleted {summary}.")
    return 0


def cmd_sessions(ctx: Ctx) -> int:
    if ctx.args.action == "delete":
        return cmd_sessions_delete(ctx)
    if ctx.args.ids:
        raise ValueError("Session ids go with 'sessions delete'.")
    sessions = [s for s in ctx.sessions.list() if not ctx.args.project or s.project == ctx.args.project]
    ctx.out({"folder": str(ctx.sessions.root), "sessions": [{"id": s.id, "name": s.name, "kind": s.kind, "status": s.status, "project": s.project,
                           "target": s.target.get("label", ""), "wall_time_s": s.wall_time_s} for s in sessions]},
            "\n".join(f"{s.id:<48} {s.kind:<10} {s.status:<10} {s.name}" for s in sessions))
    return 0


def cmd_validate(ctx: Ctx) -> int:
    env = discover(ctx.settings)
    config = _app_config(ctx.args, "validation", ctx) if (ctx.args.app or ctx.args.project) else DEFAULT_APP
    report = validate(env, ctx.sessions, config, tools=ctx.args.tool,
                      include_unsupported=ctx.args.include_unsupported,
                      progress=(lambda *_: None) if ctx.json else print)
    json_path, md_path = write_report(report, Path(ctx.args.out))
    ctx.out({"report": report.to_dict(), "files": [str(md_path), str(json_path)]},
            f"Report written to {md_path} and {json_path}")
    return 0


def _agent_api(ctx: Ctx, wait_forever: bool = False):
    from .agent import AgentApi, Policy
    a = ctx.args
    policy = Policy.load(a.policy, default_root=str(Path.cwd()), allowed_roots=a.allow_root,
                         max_run_seconds=a.max_run_seconds, projects_only=a.projects_only or None,
                         remote_hosts=a.allow_host)
    return AgentApi(ctx.settings, policy, wait_forever=wait_forever)


def cmd_mcp(ctx: Ctx) -> int:
    """MCP server for AI agents on stdin/stdout (no network port)."""
    from .agent.mcp import serve_stdio
    return serve_stdio(_agent_api(ctx))


def cmd_agent(ctx: Ctx) -> int:
    """The agent API's tools from the command line: one call, waits until a started run has finished."""
    from .agent import AGENT_API_VERSION, AgentError, tool_definitions
    from .agent.api import trim
    a = ctx.args
    if a.action == "tools":
        tools = tool_definitions()
        ctx.out({"agent_api": AGENT_API_VERSION, "tools": tools},
                "\n".join(f"{t['name']:<14} {t['description']}" for t in tools))
        return 0
    if not a.tool:
        raise ValueError("Name the tool: tornado-perf agent call TOOL '{...}' (see `tornado-perf agent tools`).")
    try:
        arguments = json.loads(a.arguments) if a.arguments else {}
    except json.JSONDecodeError as exc:
        raise ValueError("The arguments are not one JSON object (see `tornado-perf agent tools` for each tool's arguments).") from exc
    if not isinstance(arguments, dict):
        raise ValueError("The arguments are not one JSON object (see `tornado-perf agent tools` for each tool's arguments).")
    api = _agent_api(ctx, wait_forever=True)
    try:
        result = api.call(a.tool, arguments)
    except AgentError as exc:
        detail = exc.to_dict()
        if ctx.json:
            print(json.dumps({"contract": CONTRACT_VERSION, "error": exc.message, "error_code": exc.code,
                              "error_detail": detail}, indent=2))
        else:
            print(f"error [{exc.code}]: {exc.message}" + (f"\n  {exc.hint}" if exc.hint else ""), file=sys.stderr)
        return 1
    finally:
        api.shutdown()
    result = trim(result, api.policy.max_output_chars) if not a.full else result
    ctx.out(result, json.dumps(result, indent=2, default=str))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="tornado-perf", description="TornadoVM Performance Toolkit")
    parser.add_argument("--settings", type=Path, help="settings.json to use (default: per-user settings)")
    parser.add_argument("--tornado-sdk", help="TornadoVM SDK folder (overrides settings and TORNADO_SDK)")
    parser.add_argument("--json", action="store_true", help="print a JSON document instead of text")
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("system", help="show hardware, TornadoVM devices and tool availability")
    p.set_defaults(func=cmd_system)

    p = sub.add_parser("project", help="create, list or show projects")
    p.add_argument("action", choices=["create", "list", "show"])
    p.add_argument("path", nargs="?", help="create: Maven/Gradle folder, JAR or classes folder; show: project id")
    p.add_argument("--name")
    p.add_argument("--no-build-tool", action="store_true", help="do not call Maven/Gradle to get the classpath")
    p.set_defaults(func=cmd_project)

    def app_args(p):
        p.add_argument("--project", help="use the application setup of this project")
        p.add_argument("--goal", help="what to find out (see `tornado-perf goals`); decides the tools")
        p.add_argument("--tool", action="append", help="tool id (repeatable); overrides --goal")
        p.add_argument("--task", action="append", help="graph.task to place on the target device (repeatable)")
        p.add_argument("--jvm", action="append", help="extra JVM option (repeatable)")
        p.add_argument("--repeat", type=int, help="measured launches (median wall time)")
        p.add_argument("--max-repeat", type=int, metavar="N", help="keep launching, up to N measured launches, "
                                                                     "until the mean wall time is known within 1%%")
        p.add_argument("--warmup", type=int, help="warm-up launches before measuring")
        p.add_argument("--positional", action="store_true", help="pass app arguments positionally, not --params")
        p.add_argument("--combine", action="store_true", help="run vendor tools in the same launch")
        p.add_argument("--tool-option", action="append", metavar="TOOL.KEY=VALUE",
                       help="a profiling tool's option (repeatable), e.g. jfr.settings=profile")
        p.add_argument("--launcher", choices=["tornado", "java", "plain"],
                       help="tornado: the TornadoVM launcher (default); java: plain java + TornadoVM's JVM flags; "
                            "plain: plain java without TornadoVM (Java profiling, target java)")
        p.add_argument("--baseline-arg", action="append", help="extra app argument for the plain-Java run "
                                                                "(repeatable), e.g. --baseline-arg=--sequential")
        p.add_argument("--jmh", metavar="JAR", help="run JMH benchmarks from this JAR; JMH options after --")
        p.add_argument("app", nargs=argparse.REMAINDER, help="-- File.java|File.class ARGS | -cp CP MAIN ARGS | -jar JAR ARGS | -m MODULE ARGS")

    p = sub.add_parser("run", help="run the application on one target")
    p.add_argument("--target", required=True, help="target key from `system`, e.g. ptx:0:0 or java")
    app_args(p)
    p.set_defaults(func=cmd_run)

    p = sub.add_parser("compare", help="run the application on several targets and compare")
    p.add_argument("--target", action="append", required=True)
    app_args(p)
    p.set_defaults(func=cmd_compare)

    p = sub.add_parser("sweep", help="run over a list of input sizes or parameter values (and devices)")
    p.add_argument("--target", action="append", required=True)
    p.add_argument("--param", default="size", help="placeholder name in the app arguments ({size}), or a label")
    p.add_argument("--values", required=True, help="comma/space separated, or a range like 128..4096x2")
    p.add_argument("--where", choices=["arg", "jvm", "setting"], default="arg")
    p.add_argument("--template", help="jvm: option with {value}; setting: warmup_runs or repetitions")
    app_args(p)
    p.set_defaults(func=cmd_sweep)

    p = sub.add_parser("app", help="profile a known application (jitLLM, ...) with its recipe")
    p.add_argument("action", choices=["list", "record"])
    p.add_argument("app", nargs="?", help="app id (see `tornado-perf app list`)")
    p.add_argument("--depth", default="overview", help="overview | detailed | java (see the recipe)")
    p.add_argument("--set", action="append", metavar="KEY=VALUE", help="a recipe setting, e.g. model=~/models/x.gguf")
    p.add_argument("--name", help="session name (default: the app's name)")
    p.set_defaults(func=cmd_app)

    p = sub.add_parser("trace", help="run YOUR start command with TornadoVM's profiler injected, collect a session")
    p.add_argument("--name", help="name of the trace (traces with the same name form a history)")
    p.add_argument("--command", help="the start command as one string (or give it after --)")
    p.add_argument("--shell", action="store_true", help="run the command through the shell (pipes, &&)")
    p.add_argument("--cwd", help="working directory")
    p.add_argument("--goal", help="what to find out (see `tornado-perf goals`); decides the sources")
    p.add_argument("--source", action="append", choices=["tornado-profiler", "tornado-bytecodes", "tornado-kernels",
                                                         "jfr"], help="what to record (overrides --goal; default: "
                                                                      "profiler + JFR)")
    p.add_argument("--ready-url", help="ready when this URL answers")
    p.add_argument("--ready-port", help="ready when this port accepts connections ([host:]port)")
    p.add_argument("--ready-log", help="ready when this text/regex appears in the output")
    p.add_argument("--workload", help="command to run once ready (through the shell)")
    p.add_argument("--stop", choices=["exit", "after-workload", "after-time", "manual"], default="exit")
    p.add_argument("--duration", type=float, default=60.0, help="seconds after ready, for --stop after-time")
    p.add_argument("--group", help="group traces under this id for history (default: from the name)")
    p.add_argument("command_args", nargs=argparse.REMAINDER, help="-- YOUR START COMMAND")
    p.set_defaults(func=cmd_trace)

    p = sub.add_parser("collect", help="for apps started elsewhere: prepare settings, then collect the files")
    p.add_argument("action", choices=["prepare", "finish"])
    p.add_argument("target", nargs="?", help="prepare: a name; finish: the session id")
    p.add_argument("--goal", help="what to find out (see `tornado-perf goals`)")
    p.add_argument("--source", action="append", choices=["tornado-profiler", "tornado-bytecodes", "tornado-kernels",
                                                         "jfr"])
    p.set_defaults(func=cmd_collect)

    p = sub.add_parser("jvms", help="list running JVMs (for attach), or print the start command of one")
    p.add_argument("--command-of", type=int, metavar="PID", help="print a runnable start command for this JVM "
                                                                 "(to paste into trace)")
    p.set_defaults(func=cmd_jvms)

    p = sub.add_parser("attach", help="record a running JVM with JFR and/or async-profiler")
    p.add_argument("--pid", type=int, required=True)
    p.add_argument("--goal", help="quick or java (see `tornado-perf goals`)")
    p.add_argument("--tool", action="append", choices=["jfr", "async-profiler"])
    p.add_argument("--duration", type=float, default=30.0, help="seconds to record")
    p.set_defaults(func=cmd_attach)

    p = sub.add_parser("report", help="write a self-contained HTML report of a session")
    p.add_argument("session")
    p.add_argument("--html", required=True)
    p.set_defaults(func=cmd_report)

    p = sub.add_parser("gate", help="CI: run, compare with a baseline, fail with exit code 2 on regression")
    p.add_argument("--target", required=True)
    p.add_argument("--baseline", help="baseline session id or exported session .zip")
    p.add_argument("--threshold", type=float, default=0.05, help="allowed wall-time growth (fraction)")
    p.add_argument("--report", help="write an HTML report here")
    p.add_argument("--save-baseline", help="export this run as a .zip to use as the next baseline")
    app_args(p)
    p.set_defaults(func=cmd_gate)

    p = sub.add_parser("remote", help="run on a remote GPU server over SSH and copy the session here")
    p.add_argument("host", help="ssh destination, e.g. me@gpu-server (uses your ssh config and keys)")
    p.add_argument("action", help="run | compare | sweep | attach | validate | list | fetch")
    p.add_argument("rest", nargs=argparse.REMAINDER, help="arguments for the remote tornado-perf command")
    p.set_defaults(func=cmd_remote)

    p = sub.add_parser("baseline", help="pin a session as the reference for its project/trace and device")
    p.add_argument("action", choices=["set", "clear", "show"])
    p.add_argument("session")
    p.set_defaults(func=cmd_baseline)

    p = sub.add_parser("goals", help="list the goals (what to find out) and where they apply")
    p.set_defaults(func=cmd_goals)

    p = sub.add_parser("rerun", help="run a session again with the same setup and compare with it")
    p.add_argument("session")
    p.add_argument("--trust", action="store_true",
                   help="re-run a session recorded elsewhere (imported zip, fetched from a server); without it "
                        "its command is shown and nothing runs")
    p.set_defaults(func=cmd_rerun)

    p = sub.add_parser("advise", help="optimization findings for a session")
    p.add_argument("session")
    p.set_defaults(func=cmd_advise)

    p = sub.add_parser("diff", help="before/after comparison of two runs")
    p.add_argument("before")
    p.add_argument("after", help="session id, or 'latest' for the newest run of the same project and device")
    p.add_argument("--fail-above", type=float, help="exit with code 2 if wall time grows by more than this "
                                                    "fraction (e.g. 0.05), for CI regression checks")
    p.set_defaults(func=cmd_diff)

    p = sub.add_parser("import", help="import a profiler output file into a new session")
    p.add_argument("file")
    p.add_argument("--tool", help="tool that produced the file (auto-detected when omitted)")
    p.set_defaults(func=cmd_import)

    p = sub.add_parser("sessions", help="list sessions, or delete them (sessions delete ...)",
                       description="tornado-perf sessions [--project ID]  |  tornado-perf sessions delete "
                                   "[ID ...] [--failed] [--older-than 30d] [--dry-run] [--yes]")
    p.add_argument("action", nargs="?", choices=["list", "delete"], default="list")
    p.add_argument("ids", nargs="*", metavar="ID", help="delete: these sessions (a comparison or sweep with its runs)")
    p.add_argument("--project")
    p.add_argument("--failed", action="store_true", help="delete: failed and cancelled sessions")
    p.add_argument("--older-than", type=_days, metavar="AGE", help="delete: sessions older than AGE (30d, 12h, 2w)")
    p.add_argument("--dry-run", action="store_true", help="delete: show what would go, delete nothing")
    p.add_argument("--yes", "-y", action="store_true", help="delete: do not ask")
    p.set_defaults(func=cmd_sessions)

    p = sub.add_parser("validate", help="Phase 0: check every tool/target combination on this machine")
    p.add_argument("--out", default="validation", help="folder for the report")
    p.add_argument("--include-unsupported", action="store_true", help="also try combinations the matrix rejects")
    app_args(p)
    p.set_defaults(func=cmd_validate)

    def agent_policy_args(p):
        p.add_argument("--policy", help="agent policy file (.toml or .json; see docs/AGENT_API.md)")
        p.add_argument("--allow-root", action="append", metavar="DIR",
                       help="allow programs given by path under this folder (repeatable); default: the current "
                            "folder")
        p.add_argument("--projects-only", action="store_true",
                       help="run only registered projects and sessions recorded here, no programs given by path")
        p.add_argument("--allow-host", action="append", metavar="HOST",
                       help="let the agent run on this ssh destination (repeatable; see `tornado-perf remote`)")
        p.add_argument("--max-run-seconds", type=float, help="time limit per launch of the program")

    p = sub.add_parser("mcp", help="agent API: Model Context Protocol server on stdin/stdout (for AI agents)")
    agent_policy_args(p)
    p.set_defaults(func=cmd_mcp)

    p = sub.add_parser("agent", help="agent API from the command line: list the tools, or call one")
    p.add_argument("action", choices=["tools", "call"])
    p.add_argument("tool", nargs="?", help="call: the tool name")
    p.add_argument("arguments", nargs="?", help="call: the arguments as one JSON object")
    p.add_argument("--full", action="store_true", help="do not trim long results")
    agent_policy_args(p)
    p.set_defaults(func=cmd_agent)

    args = parser.parse_args(argv)
    settings = Settings.load(args.settings)
    if args.tornado_sdk:
        settings.tornado_sdk = args.tornado_sdk
    if args.command != "mcp":  # the MCP server handles its own end
        _stop_on_signals()
    try:
        return args.func(Ctx(args, settings))
    except (ValueError, FileNotFoundError) as exc:
        return _error(args, *_described(exc))
    except KeyboardInterrupt:
        from .runner import Runner
        stopped = Runner.cancel_all()
        return _error(args, "Interrupted" + (f": stopped {stopped} running session(s) and their programs."
                                             if stopped else "."), "interrupted")


def _error(args, message: str, code: str) -> int:
    if args.json:
        print(json.dumps({"contract": CONTRACT_VERSION, "error": message, "error_code": code}))
    else:
        print(f"error: {message}", file=sys.stderr)
    return 1


def _described(exc: Exception) -> tuple[str, str]:
    """(message, error_code) for an error, in words rather than errno texts."""
    from .runner import UntrustedRerun
    if isinstance(exc, CliError):
        return str(exc), exc.code
    if isinstance(exc, UntrustedRerun):
        return str(exc), "untrusted-session"
    if isinstance(exc, FileNotFoundError) and exc.filename:
        path = Path(exc.filename)
        if path.name == "session.json":
            return f"No session {path.parent.name!r}; see `tornado-perf sessions`.", "unknown-session"
        if path.suffix == ".json" and path.parent.name == "projects":
            return f"No project {path.stem!r}; see `tornado-perf project list`.", "unknown-project"
        return f"File not found: {exc.filename}", "file-not-found"
    text = str(exc)
    if text.startswith("Unknown goal"):
        return text, "unknown-goal"
    if "needs `tornado-perf" in text:
        return text, "goal-needs-command"
    return text, "error"


def _stop_on_signals() -> None:
    """Terminated (SIGTERM, SIGHUP) like Ctrl-C: the running sessions are cancelled, which stops the
    programs they started (in their own process groups, so they would otherwise keep running)."""
    import signal
    import threading
    if threading.current_thread() is not threading.main_thread():
        return

    def interrupt(*_):
        raise KeyboardInterrupt

    for name in ("SIGTERM", "SIGHUP"):
        if hasattr(signal, name):
            try:
                signal.signal(getattr(signal, name), interrupt)
            except (ValueError, OSError):
                pass


if __name__ == "__main__":
    sys.exit(main())
