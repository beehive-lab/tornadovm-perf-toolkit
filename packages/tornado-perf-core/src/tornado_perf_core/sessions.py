# SPDX-License-Identifier: Apache-2.0
"""Sessions: one folder per run (or import, or comparison) with metadata and artifacts.

    <sessions>/<id>/
        session.json      metadata, run configuration, environment snapshot, artifacts, summaries
        pass-1/           one folder per application launch (stdout.log, stderr.log, tool output)
        imported/         files imported by the user
"""
from __future__ import annotations

import json
import re
import shutil
import uuid
import zipfile
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from .adapters import ADAPTERS, Artifact

PENDING, RUNNING, COMPLETED, FAILED, CANCELLED, IMPORTED = (
    "pending", "running", "completed", "failed", "cancelled", "imported")


@dataclass
class RunConfig:
    name: str = "run"
    mode: str = "classpath"  # classpath | file | jar | module | command | jmh
    java_file: str = ""  # mode "file": a .java (compiled by the toolkit) or .class file
    launcher: str = "tornado"  # tornado: TornadoVM launcher; java: java + TornadoVM's JVM flags; plain: java only
    classpath: str = ""
    main_class: str = ""
    jar: str = ""
    module: str = ""  # e.g. tornado.examples/uk.ac.manchester.tornado.examples.compute.MatrixMultiplication1D
    command: str = ""  # mode "command": full command line with {tornado_flags} {jvm_options} {device}
    app_args: list[str] = field(default_factory=list)
    args_style: str = "params"  # params: pass app arguments as --params "..."; positional: after the main class
    jvm_options: list[str] = field(default_factory=list)
    device_tasks: list[str] = field(default_factory=list)  # "graph.task" names -> -D<name>.device=<id>
    baseline_args: list[str] = field(default_factory=list)  # extra app arguments for the plain-Java run
    working_dir: str = ""
    env: dict[str, str] = field(default_factory=dict)
    timeout_s: float = 3600.0
    combine_passes: bool = False  # run vendor profilers in the same launch as TornadoVM/JVM sources
    tool_options: dict = field(default_factory=dict)
    repetitions: int = 1  # measured launches of the reference pass (wall time: median of these)
    warmup_runs: int = 0  # extra launches before the measured ones, excluded from statistics
    project: str = ""  # project id this configuration belongs to
    sweep_value: str = ""  # value of the swept parameter, for runs that belong to a sweep
    jmh_args: list[str] = field(default_factory=list)  # mode "jmh": benchmark regex and JMH options

    @classmethod
    def from_dict(cls, data: dict) -> "RunConfig":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})


@dataclass
class Session:
    id: str
    name: str
    kind: str = "run"  # run | import | comparison | sweep | attach
    created: str = ""
    status: str = PENDING
    target: dict = field(default_factory=dict)
    tools: list[str] = field(default_factory=list)
    config: dict = field(default_factory=dict)
    environment: dict = field(default_factory=dict)
    passes: list[dict] = field(default_factory=list)  # command, exit_code, wall_time_s, tools
    artifacts: list[dict] = field(default_factory=list)
    summaries: dict = field(default_factory=dict)  # tool id -> normalized summary
    children: list[str] = field(default_factory=list)  # comparison -> run sessions
    parent: str = ""
    message: str = ""
    project: str = ""

    @property
    def wall_times(self) -> list[float]:
        """Measured wall times of the reference pass (warm-up launches excluded)."""
        for p in self.passes:
            if p.get("exit_code") == 0:
                return list(p.get("wall_times") or [p.get("wall_time_s")])
        return []

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict) -> "Session":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})

    @property
    def wall_time_s(self) -> float | None:
        """Median wall time of the reference pass (TornadoVM/JVM sources, lowest overhead)."""
        times = sorted(t for t in self.wall_times if t is not None)
        if not times:
            return None
        mid = len(times) // 2
        return times[mid] if len(times) % 2 else (times[mid - 1] + times[mid]) / 2

    @property
    def wall_time_cv(self) -> float | None:
        """Coefficient of variation of the measured wall times (None for fewer than 2 runs)."""
        times = [t for t in self.wall_times if t is not None]
        if len(times) < 2:
            return None
        mean = sum(times) / len(times)
        var = sum((t - mean) ** 2 for t in times) / (len(times) - 1)
        return (var ** 0.5) / mean if mean > 0 else None


def _slug(text: str) -> str:
    return re.sub(r"[^a-zA-Z0-9]+", "-", text).strip("-").lower()[:40] or "session"


