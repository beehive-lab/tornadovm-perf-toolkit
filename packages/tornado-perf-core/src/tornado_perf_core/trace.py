# SPDX-License-Identifier: Apache-2.0
"""Trace: profile any command that starts a TornadoVM JVM, however it is started.

The toolkit does not build the command line. It runs the user's own command (a ``tornado …`` line,
``java -jar``, a script, ``mvn exec:java``, ``gradle test`` …) with TornadoVM's profiler settings
injected through ``JAVA_TOOL_OPTIONS``, which every JVM reads at start-up. Optionally it waits
until the application is ready, runs a workload command, and stops the application cleanly so
TornadoVM and JFR write their files. Everything is collected into one session.

The *collect* variant is for applications started elsewhere (IDE, container, own terminal): the
toolkit prepares an output folder and the settings to paste; the user runs the application and
then asks the toolkit to collect.

TornadoVM properties (as used by the ``tornado`` launcher, tornado-assembly/src/bin/tornado.py):
``--dumpProfiler F`` = ``tornado.profiler=True tornado.log.profiler=True tornado.profiler.dump.dir=F``
(the profile is appended to F after every task-graph execution); bytecodes go to
``tornado.dump.bytecodes.dir`` (file ``tornadovm_bytecodes.log`` inside); generated kernels to
``tornado.print.kernel.dir`` with ``tornado.printKernel=True``.
"""
from __future__ import annotations

import os
import re
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from dataclasses import asdict, dataclass, field
from pathlib import Path

from .adapters import ADAPTERS, Artifact, RunContext
from .discovery import Environment
from .env.command import run
from .models import Target, guess_device_type, normalize_backend, normalize_vendor
from .sessions import CANCELLED, COMPLETED, FAILED, RUNNING, Session

IS_WINDOWS = sys.platform.startswith("win")
TRACE_SOURCES = ("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr")
STOP_MODES = ("exit", "after-workload", "after-time", "manual")
JFR_NAME = "tornado-perf"
PICKED_UP = "Picked up JAVA_TOOL_OPTIONS"


@dataclass
class TraceConfig:
    name: str = "trace"
    command: str = ""  # the user's own command line
    shell: bool = False  # run the command through the system shell (pipes, &&, env assignments)
    working_dir: str = ""
    env: dict[str, str] = field(default_factory=dict)
    sources: list[str] = field(default_factory=lambda: ["tornado-profiler", "jfr"])
    ready: str = "none"  # none | url | port | log
    ready_value: str = ""  # URL, port number, or text/regex expected in the output
    ready_timeout_s: float = 300.0
    workload: str = ""  # optional command run (through the shell) once the application is ready
    stop: str = "exit"  # exit | after-workload | after-time | manual
    stop_after_s: float = 60.0  # stop == after-time: seconds after ready
    timeout_s: float = 3600.0  # hard limit
    project: str = ""  # groups traces for history and before/after (default: derived from the name)
    # App recipes (see apps.py): exact arguments instead of parsing ``command``; sources the app
    # switches on with its own arguments (not injected); extra JVM options. ``{out}`` in argv,
    # env and extra_jvm_options is the trace's output folder.
    argv: list[str] = field(default_factory=list)
    app_managed: list[str] = field(default_factory=list)
    extra_jvm_options: list[str] = field(default_factory=list)
    app: str = ""
    app_depth: str = ""
    app_values: dict[str, str] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict) -> "TraceConfig":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})

    def validate(self) -> None:
        if not self.command.strip():
            raise ValueError("Give the command that starts your application.")
        if self.stop not in STOP_MODES:
            raise ValueError(f"stop must be one of {', '.join(STOP_MODES)}")
        if self.stop == "after-workload" and not self.workload.strip():
            raise ValueError("'Stop after the workload' needs a workload command.")
        if self.ready not in ("none", "url", "port", "log"):
            raise ValueError("ready must be none, url, port or log")
        if self.ready != "none" and not str(self.ready_value).strip():
            raise ValueError("Give the URL, port or output text that means the application is ready.")
        bad = [s for s in self.sources if s not in TRACE_SOURCES]
        if bad:
            raise ValueError(f"Unknown sources: {', '.join(bad)}")

    @property
    def group(self) -> str:
        return self.project or "trace:" + (re.sub(r"[^a-z0-9]+", "-", self.name.lower()).strip("-") or "trace")


