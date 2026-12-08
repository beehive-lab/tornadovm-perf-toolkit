# SPDX-License-Identifier: Apache-2.0
"""Build command lines and run the application under the selected tools.

Each run is split into *passes* (application launches). By default:
  pass 1: TornadoVM sources (profiler, bytecodes) + JVM agents (JFR, async-profiler)
  pass N: one pass per vendor profiler that launches the application (Nsight, VTune, ...)
so that vendor-tool overhead does not distort the TornadoVM numbers. ``combine_passes``
merges everything into a single launch (at most one wrapping tool).
"""
from __future__ import annotations

import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import weakref
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Callable

from .env.command import stop_tree
from .env.tornado_probe import launcher_env, strip_ansi
from .adapters import ADAPTERS, Artifact, RunContext
from .compat import evaluate
from .discovery import Environment
from .models import Target
from .sessions import CANCELLED, COMPLETED, FAILED, PENDING, RUNNING, RunConfig, Session, SessionStore

IS_WINDOWS = sys.platform.startswith("win")


@dataclass
class Pass:
    tools: list[str]
    wrapper: str = ""  # id of the wrapping vendor tool, if any


def plan_passes(tools: list[str], combine: bool = False) -> list[Pass]:
    inline = [t for t in tools if not ADAPTERS[t].wraps]
    wrappers = [t for t in tools if ADAPTERS[t].wraps]
    if combine:
        if len(wrappers) > 1:
            raise ValueError("Only one vendor profiler can wrap a single launch; disable 'combine' or pick one.")
        return [Pass(tools=inline + wrappers, wrapper=wrappers[0] if wrappers else "")]
    passes = [Pass(tools=inline)] if inline or not wrappers else []
    passes += [Pass(tools=[w], wrapper=w) for w in wrappers]
    return passes or [Pass(tools=[])]


def check_tools(env: Environment, target: Target, tools: list[str]) -> list[str]:
    """Problems that prevent running ``tools`` on ``target`` (empty list = OK)."""
    problems = []
    for tool in tools:
        if tool not in ADAPTERS:
            problems.append(f"Unknown tool: {tool}")
            continue
        status = env.tools.get(tool)
        if not status or not status.installed:
            problems.append(f"{ADAPTERS[tool].name} is not installed.")
        support = evaluate(tool, target, env.hardware.os, env.hardware.cpu_vendor)
        if support.status == "unsupported":
            problems.append(f"{ADAPTERS[tool].name} cannot profile {target.label}: {support.reason}")
    if target.backend != "java" and not env.tornado.found:
        problems.append("TornadoVM is not installed.")
    return problems


def _args(config: RunConfig, target: Target, baseline: bool) -> list[str]:
    args = [a.replace("{device}", target.device_id) for a in config.app_args]
    if baseline:
        args += config.baseline_args
    return args


def build_command(config: RunConfig, target: Target, launcher: list[str], tornado_flags: list[str],
                  jvm_options: list[str], java: str = "", tornado_java_flags: list[str] | None = None,
                  jmh_result: str = "") -> list[str]:
    """Application command line for one pass (without any wrapping vendor tool)."""
    baseline = target.backend == "java"
    jvm = list(config.jvm_options) + jvm_options
    if not baseline:
        jvm += [f"-D{task}.device={target.device_id}" for task in config.device_tasks]
    else:
        tornado_flags = []  # the baseline runs without TornadoVM instrumentation
    args = _args(config, target, baseline)
    if config.mode == "command":
        text = (config.command.replace("{tornado_flags}", " ".join(shlex.quote(f) for f in tornado_flags))
                .replace("{jvm_options}", " ".join(shlex.quote(o) for o in jvm))
                .replace("{device}", target.device_id)
                .replace("{args}", " ".join(shlex.quote(a) for a in args)))
        return shlex.split(text, posix=not IS_WINDOWS)
    if config.launcher == "plain":
        # Java profiling of an ordinary Java program: plain java, no TornadoVM at all.
        from .launch import build_java_command
        if target.backend != "java":
            raise ValueError("Plain java runs without TornadoVM: choose the plain-Java target.")
        return build_java_command(config, java, [], jvm, [], args, jmh_result)
    if config.launcher == "java" or config.mode == "jmh":
        from .launch import build_java_command
        return build_java_command(config, java, tornado_java_flags or [], jvm, tornado_flags, args, jmh_result)
    if not launcher:
        raise ValueError("TornadoVM launcher not found.")
    command = [*launcher, *tornado_flags]
    if jvm:
        # "--jvm=VALUE": the launcher's argparse reads "--jvm -Xmx8g ..." as a missing value
        command.append("--jvm=" + " ".join(jvm))
    if config.mode == "jar":
        command += ["-jar", config.jar]
    elif config.mode == "module":
        command += ["-m", config.module]
    else:
        if config.classpath:
            command += ["-cp", config.classpath]
        command.append(config.main_class)
    if args:
        command += ["--params=" + " ".join(args)] if config.args_style == "params" else args
    return command