class SessionStore:
    def __init__(self, root: Path):
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)

    def path(self, session_id: str) -> Path:
        if not re.fullmatch(r"[\w.-]+", session_id):
            raise ValueError(f"invalid session id: {session_id!r}")
        return self.root / session_id

    def create(self, name: str, kind: str = "run", **fields) -> Session:
        stamp = datetime.now(timezone.utc)
        session_id = f"{stamp:%Y%m%d-%H%M%S}-{_slug(name)}-{uuid.uuid4().hex[:4]}"
        session = Session(id=session_id, name=name, kind=kind, created=stamp.isoformat(timespec="microseconds"), **fields)
        self.path(session_id).mkdir(parents=True)
        self.save(session)
        return session

    def save(self, session: Session) -> None:
        target = self.path(session.id) / "session.json"
        tmp = target.with_suffix(".tmp")
        tmp.write_text(json.dumps(session.to_dict(), indent=2, default=str), encoding="utf-8")
        tmp.replace(target)

    def get(self, session_id: str) -> Session:
        return Session.from_dict(json.loads((self.path(session_id) / "session.json").read_text(encoding="utf-8")))

    def list(self) -> list[Session]:
        sessions = []
        for meta in self.root.glob("*/session.json"):
            try:
                sessions.append(Session.from_dict(json.loads(meta.read_text(encoding="utf-8"))))
            except (OSError, json.JSONDecodeError, TypeError):
                continue
        return sorted(sessions, key=lambda s: s.created, reverse=True)

    def delete(self, session_id: str) -> None:
        shutil.rmtree(self.path(session_id), ignore_errors=True)

    def export_zip(self, session_id: str, dest: Path) -> Path:
        src = self.path(session_id)
        dest = Path(dest)
        with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as zf:
            for file in src.rglob("*"):
                if file.is_file():
                    zf.write(file, Path(session_id) / file.relative_to(src))
        return dest

    def import_zip(self, archive: Path, exist_ok: bool = False) -> Session:
        with zipfile.ZipFile(archive) as zf:
            names = zf.namelist()
            top = {n.split("/", 1)[0] for n in names}
            if len(top) != 1 or any(".." in Path(n).parts for n in names):
                raise ValueError("Not a session archive")
            session_id = top.pop()
            if self.path(session_id).exists():
                if exist_ok:
                    return self.get(session_id)
                raise ValueError(f"Session {session_id} already exists")
            zf.extractall(self.root)
        return self.get(session_id)

    # -- imports ---------------------------------------------------------------------------------

    def import_file(self, src: Path, tool: str | None = None, session_id: str | None = None) -> Session:
        """Add an existing profiler output to a (new) session and summarize it."""
        src = Path(src)
        tool = tool or detect_tool(src)
        if tool not in ADAPTERS:
            raise ValueError(f"Cannot tell which tool produced {src.name}; choose it explicitly.")
        session = self.get(session_id) if session_id else self.create(src.stem, kind="import", status=IMPORTED)
        dest_dir = self.path(session.id) / "imported"
        dest_dir.mkdir(exist_ok=True)
        dest = dest_dir / src.name
        if src.is_dir():
            shutil.copytree(src, dest, dirs_exist_ok=True)
        else:
            shutil.copy2(src, dest)
        kind = {"tornado-profiler": "profile", "tornado-bytecodes": "bytecodes", "jfr": "jfr",
                "async-profiler": "flamegraph"}.get(tool, "report")
        rel = dest.relative_to(self.path(session.id)).as_posix()
        session.artifacts.append(Artifact(tool, kind, rel, f"Imported {src.name}").to_dict())
        if tool not in session.tools:
            session.tools.append(tool)
        self.resummarize(session)
        return session

    def resummarize(self, session: Session) -> Session:
        base = self.path(session.id)
        for tool in session.tools:
            artifacts = [Artifact(**a) for a in session.artifacts if a["tool"] == tool]
            try:
                session.summaries[tool] = ADAPTERS[tool].summarize(base, artifacts)
            except Exception as exc:  # a broken file must not break the session list
                session.summaries[tool] = {"notes": [f"Could not summarize: {exc}"]}
        self.save(session)
        return session


def detect_tool(path: Path) -> str:
    name = path.name.lower()
    if name.endswith((".nsys-rep", ".qdrep")):
        return "nsight-systems"
    if name.endswith(".jfr"):
        return "jfr"
    if name.endswith(".rgp"):
        return "rgp"
    if name.endswith(".collapsed"):
        return "async-profiler"
    if name.endswith(".json") and not path.is_dir():
        try:
            head_json = path.read_text(encoding="utf-8", errors="replace")[:4000]
        except OSError:
            head_json = ""
        if '"primaryMetric"' in head_json and '"benchmark"' in head_json:
            return "jmh"
    if path.is_dir():
        return "vtune" if (path / "config").exists() or any(path.glob("*.vtune")) else ""
    try:
        head = path.read_text(encoding="utf-8", errors="replace")[:200_000]
    except OSError:
        return ""
    if "Interpreter instance running bytecodes" in head:
        return "tornado-bytecodes"
    if "TOTAL_TASK_GRAPH_TIME" in head or head.lstrip().startswith("Task Graph,"):
        return "tornado-profiler"
    return ""