# -- the settings injected into the JVM ---------------------------------------------------------

def jvm_options(sources: list[str], out_dir: Path) -> list[str]:
    """JVM options for the selected sources, writing into ``out_dir`` (a path without spaces)."""
    opts: list[str] = []
    if "tornado-profiler" in sources:
        # log.profiler=True makes TornadoVM keep (and dump) the profile instead of only printing it.
        opts += ["-Dtornado.profiler=True", "-Dtornado.log.profiler=True",
                 f"-Dtornado.profiler.dump.dir={out_dir / 'profile.json'}"]
    if "tornado-bytecodes" in sources:
        # To a file (not the application's output, which a long run would flood).
        opts.append(f"-Dtornado.dump.bytecodes.dir={out_dir / 'bytecodes'}")
    if "tornado-kernels" in sources:
        opts += ["-Dtornado.printKernel=True", f"-Dtornado.print.kernel.dir={out_dir / 'kernels.txt'}"]
    if "jfr" in sources:
        # %p: one file per JVM when a command starts several (build tools, test forks).
        opts.append(f"-XX:StartFlightRecording=name={JFR_NAME},settings=profile,dumponexit=true,"
                    f"filename={out_dir / 'recording-%p.jfr'}")
    return opts


def injected_env(base: dict[str, str], options: list[str]) -> dict[str, str]:
    env = dict(base)
    existing = env.get("JAVA_TOOL_OPTIONS", "").strip()
    env["JAVA_TOOL_OPTIONS"] = (existing + " " if existing else "") + " ".join(options)
    return env


_ASSIGNMENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")


def split_command(command: str) -> tuple[list[str], dict[str, str]]:
    """Split a command line like a POSIX shell would for a simple command: leading ``NAME=value``
    assignments become environment variables and ``~`` at the start of a word is expanded."""
    tokens = shlex.split(command)
    env: dict[str, str] = {}
    while tokens and _ASSIGNMENT.match(tokens[0]):
        name, _, value = tokens.pop(0).partition("=")
        env[name] = os.path.expanduser(value) if value.startswith("~") else value
    if not tokens:
        raise ValueError("The command only sets variables; add the program to run.")
    return [os.path.expanduser(t) if t.startswith("~") else t for t in tokens], env


OUTPUT_PREFIX = "tornado-perf-trace-"


def _output_bases() -> list[Path]:
    candidates = [Path(tempfile.gettempdir())]
    if not IS_WINDOWS:
        candidates.append(Path("/tmp"))
    return candidates


def own_output_dir(path) -> Path:
    """``path`` if it is one of the toolkit's own trace output folders (a ``tornado-perf-trace-*``
    folder directly in the temporary folder), else ValueError. The path comes from session.json,
    which can be crafted: files are moved out of it and it is deleted afterwards."""
    folder = Path(str(path or ""))
    bases = {b.resolve() for b in _output_bases() if b.is_dir()}
    if not folder.name.startswith(OUTPUT_PREFIX) or folder.is_symlink() or not folder.is_dir() \
            or folder.resolve().parent not in bases:
        raise ValueError("This session is not waiting for collected files (or they were already collected).")
    return folder


def _output_dir() -> Path:
    """A fresh folder whose path has no spaces: JAVA_TOOL_OPTIONS is split at spaces."""
    for base in _output_bases():
        if " " not in str(base) and base.is_dir():
            return Path(tempfile.mkdtemp(prefix=OUTPUT_PREFIX, dir=base))
    raise ValueError("No temporary folder without spaces in its path is available.")


# -- readiness, JVM discovery, stopping ---------------------------------------------------------

