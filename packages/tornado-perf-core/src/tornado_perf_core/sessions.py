# SPDX-License-Identifier: Apache-2.0
"""Sessions: one folder per run (or import, or comparison) with metadata and artifacts.

    <sessions>/<id>/
        session.json      metadata, run configuration, environment snapshot, artifacts, summaries
        pass-1/           one folder per application launch (stdout.log, stderr.log, tool output)
        imported/         files imported by the user
"""
from __future__ import annotations

import json
import shutil
import uuid
import zipfile
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from .adapters import ADAPTERS, Artifact
from .names import SAFE_ID, slug

MAX_ZIP_FILES = 20_000
MAX_ZIP_BYTES = 8 * 2**30  # unpacked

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
    max_repetitions: int = 0  # adaptive: launch more (up to this) until the mean is precise (runner.precise)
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
    # where it came from when not recorded here: "zip:<file>" or "remote:<host>". Such sessions
    # are someone else's: their commands are shown and confirmed before a re-run.
    origin: str = ""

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


def safe_relative(rel) -> bool:
    """A path inside a session folder: relative, without '..', a drive or a backslash root."""
    from pathlib import PurePosixPath, PureWindowsPath
    text = str(rel or "")
    if not text or "\x00" in text:
        return False
    for pure in (PurePosixPath(text), PureWindowsPath(text)):
        if pure.is_absolute() or pure.anchor or ".." in pure.parts:
            return False
    return True


JFR_PRIVATE_EVENTS = ("jdk.InitialEnvironmentVariable", "jdk.InitialSystemProperty")
REDACTED = "<redacted>"


def _redacted(data: dict) -> dict:
    """session.json for sharing: the values of environment variables set for the run are hidden."""
    config = dict(data.get("config") or {})
    if isinstance(config.get("env"), dict):
        config["env"] = {k: REDACTED for k in config["env"]}
    return {**data, "config": config}


def _checked(session: "Session") -> "Session":
    """session.json can come from someone else (zip, server): every artifact path must stay inside
    the session folder (all readers join it to the folder), others are dropped."""
    session.artifacts = [a for a in session.artifacts if isinstance(a, dict) and safe_relative(a.get("path"))]
    session.passes = [p for p in session.passes if isinstance(p, dict)
                      and (not p.get("dir") or safe_relative(p.get("dir")))]
    return session


SESSION_ID = SAFE_ID  # starts with a letter or digit: no '.', '..', '.hidden'