INJECTING_ENV = {"LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
                 "JDK_JAVA_OPTIONS", "CLASSPATH", "PYTHONPATH", "PYTHONSTARTUP", "BASH_ENV", "ENV", "PATH"}
# what a re-run executes, shown before re-running a session recorded elsewhere
RUN_FIELDS = ("mode", "launcher", "command", "shell", "workload", "ready", "java_file", "jar", "classpath",
              "main_class", "module", "app_args", "jvm_options", "baseline_args", "working_dir", "env", "jmh_args")


class UntrustedRerun(ValueError):
    """Re-running a session recorded elsewhere needs the user's confirmation."""

    def __init__(self, preview: dict):
        self.preview = preview
        super().__init__(f"{preview['session']} was recorded elsewhere ({preview['origin']}). Its command:\n"
                         + preview["text"] + "\nRe-run it only if you trust it (CLI: --trust).")


def rerun_preview(session: "Session") -> dict:
    """What re-running this session would execute, in words for a confirmation."""
    cfg = session.config or {}
    shown = {k: cfg[k] for k in RUN_FIELDS if cfg.get(k) not in (None, "", [], {})}
    text = "\n".join(f"  {k}: {' '.join(map(str, v)) if isinstance(v, list) else v}" for k, v in shown.items())
    dropped = sorted(k for k in (cfg.get("env") or {}) if k.upper() in INJECTING_ENV or k.upper().startswith("DYLD_"))
    if dropped:
        text += f"\n  (not passed on: {', '.join(dropped)})"
    return {"session": session.id, "origin": session.origin, "config": shown, "text": text or "  (none)"}


@dataclass
class RunHandle:
    session_id: str
    thread: threading.Thread | None = None
    process: subprocess.Popen | None = None
    cancelled: bool = False
    stop_requested: bool = False  # trace: stop the application cleanly and collect
    child: "RunHandle | None" = None  # comparison: the run currently in progress
    log: list[str] = field(default_factory=list)  # recent output lines for the UI

    def cancel(self) -> None:
        self.cancelled = True
        if self.child:
            self.child.cancel()
        proc = self.process
        if proc and proc.poll() is None:
            stop_tree(proc)


def usable_tools(env: Environment, tools: list[str], target: Target) -> list[str]:
    """The tools of ``tools`` that are installed and work with this device here."""
    return [t for t in tools if t in ADAPTERS and env.tools.get(t) and env.tools[t].installed
            and evaluate(t, target, env.hardware.os, env.hardware.cpu_vendor).status != "unsupported"]


