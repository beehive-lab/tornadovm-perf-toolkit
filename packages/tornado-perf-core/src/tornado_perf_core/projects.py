# SPDX-License-Identifier: Apache-2.0
"""Projects: a saved application setup (how to launch it) plus its run history.

A project is created from what Java developers already have:
* a Maven or Gradle project folder (runtime classpath from the build tool, main classes from sources),
* a runnable JAR (Main-Class from the manifest),
* a classes folder plus an optional ``lib/`` folder of JARs.
"""
from __future__ import annotations

import json
import os
import re
import tempfile
import uuid
import zipfile
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from .env.command import IS_WINDOWS, run, which
from .names import check_id, slug
from .sessions import RunConfig, Session, SessionStore

SEP = os.pathsep


@dataclass
class Project:
    id: str
    name: str
    source: str  # maven | gradle | jar | classes | manual
    folder: str = ""
    created: str = ""
    config: dict = field(default_factory=dict)  # RunConfig
    main_classes: list[str] = field(default_factory=list)  # candidates found during detection
    known_tasks: list[str] = field(default_factory=list)  # "graph.task" names seen in results
    notes: list[str] = field(default_factory=list)

    def run_config(self) -> RunConfig:
        cfg = RunConfig.from_dict(self.config)
        cfg.project = self.id
        if not cfg.name or cfg.name == "run":
            cfg.name = self.name
        return cfg

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict) -> "Project":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})


# -- detection ---------------------------------------------------------------------------------

_MAIN_RE = re.compile(r"public\s+static\s+void\s+main\s*\(")
_PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.M)


def find_main_classes(source_roots: list[Path], limit: int = 50) -> list[str]:
    """Fully qualified names of classes with a ``main`` method, found in Java sources."""
    found = []
    for root in source_roots:
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*.java")):
            try:
                text = path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            if _MAIN_RE.search(text):
                pkg = _PACKAGE_RE.search(text)
                found.append(f"{pkg.group(1)}.{path.stem}" if pkg else path.stem)
                if len(found) >= limit:
                    return found
    return found


def jar_main_class(jar: Path) -> str:
    try:
        with zipfile.ZipFile(jar) as zf:
            manifest = zf.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
    except (OSError, KeyError, zipfile.BadZipFile):
        return ""
    # Manifest lines may be continued on the next line with a leading space.
    manifest = manifest.replace("\r\n", "\n").replace("\n ", "")
    match = re.search(r"^Main-Class:\s*(\S+)", manifest, re.M)
    return match.group(1) if match else ""


def _tool(folder: Path, wrapper: str, fallback: str) -> list[str]:
    script = folder / (wrapper + (".cmd" if IS_WINDOWS and wrapper == "mvnw" else ".bat" if IS_WINDOWS else ""))
    if script.is_file():
        return ["cmd", "/c", str(script)] if IS_WINDOWS else [str(script)]
    exe = which(fallback)
    return [str(exe)] if exe else []


def maven_classpath(folder: Path, timeout: float = 600) -> tuple[str, list[str]]:
    """Runtime classpath of a Maven project: target/classes + dependencies (needs a prior build)."""
    notes = []
    mvn = _tool(folder, "mvnw", "mvn")
    deps = ""
    if mvn:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "cp.txt"
            res = run([*mvn, "-q", "dependency:build-classpath", "-Dmdep.includeScope=runtime",
                       f"-Dmdep.outputFile={out}"], timeout=timeout, cwd=str(folder))
            if res.ok and out.is_file():
                deps = out.read_text(encoding="utf-8").strip()
            else:
                notes.append("Could not get dependencies from Maven: " + res.output.strip()[-300:])
    else:
        notes.append("Maven not found (no mvnw and no mvn on PATH): add dependency JARs manually.")
    classes = folder / "target" / "classes"
    if not classes.is_dir():
        notes.append("target/classes not found: build the project first (mvn package).")
    return SEP.join(p for p in [str(classes), deps] if p), notes


_GRADLE_INIT = """
allprojects {
    tasks.register("tornadoPerfClasspath") {
        doLast {
            def ss = project.extensions.findByName("sourceSets")
            if (ss != null && ss.findByName("main") != null) {
                println("TORNADO_PERF_CP=" + ss.main.runtimeClasspath.asPath)
            }
        }
    }
}
"""


def gradle_classpath(folder: Path, timeout: float = 600) -> tuple[str, list[str]]:
    notes = []
    gradle = _tool(folder, "gradlew", "gradle")
    if not gradle:
        return "", ["Gradle not found (no gradlew and no gradle on PATH): set the classpath manually."]
    with tempfile.TemporaryDirectory() as tmp:
        init = Path(tmp) / "tornado-perf.gradle"
        init.write_text(_GRADLE_INIT, encoding="utf-8")
        res = run([*gradle, "-q", "--init-script", str(init), "tornadoPerfClasspath"], timeout=timeout,
                  cwd=str(folder))
    paths = [line.split("=", 1)[1].strip() for line in res.stdout.splitlines() if line.startswith("TORNADO_PERF_CP=")]
    if not paths:
        notes.append("Could not get the classpath from Gradle: " + res.output.strip()[-300:])
    return SEP.join(p for p in paths if p), notes


