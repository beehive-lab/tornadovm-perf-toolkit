# SPDX-License-Identifier: Apache-2.0
"""Build the ``tornado-perf`` command line for a profile configured in the app ("Copy as command"),
so the same profile can run in a terminal, a script, CI or an IDE plugin."""
from __future__ import annotations

import shlex
import subprocess
import sys

IS_WINDOWS = sys.platform.startswith("win")


def _join(argv: list[str]) -> str:
    return subprocess.list2cmdline(argv) if IS_WINDOWS else shlex.join(argv)


def code_args(mode: str, cfg: dict, targets: list[str], goal: str = "", tools: list[str] | None = None,
              sweep: dict | None = None) -> list[str]:
    """Arguments after ``tornado-perf`` for Java code: run / compare / sweep."""
    command = {"run": "run", "compare": "compare", "sweep": "sweep"}[mode]
    args = [command]
    for t in targets:
        args += ["--target", t]
    if goal and goal != "custom":
        args += ["--goal", goal]
    for tool in (tools or []) if (not goal or goal == "custom") else []:
        args += ["--tool", tool]
    if sweep:
        args += ["--param", sweep.get("parameter") or "size", "--values", str(sweep.get("values", ""))]
        if sweep.get("where", "arg") != "arg":
            args += ["--where", sweep["where"], "--template", sweep.get("template", "")]
    for task in cfg.get("device_tasks") or []:
        args += ["--task", task]
    for opt in cfg.get("jvm_options") or []:
        args += [f"--jvm={opt}"]
    if int(cfg.get("repetitions") or 1) > 1:
        args += ["--repeat", str(cfg["repetitions"])]
    if int(cfg.get("max_repetitions") or 0) > int(cfg.get("repetitions") or 1):
        args += ["--max-repeat", str(cfg["max_repetitions"])]
    if int(cfg.get("warmup_runs") or 0) > 0:
        args += ["--warmup", str(cfg["warmup_runs"])]
    if cfg.get("args_style") == "positional":
        args.append("--positional")
    if cfg.get("launcher") in ("java", "plain"):
        args += ["--launcher", cfg["launcher"]]
    if cfg.get("combine_passes"):
        args.append("--combine")
    if cfg.get("tool_options"):
        from .tool_options import to_arguments
        args += to_arguments(cfg["tool_options"])
    for arg in cfg.get("baseline_args") or []:
        args.append(f"--baseline-arg={arg}")
    if cfg.get("project"):
        return args + ["--project", cfg["project"]]  # the project's saved application setup
    if cfg.get("mode") == "jmh":
        return args + ["--jmh", cfg.get("jar", ""), "--", *(cfg.get("jmh_args") or [])]
    app: list[str] = []
    if cfg.get("mode") == "file":
        return args + ["--", cfg.get("java_file", ""), *(cfg.get("app_args") or [])]
    if cfg.get("mode") == "jar":
        app = ["-jar", cfg.get("jar", "")]
    elif cfg.get("mode") == "module":
        app = ["-m", cfg.get("module", "")]
    else:
        if cfg.get("classpath"):
            app = ["-cp", cfg["classpath"]]
        app.append(cfg.get("main_class", ""))
    return args + ["--", *app, *(cfg.get("app_args") or [])]


def app_args(trace: dict, goal: str = "", sources: list[str] | None = None) -> list[str]:
    args = ["trace", "--name", trace.get("name") or "trace"]
    if goal and goal != "custom":
        args += ["--goal", goal]
    else:
        for s in sources or trace.get("sources") or []:
            args += ["--source", s]
    if trace.get("working_dir"):
        args += ["--cwd", trace["working_dir"]]
    if trace.get("shell"):
        args.append("--shell")
    ready = trace.get("ready", "none")
    if ready in ("url", "port", "log"):
        args += [f"--ready-{ready}", str(trace.get("ready_value", ""))]
    if trace.get("workload"):
        args += ["--workload", trace["workload"]]
    if trace.get("stop", "exit") != "exit":
        args += ["--stop", trace["stop"]]
        if trace["stop"] == "after-time":
            args += ["--duration", str(trace.get("stop_after_s", 60))]
    return args + ["--command", trace.get("command", "")]


def jvm_args(pid: int, goal: str = "", tools: list[str] | None = None, duration: float = 30) -> list[str]:
    args = ["attach", "--pid", str(pid), "--duration", str(int(duration))]
    if goal and goal != "custom":
        return args + ["--goal", goal]
    for t in tools or []:
        args += ["--tool", t]
    return args


def command_line(args: list[str], host: str = "") -> str:
    """The full command: local, or through ``remote HOST`` for a GPU server."""
    return _join(["tornado-perf", *(["remote", host] if host else []), *args])