class Runner:
    """Runs sessions in background threads; one handle per running session."""

    _all: "weakref.WeakSet[Runner]" = weakref.WeakSet()

    def __init__(self, store: SessionStore, on_update: Callable[[Session], None] | None = None):
        self.store = store
        self.on_update = on_update or (lambda s: None)
        self.handles: dict[str, RunHandle] = {}
        self._gpu_samplers: dict = {}  # session id -> env.gpu_state.GpuSampler while it runs
        Runner._all.add(self)

    @classmethod
    def cancel_all(cls, timeout: float = 15.0) -> int:
        """Cancel every running session of every runner in this process (the process is ending) and
        wait for them to be saved as cancelled. Returns the number of sessions cancelled."""
        runners = list(cls._all)
        handles = [h for r in runners for h in list(r.handles.values())]
        for h in handles:
            h.cancel()
        # Wait until each session is saved: a runner drops a handle right after saving its session.
        # (Not Thread.join: before Python 3.12 an interrupted join can leave a running thread marked
        # as stopped, so a later join returns at once.)
        deadline = time.time() + timeout
        while time.time() < deadline and any(h.session_id in r.handles for r in runners for h in handles):
            time.sleep(0.05)
        return len({h.session_id for h in handles})

    def start(self, env: Environment, config: RunConfig, target: Target, tools: list[str],
              wait: bool = False) -> Session:
        if config.mode == "jmh" and "jmh" not in tools:
            tools = [*tools, "jmh"]
        from .launch import check_main_class, prepare_java_file
        launch = prepare_java_file(config, env)  # a .java/.class file -> classpath + main class
        problems = check_main_class(launch) + check_tools(env, target, tools)
        if problems:
            raise ValueError("\n".join(problems))
        passes = plan_passes(tools, config.combine_passes)
        session = self.store.create(f"{config.name} · {target.label}", kind="run", target=target.to_dict(),
                                    tools=list(tools), config=_config_dict(config),  # as given: re-run recompiles
                                    environment=_snapshot(env, tools), project=config.project)
        handle = RunHandle(session.id)
        self.handles[session.id] = handle
        handle.thread = threading.Thread(target=self._run, args=(handle, session, env, launch, target, passes),
                                         daemon=True, name=f"run-{session.id}")
        handle.thread.start()
        if wait:
            handle.thread.join()
            return self.store.get(session.id)
        return session

    def start_comparison(self, env: Environment, config: RunConfig, targets: list[Target], tools: list[str],
                         wait: bool = False) -> Session:
        """Run the same application on several targets, one after the other.

        Each target gets the requested tools it supports (partial support included); the
        plain-Java baseline only gets JVM-level tools.
        """
        plan = []
        for target in targets:
            usable = usable_tools(env, tools, target)
            if "tornado-profiler" not in usable and target.backend != "java" and env.tools.get(
                    "tornado-profiler", None) and env.tools["tornado-profiler"].installed:
                usable.insert(0, "tornado-profiler")  # the comparison needs the TornadoVM breakdown
            plan.append((config, target, usable))
        parent = self.store.create(f"{config.name} · comparison", kind="comparison", config=_config_dict(config),
                                   environment=_snapshot(env, tools), tools=list(tools),
                                   status=RUNNING, project=config.project)
        return self._run_group(env, parent, plan, wait)

    def start_sweep(self, env: Environment, config: RunConfig, targets: list[Target], tools: list[str],
                    spec, wait: bool = False) -> Session:
        """Run every (value, target) combination of a sweep, one after the other."""
        plan = []
        for value in spec.values:
            for target in targets:
                usable = usable_tools(env, tools, target)
                plan.append((spec.apply(config, value, target), target, usable))
        parent_config = {**_config_dict(config), "sweep": spec.to_dict()}
        parent = self.store.create(f"{config.name} · {spec.parameter} sweep", kind="sweep", config=parent_config,
                                   environment=_snapshot(env, tools), tools=list(tools), status=RUNNING,
                                   project=config.project)
        return self._run_group(env, parent, plan, wait)

    def _run_group(self, env: Environment, parent: Session, plan: list, wait: bool) -> Session:
        """Run (config, target, tools) items one after the other as children of ``parent``."""
        handle = RunHandle(parent.id)
        self.handles[parent.id] = handle

        def work():
            try:
                for cfg, target, usable in plan:
                    if handle.cancelled:
                        break
                    try:
                        child = self.start(env, cfg, target, usable)
                    except ValueError as exc:
                        parent.message += f"{target.label}: {exc}\n"
                        continue
                    child_handle = self.handles.get(child.id)
                    if child_handle and child_handle.thread:
                        handle.child = child_handle
                        child_handle.thread.join()
                        handle.child = None
                    child = self.store.get(child.id)
                    child.parent = parent.id
                    self.store.save(child)
                    parent.children.append(child.id)
                    self._save(parent)
                # nothing ran (every item failed to start): the group failed, with the reasons
                parent.status = CANCELLED if handle.cancelled else COMPLETED if parent.children else FAILED
            except Exception as exc:
                parent.status, parent.message = FAILED, str(exc)
            finally:
                self._save(parent)
                self.handles.pop(parent.id, None)

        handle.thread = threading.Thread(target=work, daemon=True, name=f"group-{parent.id}")
        handle.thread.start()
        if wait:
            handle.thread.join()
            return self.store.get(parent.id)
        return parent

    def rerun(self, env: Environment, session_id: str, overrides: dict | None = None, wait: bool = False,
              trusted: bool = False) -> Session:
        """Run a session again with the same application, target(s) and tools (optionally changed).

        A session recorded elsewhere (imported zip, fetched from a server) carries someone
        else's command line: it is re-run only with ``trusted`` (the user saw
        :func:`rerun_preview`), and without environment variables that inject code."""
        old = self.store.get(session_id)
        if old.origin and not trusted:
            raise UntrustedRerun(rerun_preview(old))
        if old.origin:
            old.config = {**old.config, "env": {k: v for k, v in (old.config.get("env") or {}).items()
                                                if k.upper() not in INJECTING_ENV and not k.upper().startswith("DYLD_")}}
        if old.kind == "trace":
            from .trace import TraceConfig, start_trace
            if old.config.get("collect") is not None and "command" not in old.config:
                raise ValueError("This trace was collected from an application started elsewhere; "
                                 "start it again with the same settings and collect.")
            return start_trace(self, env, TraceConfig.from_dict({**old.config, **(overrides or {})}), wait=wait)
        config = RunConfig.from_dict({**old.config, **(overrides or {})})
        if old.kind == "sweep":
            from .sweeps import SweepSpec
            spec = SweepSpec.from_dict(old.config["sweep"])
            keys = list(dict.fromkeys(self.store.get(c).target.get("key", "") for c in old.children))
            targets = [env.target(k) for k in keys]
            if not targets or any(t is None for t in targets):
                raise ValueError("Some devices of the original sweep are no longer available.")
            return self.start_sweep(env, config, targets, old.tools, spec, wait=wait)
        if old.kind == "comparison":
            targets = [env.target(self.store.get(c).target.get("key", "")) for c in old.children]
            missing = [t for t in targets if t is None]
            if missing or not targets:
                raise ValueError("Some devices of the original comparison are no longer available.")
            return self.start_comparison(env, config, targets, old.tools, wait=wait)
        target = env.target(old.target.get("key", ""))
        if target is None:
            raise ValueError(f"Device {old.target.get('label', '?')} is not available on this machine.")
        return self.start(env, config, target, old.tools, wait=wait)

    def cancel(self, session_id: str) -> None:
        handle = self.handles.get(session_id)
        if handle:
            handle.cancel()

    def acquire_measurement(self, session: Session, handle: RunHandle, devices: list[str] | None = None):
        """Wait until nobody else measures on this machine (see :mod:`measure_lock`), then take the
        measurement lock and note the machine's load. Returns the lock, or None if cancelled while
        waiting (the session is then saved as cancelled)."""
        from .measure_lock import MeasureLock, machine_load
        lock = MeasureLock(self.store.root, (session.target or {}).get("key", ""), devices)

        def waiting(holder: dict) -> None:
            who = holder.get("session") or "another measurement"
            where = f" (process {holder['pid']})" if holder.get("pid") else ""
            session.status = PENDING
            session.message = f"Waiting for {who}{where} to finish: one measurement at a time on this machine."
            handle.log.append("[tornado-perf] " + session.message)
            self._save(session)

        if not lock.acquire(session.id, on_wait=waiting, cancelled=lambda: handle.cancelled):
            session.status, session.message = CANCELLED, "Cancelled while waiting for another measurement."
            self._save(session)
            self.handles.pop(session.id, None)
            return None
        if session.message.startswith("Waiting for "):
            session.message = ""
        load = machine_load()
        if load:
            session.environment = {**session.environment, "load": load}
        if lock.device:
            session.environment = {**session.environment, "lock": "device"}
        self.note_concurrent(session, lock)
        self.note_gpu(session, "before")
        return lock

    def note_gpu(self, session: Session, when: str) -> None:
        """NVIDIA targets: the GPU's state (clock, power, temperature, throttle counters) just before
        and after the launches, and samples in between: how long it was held back while busy
        (``throttled_s``; see env.gpu_state)."""
        from .env.gpu_state import is_nvidia, nvidia_state, start_sampler, throttled
        samplers = self._gpu_samplers
        if not is_nvidia(session.target or {}) or (when == "after" and "gpu" not in session.environment):
            return
        sampler = samplers.pop(session.id, None) if when == "after" else None
        sampled = sampler.stop() if sampler else None
        state = nvidia_state()
        if not state:
            return
        gpu = {**session.environment.get("gpu", {}), when: state}
        if when == "before":
            sampler = start_sampler()
            if sampler:
                samplers[session.id] = sampler
        else:
            gpu["counters_s"] = throttled(gpu.get("before", []), state)  # recorded, not used (see env.gpu_state)
            if sampled is not None:
                gpu["sampled"] = sampled
            gpu["throttled_s"] = sampled["held_back_s"] if sampled else {}
        session.environment = {**session.environment, "gpu": gpu}

    @staticmethod
    def note_concurrent(session: Session, lock) -> None:
        """With per-device locks: record the measurements on other devices that overlap this one (at its
        start and its end), for ``diff`` to say the numbers may be disturbed."""
        others = lock.others(session.id)
        if not others:
            return
        seen = {(o["device"], o["session"]) for o in session.environment.get("concurrent", [])}
        merged = list(session.environment.get("concurrent", [])) + [o for o in others
                                                                   if (o["device"], o["session"]) not in seen]
        session.environment = {**session.environment, "concurrent": merged}

    def _run(self, handle: RunHandle, session: Session, env: Environment, config: RunConfig, target: Target,
             passes: list[Pass]) -> None:
        lock = self.acquire_measurement(session, handle)
        if lock is None:
            return
        session.status = RUNNING
        self._save(session)
        base, alias = _spaceless(self.store.path(session.id))
        try:
            for index, run_pass in enumerate(passes, start=1):
                if handle.cancelled:
                    break
                run_dir = base / f"pass-{index}"
                run_dir.mkdir(exist_ok=True)
                ctx = RunContext(session_dir=base, run_dir=run_dir, target=target, os_name=env.hardware.os,
                                 tools=env.tools, java_home=env.jdk.home, jfr_tool=env.jdk.jfr,
                                 options=config.tool_options)
                adapters = [ADAPTERS[t] for t in run_pass.tools]
                flags = [f for a in adapters for f in a.tornado_flags(ctx)]
                jvm = [o for a in adapters for o in a.jvm_options(ctx)]
                java_flags = None
                pass_config = config
                if _needs_plain_java(config, target, flags, jvm) and env.jdk.java:
                    # The tornado launcher splits its arguments at spaces (e.g. a classpath under
                    # ~/Library/Application Support): start plain java with TornadoVM's flags instead,
                    # which passes every argument as it is.
                    pass_config = replace(config, launcher="java")
                    handle.log.append("[tornado-perf] A path contains spaces: starting with java and TornadoVM's "
                                      "flags instead of the tornado launcher.")
                if pass_config.launcher != "plain" and (pass_config.launcher == "java" or pass_config.mode == "jmh"):
                    from .launch import java_flags as read_java_flags
                    java_flags = read_java_flags(env.tornado.launcher, env.tornado.sdk, env.jdk.home)
                command = build_command(pass_config, target, env.tornado.launcher, flags, jvm, env.jdk.java,
                                        java_flags, str(run_dir / "jmh.json"))
                if run_pass.wrapper:
                    command = ADAPTERS[run_pass.wrapper].wrap(ctx, command)
                extra_env = {k: v for a in adapters for k, v in a.env(ctx).items()} | config.env
                record = {"index": index, "tools": run_pass.tools, "command": command, "exit_code": None,
                          "wall_time_s": None, "dir": run_dir.name}
                session.passes.append(record)
                self._save(session)
                # The first pass is the reference: warm-up launches, then measured repetitions.
                warmup = max(0, int(config.warmup_runs)) if index == 1 else 0
                measured = max(1, int(config.repetitions)) if index == 1 else 1
                # adaptive: more measured launches, up to max_repetitions, until the mean is precise enough
                most = max(measured, int(config.max_repetitions or 0)) if index == 1 else measured
                shown = f"{warmup + measured}" if most == measured else f"{warmup + measured}-{warmup + most}"
                times = []
                code = 0
                launch = 0
                stopped = ""
                while launch < warmup + most:
                    if handle.cancelled:
                        break
                    if launch >= warmup + measured and precise(times):
                        stopped = "precise"
                        break
                    if warmup + most > 1:
                        handle.log.append(f"--- launch {launch + 1}/{shown}"
                                          f"{' (warm-up)' if launch < warmup else ''} ---")
                    if launch:
                        _set_aside(run_dir, launch)
                    code, wall = self._launch(handle, command, run_dir, config, env, extra_env)
                    if code != 0:
                        break
                    if launch >= warmup:
                        times.append(wall)
                    launch += 1
                record.update(exit_code=code, wall_time_s=times[0] if times else None, wall_times=times,
                              warmup_runs=warmup)
                if most > measured:
                    record["adaptive"] = {"max_repetitions": most, "target_sem": TARGET_SEM,
                                          "stopped": stopped or ("limit" if len(times) >= most else "")}
                for adapter in adapters:
                    session.artifacts += [a.to_dict() for a in adapter.collect(ctx)]
                session.artifacts.append(Artifact("app", "log", ctx.rel(run_dir / "stdout.log"),
                                                  f"Pass {index} output").to_dict())
                self._save(session)
                if code != 0 and not handle.cancelled:
                    session.message = f"Pass {index} exited with code {code}." + _output_hint(run_dir / "stdout.log")
            self.store.resummarize(session)
            if handle.cancelled:
                session.status = CANCELLED
            elif any(p["exit_code"] != 0 for p in session.passes):
                session.status = FAILED
            else:
                session.status = COMPLETED
        except Exception as exc:  # report, never crash the UI thread
            session.status, session.message = FAILED, str(exc)
        finally:
            self.note_concurrent(session, lock)
            self.note_gpu(session, "after")
            lock.release()
            if alias:
                try:  # the link and its temporary folder only; the session itself stays
                    (alias / "session").unlink()
                    alias.rmdir()
                except OSError:
                    pass
            self._save(session)
            self.handles.pop(session.id, None)

    def _launch(self, handle: RunHandle, command: list[str], run_dir: Path, config: RunConfig, env: Environment,
                extra_env: dict) -> tuple[int, float]:
        proc_env = launcher_env(os.environ, env.tornado.sdk, env.jdk.home)  # the JDK the session records
        proc_env.update(extra_env)
        kwargs: dict = {"start_new_session": True} if not IS_WINDOWS else {
            "creationflags": getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
            | getattr(subprocess, "CREATE_NO_WINDOW", 0)}
        start = time.perf_counter()
        with open(run_dir / "stdout.log", "w", encoding="utf-8", errors="replace") as out, \
                open(run_dir / "command.txt", "w", encoding="utf-8") as cmd_file:
            cmd_file.write(" ".join(shlex.quote(c) for c in command) + "\n")
            try:
                proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                        encoding="utf-8", errors="replace", env=proc_env,
                                        cwd=config.working_dir or None, **kwargs)
            except OSError as exc:
                out.write(f"Failed to start: {exc}\n")
                handle.log.append(f"Failed to start: {exc}")
                return -1, 0.0
            handle.process = proc
            timer = threading.Timer(config.timeout_s, handle.cancel)
            timer.start()
            try:
                for line in proc.stdout:
                    out.write(line)
                    handle.log.append(line.rstrip("\n"))
                    del handle.log[:-500]
                code = proc.wait()
            finally:
                timer.cancel()
        return code, time.perf_counter() - start

    def _save(self, session: Session) -> None:
        self.store.save(session)
        self.on_update(session)


