# SPDX-License-Identifier: Apache-2.0
"""Running a single Java class: a .java file (compiled by the toolkit) or a .class file."""
import json
import shutil
import subprocess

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