def _is_ready(cfg: TraceConfig, output: list[str]) -> bool:
    value = str(cfg.ready_value).strip()
    if cfg.ready == "url":
        try:
            with urllib.request.urlopen(value, timeout=2) as resp:  # noqa: S310 (user-given local URL)
                return resp.status < 500
        except urllib.error.HTTPError as exc:
            return exc.code < 500
        except (OSError, ValueError):
            return False
    if cfg.ready == "port":
        host, _, port = value.rpartition(":")
        try:
            with socket.create_connection((host or "127.0.0.1", int(port)), timeout=1):
                return True
        except (OSError, ValueError):
            return False
    if cfg.ready == "log":
        try:
            pattern = re.compile(value)
        except re.error:
            pattern = re.compile(re.escape(value))
        # Only the application's output: the toolkit's own "[trace] …" status lines quote the pattern.
        return any(pattern.search(line) for line in output if not line.startswith("[trace]"))
    return True


def _jvm_pids(env: Environment) -> set[int]:
    if not env.jdk.jcmd:
        return set()
    res = run([env.jdk.jcmd, "-l"], timeout=20)
    return {int(m.group(1)) for m in re.finditer(r"^\s*(\d+)\s", res.stdout, re.M)}


def _graceful_stop(proc: subprocess.Popen, wait_s: float = 30.0) -> None:
    """SIGTERM to the process group (JVM shutdown hooks run, JFR and TornadoVM write their files),
    then a hard kill if it does not exit. On Windows there is no SIGTERM for console programs: the
    process tree is ended (files the JVM writes at exit may be incomplete; JFR is dumped before)."""
    if proc.poll() is not None:
        return
    try:
        if IS_WINDOWS:
            subprocess.run(["taskkill", "/T", "/PID", str(proc.pid)], capture_output=True)
            try:
                proc.wait(timeout=10)
                return
            except subprocess.TimeoutExpired:
                subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True)
        else:
            os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.wait(timeout=wait_s)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
    except (OSError, ProcessLookupError):
        pass


# -- collecting ---------------------------------------------------------------------------------

def _move_outputs(out_dir: Path, run_dir: Path) -> list[str]:
    """Move what the JVM(s) wrote into the session; returns notes about what was found."""
    notes = []
    profiles = [p for p in out_dir.rglob("*") if p.is_file() and p.suffix.lower() in (".json", ".log", ".txt")
                and p.parent.name != "bytecodes" and p.name != "kernels.txt"
                and "TOTAL_TASK_GRAPH_TIME" in p.read_text(encoding="utf-8", errors="replace")[:200_000]]
    if profiles:
        largest = max(profiles, key=lambda p: p.stat().st_size)
        shutil.move(str(largest), str(run_dir / "profile.json"))
        for extra in profiles:
            if extra != largest and extra.exists():
                shutil.move(str(extra), str(run_dir / f"profile-{extra.stem}.json"))
        if len(profiles) > 1:
            notes.append(f"{len(profiles)} TornadoVM profiler files; the largest is analyzed.")
    bytecodes = [p for p in (out_dir / "bytecodes").rglob("*") if p.is_file()] if (out_dir / "bytecodes").is_dir() \
        else []
    if bytecodes:
        with open(run_dir / "bytecodes.log", "w", encoding="utf-8") as out:
            for part in sorted(bytecodes):
                out.write(part.read_text(encoding="utf-8", errors="replace"))
    kernels = out_dir / "kernels.txt"
    kernel_files = [kernels] if kernels.is_file() else sorted(p for p in kernels.rglob("*") if p.is_file()) \
        if kernels.is_dir() else []
    if kernel_files:
        with open(run_dir / "kernels.txt", "w", encoding="utf-8") as out:
            for part in kernel_files:
                out.write(part.read_text(encoding="utf-8", errors="replace") + "\n")
    for app_file in out_dir.glob("app-*"):  # the app's own outputs, e.g. jitLLM's metrics (app-metrics.json)
        if app_file.is_file():
            shutil.move(str(app_file), str(run_dir / app_file.name))
    recordings = sorted(out_dir.glob("recording*.jfr"), key=lambda p: p.stat().st_size, reverse=True)
    for i, rec in enumerate(recordings):
        shutil.move(str(rec), str(run_dir / ("recording.jfr" if i == 0 else rec.name)))
    if len(recordings) > 1:
        notes.append(f"{len(recordings)} JVMs were recorded (e.g. a build tool and the application); "
                     "the largest JFR recording is analyzed.")
    return notes