TARGET_SEM = 0.01  # adaptive repetitions stop when the mean wall time is known within 1% (standard error)


def precise(times: list[float], target: float = TARGET_SEM) -> bool:
    """Is the mean of these wall times known within ``target`` (standard error / mean)?"""
    if len(times) < 2:
        return False
    mean = sum(times) / len(times)
    var = sum((t - mean) ** 2 for t in times) / (len(times) - 1)
    return mean > 0 and (var / len(times)) ** 0.5 / mean <= target


def _config_dict(config: RunConfig) -> dict:
    from dataclasses import asdict
    return asdict(config)


def _snapshot(env: Environment, tools: list[str]) -> dict:
    return {"os": env.hardware.os, "os_release": env.hardware.os_release, "cpu": env.hardware.cpu_model,
            "tornado_version": env.tornado.version, "tornado_sdk": env.tornado.sdk,
            "jdk": f"{env.jdk.vendor} {env.jdk.version}".strip(),
            "tools": {t: env.tools[t].version for t in tools if t in env.tools}}


_HINTS = (
    ("error: unrecognized arguments", "The tornado launcher read the program's arguments as its own options: pass "
     "them with --params (the default; leave out --positional)."),
    ("Could not find or load main class", "Java cannot find the main class: check the classpath (was the code compiled?)."),
    ("ClassNotFoundException", "A class is missing from the classpath."),
    ("NoClassDefFoundError", "A class is missing at run time: check the classpath and the TornadoVM jars."),
    ("UnsupportedClassVersionError", "The classes were compiled for a newer Java than the one running them."),
    ("No such file or directory", "A program or file in the command was not found."),
    ("command not found", "A program in the command was not found."),
    ("Unrecognized option", "The JVM does not accept one of the options."),
)


