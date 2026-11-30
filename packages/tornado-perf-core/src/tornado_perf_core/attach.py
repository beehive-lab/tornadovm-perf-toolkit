# SPDX-License-Identifier: Apache-2.0
"""Attach to a JVM that is already running (servers, long jobs, LLM inference).

JFR is started with ``jcmd <pid> JFR.start`` and async-profiler with ``asprof``; both record for a
fixed duration and are summarized like a normal run. TornadoVM's own profiler cannot be switched
on in a running JVM, so attach sessions only have JVM-level data.
"""
from __future__ import annotations

import re
import shutil
import subprocess
import tempfile
import threading
import time
import uuid
from dataclasses import dataclass
from pathlib import Path

from .adapters import ADAPTERS, Artifact, RunContext
from .discovery import Environment
from .env.command import run
from .models import JAVA_BASELINE, Target
from .sessions import CANCELLED, COMPLETED, FAILED, RUNNING, Session

ATTACH_TOOLS = ("jfr", "async-profiler")


@dataclass
class JVMProcess:
    pid: int
    main: str
    tornado: bool  # looks like a TornadoVM application

    def to_dict(self) -> dict:
        return {"pid": self.pid, "main": self.main, "tornado": self.tornado}


def parse_jcmd_list(output: str) -> list[JVMProcess]:
    procs = []
    for line in output.splitlines():
        match = re.match(r"^\s*(\d+)\s*(.*)$", line)
        if not match:
            continue
        main = match.group(2).strip()
        if main.startswith("jdk.jcmd/") or main.endswith("JCmd") or "sun.tools.jcmd" in main:
            continue
        procs.append(JVMProcess(int(match.group(1)), main or "(unknown main class)",
                                tornado="tornado" in main.lower()))
    return procs


def list_jvms(env: Environment) -> list[JVMProcess]:
    if not env.jdk.jcmd:
        raise ValueError("jcmd not found: attach needs a JDK (set JAVA_HOME).")
    return parse_jcmd_list(run([env.jdk.jcmd, "-l"], timeout=30).stdout)


def attach_target(pid: int, main: str) -> Target:
    return Target(backend="java", vendor="other", device_type="jvm", name=f"PID {pid} · {main}"[:120],
                  device_id="")


def run_attach(runner, env: Environment, pid: int, main: str, tools: list[str], duration_s: float,
               name: str = "", wait: bool = False) -> Session:
    tools = [t for t in tools if t in ATTACH_TOOLS] or ["jfr"]
    for tool in tools:
        status = env.tools.get(tool)
        if not status or not status.installed:
            raise ValueError(f"{ADAPTERS[tool].name} is not available.")
    if "jfr" in tools and not env.jdk.jcmd:
        raise ValueError("jcmd not found: attach with JFR needs a JDK.")
    if "async-profiler" in tools and not env.tools["async-profiler"].path:
        raise ValueError("asprof not found.")
    target = attach_target(pid, main)
    short = (main.split()[0].rsplit(".", 1)[-1] if main else "") or "JVM"
    session = runner.store.create(name or f"attach · {short} (pid {pid})", kind="attach", target=target.to_dict(),
                                  tools=list(tools), config={"pid": pid, "duration_s": duration_s, "main": main,
                                                             "command_line": main},
                                  environment={"os": env.hardware.os, "jdk": f"{env.jdk.vendor} {env.jdk.version}"})
    from .runner import RunHandle
    handle = RunHandle(session.id)
    runner.handles[session.id] = handle

    def work():
        base = runner.store.path(session.id)
        run_dir = base / "pass-1"
        run_dir.mkdir(exist_ok=True)
        ctx = RunContext(session_dir=base, run_dir=run_dir, target=JAVA_BASELINE, os_name=env.hardware.os,
                         tools=env.tools, java_home=env.jdk.home, jfr_tool=env.jdk.jfr)
        session.status = RUNNING
        runner._save(session)
        start = time.perf_counter()
        procs = []
        try:
            # jcmd sends its arguments to the JVM as one line split at spaces, so a path such as
            # ".../Application Support/..." would break. JFR writes to a temporary path without
            # spaces; the file is moved into the session afterwards.
            tmp_rec = Path(tempfile.gettempdir()) / f"tornado-perf-{uuid.uuid4().hex[:12]}.jfr"
            if " " in str(tmp_rec):
                tmp_rec = Path("/tmp") / tmp_rec.name if Path("/tmp").is_dir() else tmp_rec
            rec_name = f"tornado-perf-{uuid.uuid4().hex[:8]}"
            if "jfr" in tools:
                res = run([env.jdk.jcmd, str(pid), "JFR.start", f"name={rec_name}", "settings=profile",
                           f"duration={int(duration_s)}s", f"filename={tmp_rec}"], timeout=60)
                handle.log.append(res.output.strip())
                if not res.ok:
                    raise ValueError(f"jcmd JFR.start failed: {res.output.strip()[:300]}")
            if "async-profiler" in tools:
                out = run_dir / "async-profiler.collapsed"
                proc = subprocess.Popen([env.tools["async-profiler"].path, "-d", str(int(duration_s)), "-e", "cpu",
                                         "-o", "collapsed", "-f", str(out), str(pid)],
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
                procs.append(proc)
                handle.process = proc
            end = time.time() + duration_s
            while time.time() < end and not handle.cancelled:  # recording
                time.sleep(0.25)
            settle = time.time() + 15  # JFR writes its file and asprof exits shortly after the duration
            while not handle.cancelled and time.time() < settle:
                jfr_done = "jfr" not in tools or (tmp_rec.is_file() and tmp_rec.stat().st_size > 0)
                if jfr_done and all(p.poll() is not None for p in procs):
                    break
                time.sleep(0.25)
            if handle.cancelled and "jfr" in tools:
                run([env.jdk.jcmd, str(pid), "JFR.stop", f"name={rec_name}", f"filename={tmp_rec}"], timeout=60)
            for p in procs:
                try:
                    out_text, _ = p.communicate(timeout=30)
                    handle.log += (out_text or "").splitlines()
                except subprocess.TimeoutExpired:
                    p.kill()
            if "jfr" in tools and tmp_rec.is_file():
                time.sleep(0.5)  # let the JVM finish writing
                shutil.move(str(tmp_rec), str(run_dir / "recording.jfr"))
            (run_dir / "stdout.log").write_text("\n".join(handle.log), encoding="utf-8")
            session.passes.append({"index": 1, "tools": tools, "command": ["attach", str(pid)], "exit_code": 0,
                                   "wall_time_s": time.perf_counter() - start, "dir": run_dir.name})
            for tool in tools:
                session.artifacts += [a.to_dict() for a in ADAPTERS[tool].collect(ctx)]
            session.artifacts.append(Artifact("app", "log", ctx.rel(run_dir / "stdout.log"), "Attach log").to_dict())
            runner.store.resummarize(session)
            session.status = CANCELLED if handle.cancelled else COMPLETED
        except Exception as exc:
            session.status, session.message = FAILED, str(exc)
        finally:
            runner._save(session)
            runner.handles.pop(session.id, None)

    handle.thread = threading.Thread(target=work, daemon=True, name=f"attach-{session.id}")
    handle.thread.start()
    if wait:
        handle.thread.join()
        return runner.store.get(session.id)
    return session