def _target_from_profile(env: Environment, summary: dict) -> Target | None:
    devices = summary.get("devices") or []
    backends = summary.get("backends") or []
    if not devices:
        return None
    name = devices[0]
    backend = normalize_backend(backends[0]) if backends else ""
    matches = [t for t in env.tornado.targets if t.name == name or name in t.name or t.name in name]
    for t in sorted(matches, key=lambda t: t.backend != backend):  # same backend first (PTX vs OpenCL)
        return t
    return Target(backend=normalize_backend(backends[0]) if backends else "unknown", vendor=normalize_vendor(name),
                  device_type=guess_device_type(name), name=name)


def _finish(runner, env: Environment, session: Session, cfg_sources: list[str], run_dir: Path,
            out_dir: Path, handle_log: list[str]) -> None:
    out_dir = own_output_dir(out_dir)
    session.message = " ".join(_move_outputs(out_dir, run_dir) + ([session.message] if session.message else []))
    shutil.rmtree(out_dir, ignore_errors=True)
    base = runner.store.path(session.id)
    ctx = RunContext(session_dir=base, run_dir=run_dir, target=Target(backend="java", vendor="other",
                                                                      device_type="jvm", name="JVM"),
                     os_name=env.hardware.os, tools=env.tools, java_home=env.jdk.home, jfr_tool=env.jdk.jfr)
    for tool in cfg_sources:
        session.artifacts += [a.to_dict() for a in ADAPTERS[tool].collect(ctx)]
    if (run_dir / "stdout.log").is_file():
        session.artifacts.append(Artifact("app", "log", ctx.rel(run_dir / "stdout.log"), "Application output").to_dict())
    if (run_dir / "app-metrics.json").is_file():
        session.artifacts.append(Artifact("app", "metrics", ctx.rel(run_dir / "app-metrics.json"),
                                          "The application's own metrics").to_dict())
    if (run_dir / "workload.log").is_file():
        session.artifacts.append(Artifact("app", "log", ctx.rel(run_dir / "workload.log"), "Workload output").to_dict())
    runner.store.resummarize(session)
    if session.config.get("app"):
        from .appmetrics import app_summary
        session.summaries["app"] = app_summary(base, session)
    target = _target_from_profile(env, session.summaries.get("tornado-profiler", {}))
    if target:
        session.target = target.to_dict()
    injected = any(PICKED_UP in line for line in handle_log)
    if not injected and handle_log:
        session.message += (" No JVM reported 'Picked up JAVA_TOOL_OPTIONS': the command may not start a JVM, "
                            "or it clears the environment of its child processes.")
    if "tornado-profiler" in cfg_sources and "tornado-profiler" not in [a["tool"] for a in session.artifacts]:
        session.message += (" No TornadoVM profiler output was written: check that the application uses "
                            "TornadoVM, that it ran some task graphs, and that it stopped cleanly.")
    session.message = session.message.strip()


def _command_jdk(command: str) -> str:
    """The JDK a command starts, when it calls java by path (e.g. .../jdk-27.jdk/Contents/Home/bin/java)."""
    try:
        first = (split_command(command)[0] if not IS_WINDOWS else command.split())[0]  # skips NAME=value
    except (ValueError, IndexError):
        return ""
    path = Path(first.strip('"'))
    if path.name.lower() not in ("java", "java.exe"):
        return ""
    for part in reversed(path.parts):
        if re.search(r"jdk|jre|java|openjdk|graal|zulu|temurin|corretto", part, re.I) and part not in ("bin", "java"):
            return f"{part} (from the command)"
    return f"{path} (from the command)"


