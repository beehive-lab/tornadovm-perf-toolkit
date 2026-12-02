# SPDX-License-Identifier: Apache-2.0
"""Profiler adapter interface.

An adapter contributes to one run of the application in up to three ways:
* ``tornado_flags`` / ``jvm_options``: options for the TornadoVM launcher / the JVM,
* ``wrap``: a command prefix (vendor profilers that launch the application themselves),
* ``env``: extra environment variables.
After the run, ``collect`` turns the raw output into artifacts and ``summarize`` extracts a
small, normalized summary for the in-app views:

    {"kernels": [{"name", "time_ns", "calls"}], "hot_methods": [{"method", "samples", "share"}],
     "metrics": {name: value}, "notes": [str]}
"""
from __future__ import annotations

import csv
import io
from dataclasses import asdict, dataclass, field
from pathlib import Path

from ..env.command import CommandResult, run
from ..models import Target, ToolStatus


@dataclass
class Artifact:
    tool: str
    kind: str  # profile | bytecodes | jfr | report | export | flamegraph | log
    path: str  # relative to the session folder
    label: str = ""

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class RunContext:
    session_dir: Path
    run_dir: Path  # folder of this run inside the session
    target: Target
    os_name: str
    tools: dict[str, ToolStatus]
    java_home: str = ""
    jfr_tool: str = ""
    options: dict = field(default_factory=dict)  # per-tool options, e.g. {"vtune": {"analysis": "hotspots"}}

    def rel(self, path: Path) -> str:
        return path.relative_to(self.session_dir).as_posix()

    def tool_path(self, tool_id: str) -> str:
        status = self.tools.get(tool_id)
        return status.path if status else ""

    def opt(self, tool_id: str, key: str, default=None):
        return self.options.get(tool_id, {}).get(key, default)


class ProfilerAdapter:
    id: str = ""
    name: str = ""
    wraps: bool = False  # launches the application itself (at most one per run)
    manual_capture: bool = False  # capture is triggered by the user in the vendor tool
    gui: str = ""  # executable name of the vendor GUI used by open_native

    def tornado_flags(self, ctx: RunContext) -> list[str]:
        return []

    def jvm_options(self, ctx: RunContext) -> list[str]:
        return []

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        return command

    def env(self, ctx: RunContext) -> dict[str, str]:
        return {}

    def collect(self, ctx: RunContext) -> list[Artifact]:
        return []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        return {}

    def native_command(self, path: Path, tool_path: str = "") -> list[str]:
        """Command that opens an artifact in the vendor GUI (empty if not applicable)."""
        return []

    def instructions(self, ctx: RunContext) -> list[str]:
        """Shown before a manual capture."""
        return []


def run_export(cmd: list[str], timeout: float = 600) -> CommandResult:
    return run(cmd, timeout=timeout)


def read_csv_rows(text: str) -> list[dict]:
    """Parse CSV text produced by vendor tools, skipping banner lines before the header."""
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.count(",") >= 2 and not line.startswith("#")), None)
    if start is None:
        return []
    return list(csv.DictReader(io.StringIO("\n".join(lines[start:]))))


def pick(row: dict, *names: str, default=""):
    """Get the first present column, matching case-insensitively and ignoring unit suffixes."""
    lowered = {k.lower().strip(): v for k, v in row.items() if k}
    for name in names:
        name = name.lower()
        if name in lowered:
            return lowered[name]
        for key, value in lowered.items():
            if key.startswith(name):
                return value
    return default


def to_float(value, default: float = 0.0) -> float:
    try:
        return float(str(value).replace(",", "").replace("%", "").strip())
    except (TypeError, ValueError):
        return default
