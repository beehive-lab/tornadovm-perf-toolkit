# SPDX-License-Identifier: Apache-2.0
"""Small, safe wrapper for running probe commands (never raises, always times out)."""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

IS_WINDOWS = sys.platform.startswith("win")


@dataclass
class CommandResult:
    ok: bool
    returncode: int
    stdout: str
    stderr: str

    @property
    def output(self) -> str:
        return self.stdout + ("\n" + self.stderr if self.stderr else "")


def run(cmd: list[str], timeout: float = 20.0, env: dict | None = None, cwd: str | None = None) -> CommandResult:
    """Run ``cmd`` and capture its output. Missing executables and timeouts return ``ok=False``."""
    kwargs = {}
    if IS_WINDOWS:  # do not flash a console window from the desktop app
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, env=env, cwd=cwd,
                              encoding="utf-8", errors="replace", **kwargs)
    except (OSError, subprocess.SubprocessError, ValueError) as exc:
        return CommandResult(False, -1, "", str(exc))
    return CommandResult(proc.returncode == 0, proc.returncode, proc.stdout or "", proc.stderr or "")


def which(name: str, extra_dirs: list[Path] | None = None, search_path: bool = True) -> Path | None:
    """Find an executable in ``extra_dirs``, then on PATH unless ``search_path`` is False
    (Windows extensions are tried automatically)."""
    for directory in extra_dirs or []:
        for candidate in _candidates(Path(directory), name):
            if candidate.is_file() and (IS_WINDOWS or os.access(candidate, os.X_OK)):
                return candidate
    if not search_path:
        return None
    found = shutil.which(name)
    return Path(found) if found else None


def _candidates(directory: Path, name: str):
    yield directory / name
    if IS_WINDOWS:
        for ext in (".exe", ".cmd", ".bat"):
            yield directory / f"{name}{ext}"


def stop_tree(proc: subprocess.Popen, wait_s: float = 10.0) -> None:
    """Stop a process and its children: SIGTERM to the process group (JVM shutdown hooks run, JFR
    and TornadoVM write their files), then a hard kill if it does not exit within ``wait_s``. On
    Windows there is no SIGTERM for console programs: taskkill asks the tree to end, then forces it."""
    import signal
    if proc.poll() is not None:
        return
    no_window = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        if IS_WINDOWS:
            subprocess.run(["taskkill", "/T", "/PID", str(proc.pid)], capture_output=True, creationflags=no_window)
            try:
                proc.wait(timeout=wait_s)
                return
            except subprocess.TimeoutExpired:
                subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True,
                               creationflags=no_window)
        else:
            os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.wait(timeout=wait_s)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
    except (OSError, ProcessLookupError):
        pass