def start_trace(runner, env: Environment, cfg: TraceConfig, wait: bool = False) -> Session:
    cfg.validate()
    if cfg.ready in ("url", "port") and _is_ready(cfg, []):
        raise ValueError(f"Something is already answering at {cfg.ready_value} before the application starts — "
                         "probably a running copy of it. Quit that copy (or change the port in the command and in "
                         "'Ready when'), then start the trace again.")
    for tool in cfg.sources:
        status = env.tools.get(tool)
        if tool == "jfr" and not (status and status.installed):
            raise ValueError("JFR needs a JDK 11 or later (set JAVA_HOME).")
    out_dir = _output_dir()
    out_path = str(out_dir)
    options = jvm_options([s for s in cfg.sources if s not in cfg.app_managed], out_dir) + \
        [o.replace("{out}", out_path) for o in cfg.extra_jvm_options]
    session = runner.store.create(cfg.name, kind="trace", status=RUNNING, tools=list(cfg.sources),
                                  config={**asdict(cfg), "jvm_options": options}, project=cfg.group,
                                  target={"backend": "", "vendor": "", "device_type": "", "name": "(detected after "
                                          "the run)", "key": "trace", "label": "detected from the profiler"},
                                  environment={"os": env.hardware.os, "os_release": env.hardware.os_release,
                                               "cpu": env.hardware.cpu_model, "tornado_version": env.tornado.version,
                                               "jdk": _command_jdk(cfg.command) or
                                               f"{env.jdk.vendor} {env.jdk.version}".strip()})
    from .runner import RunHandle
    handle = RunHandle(session.id)
    runner.handles[session.id] = handle

    def work():
        base = runner.store.path(session.id)
        run_dir = base / "pass-1"
        run_dir.mkdir(exist_ok=True)
        try:
            # Windows: CreateProcess parses the command string itself (quotes included).
            if cfg.argv:
                argv, cmd_env = [a.replace("{out}", out_path) for a in cfg.argv], {}
            else:
                argv, cmd_env = (cfg.command, {}) if (cfg.shell or IS_WINDOWS) else split_command(cfg.command)
        except ValueError as exc:
            session.status, session.message = FAILED, f"Cannot read the command: {exc}"
            runner._save(session)
            runner.handles.pop(session.id, None)
            return
        proc_env = injected_env({**os.environ, **cmd_env, **{k: v.replace("{out}", out_path) for k, v in cfg.env.items()}},
                                options)
        if env.tornado.sdk:
            proc_env.setdefault("TORNADO_SDK", env.tornado.sdk)
        (run_dir / "command.txt").write_text(cfg.command + "\n\nJAVA_TOOL_OPTIONS=" + proc_env["JAVA_TOOL_OPTIONS"]
                                             + "\n", encoding="utf-8")
        before = _jvm_pids(env) if "jfr" in cfg.sources else set()
        start = time.perf_counter()
        workload_proc = None
        record = {"index": 1, "tools": list(cfg.sources), "command": list(argv) if cfg.argv else [cfg.command],
                  "exit_code": None,
                  "wall_time_s": None, "dir": run_dir.name}
        session.passes.append(record)
        try:
            kwargs: dict = {"start_new_session": True} if not IS_WINDOWS else {
                "creationflags": getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)}
            out = open(run_dir / "stdout.log", "w", encoding="utf-8", errors="replace")
            try:
                proc = subprocess.Popen(argv, shell=cfg.shell and not cfg.argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding="utf-8", errors="replace", env=proc_env,
                                        cwd=cfg.working_dir or None, **kwargs)
            except OSError as exc:
                out.close()
                raise ValueError(f"Could not start the command: {exc}") from None
            handle.process = proc

            def pump():
                for line in proc.stdout:
                    out.write(line)
                    handle.log.append(line.rstrip("\n"))
                    del handle.log[:-2000]
                out.close()

            reader = threading.Thread(target=pump, daemon=True)
            reader.start()
            deadline = time.time() + cfg.timeout_s

            # 1. wait until ready
            ready_at = time.time()
            if cfg.ready != "none":
                handle.log.append(f"[trace] waiting until ready ({cfg.ready}: {cfg.ready_value}) …")
                limit = time.time() + cfg.ready_timeout_s
                def tail() -> str:
                    lines = [ln for ln in handle.log if not ln.startswith("[trace]") and PICKED_UP not in ln][-8:]
                    return (" Last output: " + " | ".join(lines)) if lines else " The application printed nothing."

                while not _is_ready(cfg, handle.log):
                    if proc.poll() is not None:
                        reader.join(timeout=5)
                        raise ValueError(f"The application exited (code {proc.returncode}) before it was ready."
                                         + tail())
                    if handle.cancelled:
                        raise ValueError("Cancelled.")
                    if time.time() > limit or handle.stop_requested:
                        raise ValueError(f"The application did not become ready within {cfg.ready_timeout_s:.0f} s "
                                         f"({cfg.ready}: {cfg.ready_value})." + tail())
                    time.sleep(0.5)
                ready_at = time.time()
                handle.log.append(f"[trace] ready after {ready_at - start:.1f} s")

            # 2. workload
            if cfg.workload.strip():
                handle.log.append(f"[trace] workload: {cfg.workload}")
                with open(run_dir / "workload.log", "w", encoding="utf-8", errors="replace") as wl:
                    workload_proc = subprocess.Popen(cfg.workload, shell=True, stdout=wl, stderr=subprocess.STDOUT,
                                                     cwd=cfg.working_dir or None, env={**os.environ, **cfg.env})
            # 3. wait for the stop condition
            while proc.poll() is None:
                now = time.time()
                if handle.cancelled or handle.stop_requested or now > deadline:
                    if now > deadline:
                        session.message += f"Stopped after the {cfg.timeout_s:.0f} s time limit. "
                    break
                if cfg.stop == "after-workload" and workload_proc and workload_proc.poll() is not None:
                    handle.log.append(f"[trace] workload finished (exit code {workload_proc.returncode}); stopping")
                    break
                if cfg.stop == "after-time" and now - ready_at > cfg.stop_after_s:
                    handle.log.append(f"[trace] {cfg.stop_after_s:.0f} s elapsed; stopping")
                    break
                time.sleep(0.25)
            if workload_proc and workload_proc.poll() is None:
                workload_proc.terminate()
            elif workload_proc and workload_proc.returncode not in (0, None):
                session.message += (f"The workload exited with code {workload_proc.returncode} (see Workload output): "
                                    "check its URL/port and command. ")
            # 4. stop cleanly: dump JFR first (works on every OS), then end the process tree
            exited_by_itself = proc.poll() is not None
            if proc.poll() is None:
                if "jfr" in cfg.sources:
                    for pid in sorted(_jvm_pids(env) - before):
                        run([env.jdk.jcmd, str(pid), "JFR.dump", f"name={JFR_NAME}",
                             f"filename={out_dir / f'recording-{pid}.jfr'}"], timeout=60)
                _graceful_stop(proc)
            reader.join(timeout=30)
            record.update(exit_code=proc.returncode, wall_time_s=time.perf_counter() - start)
            if record["wall_time_s"] < 5 and cfg.stop != "exit":
                session.message += f"The application ran for only {record['wall_time_s']:.1f} s. "
            _finish(runner, env, session, cfg.sources, run_dir, out_dir, handle.log)
            if handle.cancelled:
                session.status = CANCELLED
            elif exited_by_itself and proc.returncode not in (0, None):
                # The application ended on its own with an error (not stopped by the toolkit).
                lines = [ln for ln in handle.log if not ln.startswith("[trace]") and PICKED_UP not in ln][-8:]
                session.status = FAILED
                session.message = (f"The application exited with code {proc.returncode} after "
                                   f"{record['wall_time_s']:.1f} s. "
                                   + ("Last output: " + " | ".join(lines) + " " if lines else "") + session.message)
            else:
                session.status = COMPLETED
        except Exception as exc:
            session.status, session.message = FAILED, ""
            if handle.process and handle.process.poll() is None:
                _graceful_stop(handle.process, wait_s=10)
            try:
                _finish(runner, env, session, cfg.sources, run_dir, out_dir, handle.log)
            except Exception:
                pass
            session.status = FAILED
            session.message = (str(exc) + " " + session.message).strip()
        finally:
            runner._save(session)
            runner.handles.pop(session.id, None)

    handle.thread = threading.Thread(target=work, daemon=True, name=f"trace-{session.id}")
    handle.thread.start()
    if wait:
        handle.thread.join()
        return runner.store.get(session.id)
    return session