def _output_hint(log: Path, lines: int = 4) -> str:
    """The likely cause and the last lines of a failed launch's output, for the session message."""
    try:
        with open(log, "rb") as fh:
            fh.seek(max(0, log.stat().st_size - 8000))
            text = strip_ansi(fh.read().decode("utf-8", errors="replace"))
    except OSError:
        return " See its output log."
    tail = [x.rstrip() for x in text.splitlines() if x.strip() and not x.startswith("[tornado-perf]")][-lines:]
    if not tail:
        return " The application printed nothing."
    hint = _class_version_hint(text) or next((h for key, h in _HINTS if key in text), "")
    return (f" {hint}" if hint else "") + " Last output:\n" + "\n".join(tail)


def _class_version_hint(text: str) -> str:
    """UnsupportedClassVersionError says which class file versions it got and accepts (Java N = N + 44)."""
    got = re.search(r"class file version (\d+)\.\d+", text)
    can = re.search(r"only recognizes class file versions up to (\d+)\.\d+", text)
    if not (got and can):
        return ""
    built, runs = int(got.group(1)) - 44, int(can.group(1)) - 44
    return (f"The classes were compiled for Java {built}, but Java {runs} runs them (the JDK of TornadoVM or of "
            f"Settings). Compile them for it with `javac --release {runs}`, or run the .java file itself so the "
            f"toolkit compiles it for the right Java.")


