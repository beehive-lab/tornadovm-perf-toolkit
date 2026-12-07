# SPDX-License-Identifier: Apache-2.0
"""Build a registered Maven or Gradle project before a run, so that a re-run measures the changed
code. The command comes from the project (its wrapper, else ``mvn``/``gradle`` on PATH), never from
the agent. A failed build is an error with the compiler's messages."""
from __future__ import annotations

import re
import subprocess
import sys
import threading
import time
from pathlib import Path

from ..env.command import stop_tree
from ..projects import Project, _tool
from .errors import AgentError

IS_WINDOWS = sys.platform.startswith("win")
# compiler and build-tool lines that say what is wrong
PROBLEM = re.compile(r"^\[ERROR\]|\berror:|^e: |FAILURE|BUILD FAILED|What went wrong|Could not ", re.I)


def build_command(project: Project) -> list[str]:
    folder = Path(project.folder)
    if project.source == "maven":
        mvn = _tool(folder, "mvnw", "mvn")
        return [*mvn, "-q", "-DskipTests", "compile"] if mvn else []
    if project.source == "gradle":
        gradle = _tool(folder, "gradlew", "gradle")
        return [*gradle, "-q", "classes"] if gradle else []
    return []


def build(project: Project, timeout_s: float, cancelled: threading.Event | None = None) -> dict:
    """Run the project's build; returns {"command", "seconds"} or raises ``build-failed``."""
    command = build_command(project)
    if not command:
        if project.source in ("maven", "gradle"):
            raise AgentError("cannot-run", f"No {project.source} to build {project.name} (no wrapper in the project "
                                           f"and none on PATH).")
        raise AgentError("invalid-argument", f"Project {project.id} is a {project.source} project: there is nothing "
                                             "to build.", hint="Only Maven and Gradle projects are built.")
    kwargs: dict = {"start_new_session": True} if not IS_WINDOWS else {
        "creationflags": getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0) | getattr(subprocess, "CREATE_NO_WINDOW", 0)}
    start = time.time()
    try:
        proc = subprocess.Popen(command, cwd=project.folder, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding="utf-8", errors="replace", **kwargs)
    except OSError as exc:
        raise AgentError("cannot-run", f"Could not start the build: {exc}") from exc
    lines: list[str] = []
    reader = threading.Thread(target=lambda: lines.extend(proc.stdout), daemon=True)
    reader.start()
    timed_out = False
    while proc.poll() is None:
        if time.time() - start > timeout_s or (cancelled and cancelled.is_set()):
            timed_out = time.time() - start > timeout_s
            stop_tree(proc)
            break
        time.sleep(0.1)
    reader.join(5)
    code = proc.wait()
    shown = " ".join(command)
    if timed_out:
        raise AgentError("build-failed", f"The build did not finish within {timeout_s:.0f} s: {shown}",
                         details={"command": shown, "output": _tail(lines)})
    if code != 0:
        problems = [x.rstrip() for x in lines if PROBLEM.search(x)][:30]
        raise AgentError("build-failed", f"The build failed (exit code {code}): {shown}",
                         hint="Fix the errors and run again (with build: true).",
                         details={"command": shown, "problems": problems, "output": _tail(lines)})
    return {"command": shown, "seconds": round(time.time() - start, 1)}


def _tail(lines: list[str], n: int = 20) -> list[str]:
    return [x.rstrip()[:300] for x in lines if x.strip()][-n:]