def stop_trace(runner, session_id: str) -> bool:
    """Ask a running trace to stop the application cleanly and collect."""
    handle = runner.handles.get(session_id)
    if not handle:
        return False
    handle.stop_requested = True
    return True


# -- collect variant: the user starts the application -------------------------------------------

def prepare_collect(runner, env: Environment, name: str, sources: list[str]) -> tuple[Session, dict]:
    bad = [s for s in sources if s not in TRACE_SOURCES]
    if bad:
        raise ValueError(f"Unknown sources: {', '.join(bad)}")
    out_dir = _output_dir()
    options = jvm_options(sources, out_dir)
    value = " ".join(options)
    session = runner.store.create(name or "collect", kind="trace", status="pending", tools=list(sources),
                                  config={"name": name, "sources": sources, "out_dir": str(out_dir),
                                          "jvm_options": options, "collect": True},
                                  project="trace:" + (re.sub(r"[^a-z0-9]+", "-", (name or "collect").lower())
                                                      .strip("-") or "collect"),
                                  environment={"os": env.hardware.os, "jdk": f"{env.jdk.vendor} {env.jdk.version}"})
    output = out_dir / "stdout.log"
    instructions = {
        "out_dir": str(out_dir),
        "jvm_options": value,
        "posix_shell": f"export JAVA_TOOL_OPTIONS={shlex.quote(value)}",
        "powershell": f"$env:JAVA_TOOL_OPTIONS = '{value}'",
        "cmd": f"set JAVA_TOOL_OPTIONS={value}",
        "docker": f"-e JAVA_TOOL_OPTIONS={shlex.quote(value)} -v {out_dir}:{out_dir}",
        "output_file": str(output),
        "needs_output": "tornado-bytecodes" in sources or "tornado-kernels" in sources,
    }
    return session, instructions


def finish_collect(runner, env: Environment, session_id: str) -> Session:
    session = runner.store.get(session_id)
    if not session.config.get("collect") or session.origin:
        raise ValueError("This session is not waiting for collected files (or they were already collected).")
    out_dir = own_output_dir(session.config.get("out_dir"))
    run_dir = runner.store.path(session.id) / "pass-1"
    run_dir.mkdir(exist_ok=True)
    output = out_dir / "stdout.log"
    log: list[str] = []
    if output.is_file():
        shutil.move(str(output), str(run_dir / "stdout.log"))
        log = (run_dir / "stdout.log").read_text(encoding="utf-8", errors="replace").splitlines()
    session.passes.append({"index": 1, "tools": session.tools, "command": ["(started outside the toolkit)"],
                           "exit_code": 0, "wall_time_s": None, "dir": run_dir.name})
    _finish(runner, env, session, session.tools, run_dir, out_dir, log)
    session.config["collect"] = False
    found = [a for a in session.artifacts if a["tool"] in TRACE_SOURCES]
    session.status = COMPLETED if found else FAILED
    if not found:
        session.message = ("Nothing was collected. Was the application started with the settings shown, and did it "
                           "stop before collecting? " + session.message).strip()
    runner._save(session)
    return session