class SessionStore:
    def __init__(self, root: Path):
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)

    def path(self, session_id: str) -> Path:
        """The folder of a session. Ids come from files others can send (zips, servers), so
        only plain names directly inside the store are accepted: never '.', '..' or a path."""
        if not isinstance(session_id, str) or not SESSION_ID.fullmatch(session_id):
            raise ValueError(f"invalid session id: {session_id!r}")
        folder = self.root / session_id
        if folder.resolve().parent != self.root.resolve():
            raise ValueError(f"invalid session id: {session_id!r}")
        return folder

    def artifact_path(self, session_id: str, rel: str) -> Path:
        """A file of a session; ``rel`` comes from session.json and must stay inside the folder."""
        folder = self.path(session_id).resolve()
        target = (folder / rel).resolve()
        if target != folder and folder not in target.parents:
            raise ValueError(f"{rel!r} is outside the session folder")
        return target

    def valid_ids(self, ids) -> list[str]:
        """The ids that are well-formed (others, e.g. from a crafted session.json, are dropped)."""
        out = []
        for sid in ids or []:
            try:
                self.path(sid)
            except ValueError:
                continue
            out.append(sid)
        return out

    def create(self, name: str, kind: str = "run", **fields) -> Session:
        stamp = datetime.now(timezone.utc)
        session_id = f"{stamp:%Y%m%d-%H%M%S}-{slug(name, 'session')}-{uuid.uuid4().hex[:4]}"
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
        return _checked(Session.from_dict(json.loads((self.path(session_id) / "session.json").read_text(
            encoding="utf-8"))))

    def list(self) -> list[Session]:
        sessions = []
        for meta in self.root.glob("*/session.json"):
            try:
                sessions.append(_checked(Session.from_dict(json.loads(meta.read_text(encoding="utf-8")))))
            except (OSError, json.JSONDecodeError, TypeError):
                continue
        return sorted(sessions, key=lambda s: s.created, reverse=True)

    def delete(self, session_id: str) -> None:
        folder = self.path(session_id)  # raises for anything but a plain session name
        if folder.is_symlink():
            folder.unlink()
        else:
            shutil.rmtree(folder, ignore_errors=True)

    def export_zip(self, session_id: str, dest: Path, jfr_tool: str = "", notes: list | None = None) -> Path:
        """Zip a session to share it. What may hold secrets is cleaned: the values of environment
        variables in its configuration are replaced, and JFR recordings lose the events that copy
        the process environment and system properties (with the JDK's ``jfr scrub``, JDK 19+;
        without it, a note says the recordings are included as they are)."""
        import subprocess
        import tempfile
        notes = notes if notes is not None else []
        src = self.path(session_id)
        dest = Path(dest)
        raw_jfr = []
        with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as zf:
            for file in sorted(src.rglob("*")):
                if not file.is_file() or file.is_symlink():
                    continue
                arc = Path(session_id) / file.relative_to(src)
                if file.name == "session.json" and file.parent == src:
                    zf.writestr(str(arc).replace("\\", "/"), json.dumps(_redacted(json.loads(
                        file.read_text(encoding="utf-8"))), indent=2, default=str))
                elif file.suffix.lower() == ".jfr":
                    clean = Path(tmp) / f"{len(raw_jfr)}-{file.name}"
                    ok = False
                    if jfr_tool:
                        try:
                            ok = subprocess.run([jfr_tool, "scrub", "--exclude-events", ",".join(JFR_PRIVATE_EVENTS),
                                                 str(file), str(clean)], capture_output=True, timeout=600).returncode == 0
                        except (OSError, subprocess.TimeoutExpired):
                            ok = False
                    if ok and clean.is_file():
                        zf.write(clean, arc)
                    else:
                        zf.write(file, arc)
                        raw_jfr.append(file.name)
                else:
                    zf.write(file, arc)
        if raw_jfr:
            notes.append(f"{len(raw_jfr)} JFR recording(s) are included as recorded: they contain the application's "
                         "environment variables and system properties (scrubbing them needs the jfr tool of JDK 19+).")
        return dest

    def import_zip(self, archive: Path, exist_ok: bool = False) -> Session:
        """Add a session exported with :meth:`export_zip`. Unpacked into a temporary folder and
        checked (one session folder, a session.json whose id matches, size limits) before it
        is moved into the store."""
        import tempfile
        with zipfile.ZipFile(archive) as zf:
            infos = zf.infolist()
            names = [i.filename for i in infos]
            top = {n.split("/", 1)[0] for n in names}
            if len(top) != 1 or any(".." in Path(n).parts or n.startswith(("/", "\\")) or ":" in n for n in names):
                raise ValueError("Not a session archive")
            if len(infos) > MAX_ZIP_FILES or sum(i.file_size for i in infos) > MAX_ZIP_BYTES:
                raise ValueError(f"The archive is too large (over {MAX_ZIP_FILES} files or "
                                 f"{MAX_ZIP_BYTES // 2**30} GB unpacked).")
            session_id = top.pop()
            target = self.path(session_id)  # rejects '..' and other unsafe names
            if target.exists():
                if exist_ok:
                    return self.get(session_id)
                raise ValueError(f"Session {session_id} already exists")
            with tempfile.TemporaryDirectory(dir=self.root, prefix=".import-") as tmp:
                zf.extractall(tmp)
                meta = Path(tmp) / session_id / "session.json"
                try:
                    data = json.loads(meta.read_text(encoding="utf-8"))
                except (OSError, json.JSONDecodeError):
                    raise ValueError("Not a session archive (no readable session.json)") from None
                if data.get("id") != session_id:
                    raise ValueError("Not a session archive (session.json names another session)")
                data["origin"] = data.get("origin") or f"zip:{Path(archive).name}"
                meta.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
                shutil.move(str(Path(tmp) / session_id), str(target))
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