def _spaceless(folder: Path) -> tuple[Path, Path | None]:
    """A path to ``folder`` without whitespace, for the output paths given to TornadoVM.

    The ``tornado`` launcher splits its options at spaces, so a session folder under e.g.
    ``~/Library/Application Support`` breaks ``--dumpProfiler`` and ``-D…dir=`` options. A symbolic
    link in the temporary folder points to the session folder; files written through it land in
    the session. Returns (path to use, temporary folder to remove afterwards or None)."""
    if not any(c.isspace() for c in str(folder)):
        return folder, None
    tmp = None
    try:
        tmp = Path(tempfile.mkdtemp(prefix="tornado-perf-"))
        link = tmp / "session"
        os.symlink(folder, link, target_is_directory=True)
        if any(c.isspace() for c in str(link)):
            raise OSError("temporary folder has spaces")
        return link, tmp
    except OSError:  # no symlinks (e.g. Windows without the privilege): use the folder as it is
        if tmp:
            shutil.rmtree(tmp, ignore_errors=True)
        return folder, None


def _needs_plain_java(config: RunConfig, target: Target, flags: list[str], jvm: list[str]) -> bool:
    """True when the tornado launcher would split one of the arguments at a space."""
    if config.launcher in ("java", "plain") or config.mode in ("jmh", "command"):
        return False
    parts = [config.classpath, config.jar, config.module, config.main_class, *config.jvm_options, *jvm, *flags,
             *_args(config, target, target.backend == "java")]
    return any(any(c.isspace() for c in str(p)) for p in parts if p)


# TornadoVM appends to these files after every task-graph execution, so with repetitions the
# file would hold every launch while the wall time is per launch.
APPENDED_OUTPUTS = ("profile.json", "bytecodes.log", "kernels.txt")


def _set_aside(run_dir: Path, launch: int) -> None:
    """Keep the output of the previous launch as ``<name>.launch-N<ext>``; the session summarizes
    the last measured launch, the same launch kind the wall time describes."""
    for name in APPENDED_OUTPUTS:
        path = run_dir / name
        if path.is_file():
            path.replace(run_dir / f"{path.stem}.launch-{launch}{path.suffix}")
