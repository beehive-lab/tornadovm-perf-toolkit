# SPDX-License-Identifier: Apache-2.0
"""Running a single Java class: a .java file (compiled by the toolkit) or a .class file."""
import json
import shutil
import subprocess
import sys

import pytest

from tornado_perf_core.discovery import discover
from tornado_perf_core.launch import check_main_class, prepare_java_file
from tornado_perf_core.models import JAVA_BASELINE
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, RunConfig, SessionStore
from tornado_perf_core.settings import Settings

pytestmark = pytest.mark.skipif(shutil.which("javac") is None or shutil.which("javap") is None, reason="needs a JDK")

MAIN = """package com.example.matmul;

public class MatrixMultiplication {
    public static void main(String[] args) {
        int n = Integer.parseInt(args[0]);
        System.out.println("result " + Helper.sum(n));
    }
}
"""
HELPER = """package com.example.matmul;

class Helper {
    static long sum(int n) { long s = 0; for (int i = 0; i < n; i++) s += i; return s; }
}
"""


@pytest.fixture
def source(tmp_path):
    folder = tmp_path / "My Project" / "src" / "com" / "example" / "matmul"  # a space, as on macOS
    folder.mkdir(parents=True)
    (folder / "MatrixMultiplication.java").write_text(MAIN)
    (folder / "Helper.java").write_text(HELPER)
    return folder / "MatrixMultiplication.java"


@pytest.fixture
def env(monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings())


def test_java_file_is_compiled_with_its_package_and_helpers(source, env, tmp_path):
    cfg = prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    assert cfg.mode == "classpath" and cfg.main_class == "com.example.matmul.MatrixMultiplication"
    out = subprocess.run(["java", "-cp", cfg.classpath, cfg.main_class, "4"], capture_output=True, text=True)
    assert out.stdout.strip() == "result 6"
    again = prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    assert again.classpath == cfg.classpath  # cached until a source changes


def test_compile_errors_are_shown(source, env):
    source.write_text(MAIN.replace("Helper.sum(n)", "Helper.missing(n)"))
    with pytest.raises(ValueError, match=r"(?s)Compiling MatrixMultiplication.java failed: .*missing"):
        prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)


def test_class_file_finds_its_root(source, env, tmp_path):
    out = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(out), *map(str, source.parent.glob("*.java"))], check=True)
    cls = out / "com" / "example" / "matmul" / "MatrixMultiplication.class"
    cfg = prepare_java_file(RunConfig(mode="file", java_file=str(cls), launcher="plain"), env)
    assert cfg.main_class == "com.example.matmul.MatrixMultiplication" and cfg.classpath == str(out)


def test_run_from_a_java_file(source, env, tmp_path):
    store = SessionStore(tmp_path / "sessions")
    cfg = RunConfig(name="mm", mode="file", java_file=str(source), app_args=["5"], launcher="plain")
    session = Runner(store).start(env, cfg, JAVA_BASELINE, [], wait=True)
    assert session.status == COMPLETED, session.message
    assert session.config["mode"] == "file"  # kept as given: re-run recompiles
    log = (store.path(session.id) / "pass-1" / "stdout.log").read_text()
    assert "result 10" in log


def test_wrong_classpath_names_the_right_folder(source, env, tmp_path):
    out = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(out), *map(str, source.parent.glob("*.java"))], check=True)
    package_folder = out / "com" / "example" / "matmul"
    problems = check_main_class(RunConfig(classpath=str(package_folder), launcher="plain",
                                          main_class="com.example.matmul.MatrixMultiplication"))
    assert problems and f"the classpath needs its root: {out}" in problems[0]
    assert check_main_class(RunConfig(classpath=str(out), main_class="com.example.matmul.MatrixMultiplication",
                                      launcher="plain")) == []


def test_cli_accepts_a_java_file(source, tmp_path, capsys, monkeypatch):
    from tornado_perf_core.cli import main
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}))
    code = main(["--json", "--settings", str(settings), "run", "--target", "java", "--launcher", "plain",
                 "--", str(source), "3"])
    data = json.loads(capsys.readouterr().out)
    assert code == 0, data
    assert data["session"]["config"]["java_file"] == str(source)