def detect(path: str | Path, run_build_tool: bool = True) -> Project:
    """Create (but do not save) a project from a folder or JAR."""
    path = Path(path).expanduser().resolve()
    name = path.stem if path.is_file() else path.name
    project = Project(id="", name=name, source="manual", folder=str(path if path.is_dir() else path.parent))
    cfg = RunConfig(name=name, working_dir=project.folder)
    if path.is_file() and path.suffix.lower() == ".jar":
        project.source = "jar"
        cfg.mode, cfg.jar = "jar", str(path)
        main = jar_main_class(path)
        if main:
            project.main_classes = [main]
        else:
            cfg.mode, cfg.classpath = "classpath", str(path)
            project.notes.append("The JAR has no Main-Class; choose the main class.")
    elif (path / "pom.xml").is_file():
        project.source = "maven"
        cfg.classpath, notes = maven_classpath(path) if run_build_tool else (str(path / "target" / "classes"), [])
        project.notes += notes
        project.main_classes = find_main_classes([path / "src" / "main" / "java"])
    elif (path / "build.gradle").is_file() or (path / "build.gradle.kts").is_file():
        project.source = "gradle"
        cfg.classpath, notes = gradle_classpath(path) if run_build_tool else ("", [])
        if not cfg.classpath:
            cfg.classpath = str(path / "build" / "classes" / "java" / "main")
        project.notes += notes
        project.main_classes = find_main_classes([path / "src" / "main" / "java"])
    elif path.is_dir():
        project.source = "classes"
        lib = path.parent / "lib" if not (path / "lib").is_dir() else path / "lib"
        parts = [str(path)] + ([str(lib / "*")] if lib.is_dir() else [])
        cfg.classpath = SEP.join(parts)
        project.main_classes = find_main_classes([path])  # sources next to classes, if any
    else:
        raise ValueError(f"{path} is not a JAR or a folder")
    if project.main_classes and cfg.mode == "classpath":
        cfg.main_class = project.main_classes[0]
    project.config = asdict(cfg)
    return project


# -- store -------------------------------------------------------------------------------------

class ProjectStore:
    def __init__(self, root: Path):
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)

    def _path(self, project_id: str) -> Path:
        return self.root / f"{check_id(project_id, 'project id')}.json"

    def save(self, project: Project) -> Project:
        if not project.id:
            project.id = f"{slug(project.name, 'project', 30)}-{uuid.uuid4().hex[:6]}"
            project.created = datetime.now(timezone.utc).isoformat(timespec="seconds")
        cfg = dict(project.config)
        cfg["project"] = project.id
        project.config = cfg
        tmp = self._path(project.id).with_suffix(".tmp")
        tmp.write_text(json.dumps(project.to_dict(), indent=2), encoding="utf-8")
        tmp.replace(self._path(project.id))
        return project

    def get(self, project_id: str) -> Project:
        return upgrade(Project.from_dict(json.loads(self._path(project_id).read_text(encoding="utf-8"))))

    def list(self) -> list[Project]:
        projects = []
        for f in self.root.glob("*.json"):
            try:
                projects.append(upgrade(Project.from_dict(json.loads(f.read_text(encoding="utf-8")))))
            except (OSError, json.JSONDecodeError, TypeError):
                continue
        return sorted(projects, key=lambda p: p.created, reverse=True)

    def delete(self, project_id: str) -> None:
        self._path(project_id).unlink(missing_ok=True)

    def history(self, project_id: str, sessions: SessionStore) -> list[Session]:
        """Sessions of a project, newest first (comparison children are grouped under their parent)."""
        return [s for s in sessions.list() if s.project == project_id and not s.parent]

    def learn_tasks(self, project: Project, session: Session) -> Project:
        """Remember the TornadoVM task names seen in a session's results."""
        names = list(project.known_tasks)
        for k in session.summaries.get("tornado-profiler", {}).get("kernels", []):
            if k.get("name") and k["name"] not in names:
                names.append(k["name"])
        for t in session.summaries.get("tornado-bytecodes", {}).get("tasks", []):
            if t and t not in names:
                names.append(t)
        if names != project.known_tasks:
            project.known_tasks = names
            self.save(project)
        return project


def previous_run(sessions: SessionStore, session: Session) -> Session | None:
    """The latest earlier completed run of the same project on the same target."""
    if not session.project:
        return None
    for s in sessions.list():  # newest first
        if (s.id != session.id and s.project == session.project and s.kind == session.kind
                and session.kind in ("run", "trace") and s.status == "completed"
                and s.created <= session.created and s.target.get("key") == session.target.get("key")):
            return s
    return None


def upgrade(project: Project) -> Project:
    """Projects saved by older versions. The MatMul example used to be compiled once, when it was
    created, with the Settings JDK (e.g. 27) and no --release: TornadoVM's JDK (e.g. 25) could not
    load the classes. It now runs MatMul.java itself, compiled for the Java that runs it."""
    cfg = project.config or {}
    src = Path(project.folder) / "MatMul.java" if project.folder else None
    if (cfg.get("mode", "classpath") == "classpath" and cfg.get("main_class") == "MatMul" and src and src.is_file()
            and Path(cfg.get("classpath") or "") == Path(project.folder) / "classes"):
        project.config = {**cfg, "mode": "file", "java_file": str(src), "classpath": "", "main_class": ""}
    return project