def test_tornadovm_source_in_java_profiling_is_explained(source, env):
    source.write_text(MAIN.replace("public class", "import uk.ac.manchester.tornado.api.TaskGraph;\n\npublic class"))
    with pytest.raises(ValueError, match="uses TornadoVM .*2 · TornadoVM profiling"):
        prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    with pytest.raises(ValueError, match="no TornadoVM SDK"):
        prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="tornado"), env)


def test_compiled_for_the_java_that_runs_it(source, env, tmp_path):
    """javac from the toolkit's JDK, but the tornado launcher starts an older java: --release."""
    import struct
    import sys
    if sys.platform.startswith("win"):
        pytest.skip("POSIX scripts")
    old_java = tmp_path / "jdk17" / "bin" / "java"
    old_java.parent.mkdir(parents=True)
    old_java.write_text('#!/bin/sh\necho \'openjdk version "17.0.9" 2023-10-17\' >&2\n')
    old_java.chmod(0o755)
    launcher = tmp_path / "tornado"
    launcher.write_text(f"#!/bin/sh\necho '{old_java} -server --add-modules ALL-SYSTEM'\n")
    launcher.chmod(0o755)
    env.tornado.launcher = [str(launcher)]
    cfg = prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="tornado"), env)
    cls = next(p for p in __import__("pathlib").Path(cfg.classpath).rglob("MatrixMultiplication.class"))
    major = struct.unpack(">H", cls.read_bytes()[6:8])[0]
    assert major == 61  # Java 17


def test_changing_the_jdk_recompiles(source, env, tmp_path):
    first = prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    stamp = __import__("pathlib").Path(first.classpath.split(__import__("os").pathsep)[0]) / ".compiled"
    stamp.write_text("an older JDK's key", encoding="utf-8")  # as if compiled by another javac
    before = stamp.stat().st_mtime_ns
    prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    assert stamp.read_text(encoding="utf-8") != "an older JDK's key" and stamp.stat().st_mtime_ns >= before


def test_tornadovm_built_for_jdk21_compiles_with_preview(source, env, monkeypatch):
    """TornadoVM's JDK 21 API jar uses preview features: javac is retried with --enable-preview."""
    from types import SimpleNamespace

    from tornado_perf_core import launch
    real, calls = launch.run, []

    def run(cmd, **kw):
        if "javac" in str(cmd[0]) and "-d" in cmd:
            calls.append(list(cmd))
            if "--enable-preview" not in cmd:
                return SimpleNamespace(ok=False, output="error: class file for tornado-api.jar(FloatArray.class) "
                                                         "uses preview features of Java SE 21.")
        return real(cmd, **kw)

    monkeypatch.setattr(launch, "run", run)
    cfg = prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="plain"), env)
    assert len(calls) == 2 and calls[1][1:3] == ["--enable-preview", "--release"]
    out = subprocess.run(["java", "--enable-preview", "-cp", cfg.classpath, cfg.main_class, "4"],
                         capture_output=True, text=True)
    assert out.stdout.strip() == "result 6"


def test_a_comparison_where_nothing_starts_fails(tmp_path):
    from tornado_perf_core.models import Target
    from tornado_perf_core.sessions import FAILED
    env = discover(Settings())
    runner = Runner(SessionStore(tmp_path / "sessions"))
    bad = RunConfig(mode="file", java_file=str(tmp_path / "Missing.java"), launcher="plain")
    s = runner.start_comparison(env, bad, [JAVA_BASELINE], [], wait=True)
    s = runner.store.get(s.id)
    assert s.status == FAILED and "does not exist" in s.message


@pytest.mark.parametrize("printed", [("java", "-server", "-Dx=1"), ("-server", "-Dx=1")])
def test_runtime_java_when_the_launcher_prints_no_path(env, monkeypatch, tmp_path, printed):
    """`tornado --printJavaFlags` may print a bare `java`, or no java at all: the launcher then runs
    $JAVA_HOME/bin/java, and every launch gets the JDK the toolkit reports as JAVA_HOME. The classes
    must be compiled for that Java, so it has to be found (not the shell's JAVA_HOME)."""
    from types import SimpleNamespace

    from tornado_perf_core import launch
    home = tmp_path / "jdk25"
    (home / "bin").mkdir(parents=True)
    fake = home / "bin" / "java"
    fake.write_text("#!/bin/sh\necho 'openjdk version \"25.0.1\"' >&2\n")
    fake.chmod(0o755)
    monkeypatch.setenv("JAVA_HOME", str(tmp_path / "shell-jdk"))  # the shell's: not what the launches use
    monkeypatch.setattr(launch, "_printed_command", lambda *a: printed)
    toolkit_jdk = SimpleNamespace(home=str(home), java=str(fake))
    tornado_env = SimpleNamespace(tornado=SimpleNamespace(launcher=["tornado"], sdk=""), jdk=toolkit_jdk)
    java = launch.runtime_java(RunConfig(launcher="tornado"), tornado_env)
    assert java == str(fake)
    if sys.platform != "win32":
        assert launch.java_major(java) == 25


def test_compiled_for_the_older_of_the_launcher_and_the_jdk(source, env, monkeypatch):
    """With a space in a path the run switches from the tornado launcher to java + TornadoVM's
    flags, so the classes must load on both Javas: e.g. JDK 27 in Settings, TornadoVM on 25."""
    from tornado_perf_core import launch
    javac = launch._jdk_tool(env, "javac")
    real_major = launch.java_major(javac)
    monkeypatch.setattr(launch, "runtime_java", lambda config, e: "/fake/tornado-java")
    monkeypatch.setattr(launch, "java_major",
                        lambda exe: {"/fake/tornado-java": real_major, javac: real_major}.get(exe, real_major - 1))
    calls = []
    real_run = launch.run
    monkeypatch.setattr(launch, "run", lambda cmd, **kw: (calls.append(list(map(str, cmd))), real_run(cmd, **kw))[1])
    prepare_java_file(RunConfig(mode="file", java_file=str(source), launcher="tornado"), env)
    compile_cmd = next(c for c in calls if "-d" in c)
    assert compile_cmd[1:3] == ["--release", str(real_major - 1)]


def test_old_example_projects_run_the_java_file(tmp_path):
    """The MatMul example used to be compiled once, when created, with the Settings JDK: after
    switching JDKs the old classes stayed. Saved projects now run MatMul.java itself."""
    import json as _json
    from tornado_perf_core.projects import ProjectStore
    folder = tmp_path / "examples" / "matmul"
    (folder / "classes").mkdir(parents=True)
    (folder / "MatMul.java").write_text("public class MatMul {}")
    store = ProjectStore(tmp_path / "projects")
    (tmp_path / "projects").mkdir(exist_ok=True)
    (tmp_path / "projects" / "matmul-example-abc123.json").write_text(_json.dumps({
        "id": "matmul-example-abc123", "name": "MatMul example", "source": "manual", "folder": str(folder),
        "config": {"mode": "classpath", "classpath": str(folder / "classes"), "main_class": "MatMul"}}))
    project = store.get("matmul-example-abc123")
    assert project.config["mode"] == "file" and project.config["java_file"] == str(folder / "MatMul.java")
    assert store.list()[0].config["mode"] == "file"


def test_hint_names_the_two_javas():
    from tornado_perf_core.runner import _class_version_hint
    text = ("java.lang.UnsupportedClassVersionError: MatMul has been compiled by a more recent version of the Java "
            "Runtime (class file version 71.0), this version of the Java Runtime only recognizes class file "
            "versions up to 69.0")
    hint = _class_version_hint(text)
    assert "Java 27" in hint and "Java 25" in hint and "--release 25" in hint


def test_a_macos_jdk_bundle_folder_is_accepted(tmp_path):
    from tornado_perf_core.env.jdk_probe import jdk_home
    bundle = tmp_path / "25.0.2-tem"
    (bundle / "Contents" / "Home" / "bin").mkdir(parents=True)
    (bundle / "Contents" / "Home" / "bin" / "java").write_text("", encoding="utf-8")  # a JDK has bin/java
    assert jdk_home(str(bundle)) == str(bundle / "Contents" / "Home")
    assert jdk_home(str(bundle / "Contents" / "Home")) == str(bundle / "Contents" / "Home")
