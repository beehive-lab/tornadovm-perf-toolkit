# SPDX-License-Identifier: Apache-2.0
import shutil
import sys
from pathlib import Path

import pytest

from tornado_perf_core.comparison import compare
from tornado_perf_core.correlation import correlate, simple_name
from tornado_perf_core.discovery import discover
from tornado_perf_core.models import JAVA_BASELINE
from tornado_perf_core.runner import Runner, build_command, plan_passes
from tornado_perf_core.sessions import COMPLETED, FAILED, RunConfig, SessionStore, detect_tool
from tornado_perf_core.settings import Settings

DATA = Path(__file__).parent / "data"
PULSE_EXAMPLE = Path(__file__).resolve().parents[2] / "tornadovm-pulse" / "example_logs" / "prof.json"


@pytest.fixture
def sdk(tmp_path):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("fake_tornado.py", "devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    (root / "bin" / "fake_tornado.py").rename(root / "bin" / "tornado.py")
    (root / "etc").mkdir()
    (root / "etc" / "tornado.backend").write_text("tornado.backends=opencl-backend,ptx-backend,spirv-backend\n")
    return root


@pytest.fixture
def env(sdk, monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings(tornado_sdk=str(sdk)))


@pytest.fixture
def store(tmp_path):
    return SessionStore(tmp_path / "sessions")


def test_discovers_fake_sdk(env):
    assert env.tornado.found and env.tornado.version == "1.1.1-dev"
    assert env.tornado.backends == ["opencl", "ptx", "spirv"]
    assert len(env.tornado.targets) == 5
    assert env.tools["tornado-profiler"].installed


def test_plan_passes():
    assert [p.tools for p in plan_passes(["tornado-profiler", "jfr", "nsight-systems", "vtune"])] == \
        [["tornado-profiler", "jfr"], ["nsight-systems"], ["vtune"]]
    assert plan_passes(["tornado-profiler", "nsight-systems"], combine=True)[0].wrapper == "nsight-systems"
    with pytest.raises(ValueError):
        plan_passes(["nsight-systems", "vtune"], combine=True)


def test_build_command_variants(env):
    target = env.target("ptx:2:0")
    cfg = RunConfig(classpath="app.jar", main_class="demo.Main", app_args=["--size", "512", "--dev", "{device}"],
                    device_tasks=["s0.t0"], jvm_options=["-Xmx2g"])
    cmd = build_command(cfg, target, ["tornado"], ["--printBytecodes"], ["-XX:+X"])
    # "=" forms: the launcher's argparse would read a value starting with "-" as a missing value
    assert cmd == ["tornado", "--printBytecodes", "--jvm=-Xmx2g -XX:+X -Ds0.t0.device=2:0", "-cp", "app.jar",
                   "demo.Main", "--params=--size 512 --dev 2:0"]
    base = build_command(RunConfig(mode="jar", jar="a.jar", baseline_args=["--seq"], args_style="positional"),
                         JAVA_BASELINE, ["tornado"], ["--printBytecodes"], [])
    assert base == ["tornado", "-jar", "a.jar", "--seq"]
    custom = build_command(RunConfig(mode="command", command="run.sh {tornado_flags} --device {device}"), target,
                           [], ["--enableProfiler", "silent"], [])
    assert custom == ["run.sh", "--enableProfiler", "silent", "--device", "2:0"]


def test_run_session_with_profiler_and_bytecodes(env, store):
    runner = Runner(store)
    cfg = RunConfig(name="demo", main_class="demo.Main", device_tasks=["compute.mxm"])
    session = runner.start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "tornado-bytecodes"], wait=True)
    assert session.status == COMPLETED, session.message
    assert session.wall_time_s and session.wall_time_s > 0
    pulse = session.summaries["tornado-profiler"]
    assert pulse["metrics"]["kernel_time"] == pytest.approx(5 * 600_000 * 0.4)
    assert pulse["kernels"][0]["method"] == "demo.MatMul.matrixMultiplication"
    assert session.summaries["tornado-bytecodes"]["metrics"]["executions"] == 6  # 3 task graphs x 2 executions
    assert {a["kind"] for a in session.artifacts} >= {"profile", "bytecodes", "log"}


def test_failed_run_is_reported(env, store):
    session = Runner(store).start(env, RunConfig(main_class="demo.Main", app_args=["--fail"]),
                                  env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert session.status == FAILED and "exited with code 3" in session.message


def test_unsupported_tool_is_rejected(env, store):
    env.hardware.os = "linux"  # the matrix answer depends on the host OS
    env.tools["nsight-systems"].installed = True
    with pytest.raises(ValueError, match="only traces NVIDIA"):
        Runner(store).start(env, RunConfig(main_class="m"), env.target("opencl:1:2"), ["nsight-systems"])


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake nsys is a POSIX script")
def test_nsight_wrapping_and_correlation(env, store):
    env.hardware.os = "linux"  # Nsight Systems does not collect on macOS; the fake tool does
    env.tools["nsight-systems"].installed = True
    env.tools["nsight-systems"].path = str(DATA / "fake_nsys.py")
    cfg = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "nsight-systems"],
                                  wait=True)
    assert session.status == COMPLETED, session.message
    assert len(session.passes) == 2 and session.passes[1]["command"][1] == "profile"
    assert "--wait=primary" in session.passes[1]["command"]  # stop with the JVM, not with every child it left
    command = session.passes[1]["command"]
    assert command[command.index("-t") + 1] == "cuda,nvtx"  # no OS runtime tracing by default: minutes on a JVM
    kernels = session.summaries["nsight-systems"]["kernels"]
    assert {k: kernels[0][k] for k in ("name", "time_ns", "calls")} == \
        {"name": "matrixMultiplication", "time_ns": 2_400_000.0, "calls": 5}
    assert kernels[0]["metrics"]["Time (%)"] == 90.0
    assert session.summaries["nsight-systems"]["metrics"]["[CUDA memcpy Host-to-Device] (ns)"] == 800_000.0
    calls = (store.path(session.id) / "pass-2" / "nsys-stats-calls.log").read_text(encoding="utf-8").splitlines()
    assert calls == ["--force-export=true cuda_gpu_kern_sum cuda_gpu_mem_time_sum"]  # one export of the report
    corr = correlate(session)
    row = corr["rows"][0]
    assert row["task"] == "compute.mxm" and row["device_kernel_ns"] == 2_400_000.0
    assert [k["name"] for k in corr["unmatched_device_kernels"]] == ["lookUpBufferAddress"]


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake nsys is a POSIX script")
def test_an_older_nsight_systems_reuses_the_exported_report(env, store, monkeypatch):
    monkeypatch.setenv("FAKE_NSYS_OLD", "1")
    env.hardware.os = "linux"
    env.tools["nsight-systems"].installed = True
    env.tools["nsight-systems"].path = str(DATA / "fake_nsys.py")
    cfg = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "nsight-systems"], wait=True)
    assert session.summaries["nsight-systems"]["kernels"][0]["name"] == "matrixMultiplication"
    calls = (store.path(session.id) / "pass-2" / "nsys-stats-calls.log").read_text(encoding="utf-8").splitlines()
    assert calls == ["--force-export=true cuda_gpu_kern_sum cuda_gpu_mem_time_sum",
                     "--force-export=false gpukernsum gpumemtimesum"]

def test_comparison_and_hints(env, store):
    cfg = RunConfig(name="cmp", main_class="demo.Main", device_tasks=["compute.mxm"])
    targets = [env.target("ptx:2:0"), env.target("opencl:1:1"), env.target("java")]
    parent = Runner(store).start_comparison(env, cfg, targets, ["tornado-profiler"], wait=True)
    assert parent.status == COMPLETED and len(parent.children) == 3
    result = compare([store.get(c) for c in parent.children])
    rows = {r["backend"] + r["device_type"]: r for r in result["rows"]}
    assert rows["ptxgpu"]["task_graph_time_ns"] < rows["openclcpu"]["task_graph_time_ns"]
    assert result["baseline"] is not None and rows["javajvm"]["speedup"] == pytest.approx(1.0)
    texts = " ".join(h["text"] for h in result["hints"])
    assert "Fastest target" in texts and "first execution" in texts


def test_import_and_export(store, tmp_path):
    session = store.import_file(PULSE_EXAMPLE)
    assert session.summaries["tornado-profiler"]["metrics"]["kernel_time"] > 0
    session = store.import_file(DATA / "bytecodes.txt", session_id=session.id)
    assert session.summaries["tornado-bytecodes"]["metrics"]["executions"] == 3
    archive = store.export_zip(session.id, tmp_path / "s.zip")
    other = SessionStore(tmp_path / "other")
    assert other.import_zip(archive).id == session.id
    assert detect_tool(DATA / "devices_mixed.txt") == ""
    with pytest.raises(ValueError):
        store.import_file(DATA / "devices_mixed.txt")
    assert simple_name("demo.MatMul.matrixMultiplication(float[])") == "matrixMultiplication"


def test_validation_and_cli(sdk, env, store, tmp_path, monkeypatch, capsys):
    from tornado_perf_core.cli import main
    from tornado_perf_core.validation import validate, write_report

    report = validate(env, store, progress=lambda *_: None)
    checks = {(c.tool, c.target): c for c in report.checks}
    assert checks[("tornado-profiler", env.target("ptx:2:0").label)].observed == "works"
    assert checks[("tornado-profiler", "Plain Java (baseline)")].observed == "skipped"
    _, md = write_report(report, tmp_path / "val")
    assert "| tornado-profiler |" in md.read_text(encoding="utf-8")

    settings = tmp_path / "settings.json"
    settings.write_text('{"sessions_dir": "%s"}' % (tmp_path / "cli-sessions").as_posix())
    assert main(["--settings", str(settings), "--tornado-sdk", str(sdk), "system"]) == 0
    assert "PTX 2:0" in capsys.readouterr().out
    assert main(["--settings", str(settings), "--tornado-sdk", str(sdk), "compare", "--target", "ptx:2:0",
                 "--target", "java", "--task", "compute.mxm", "--", "-cp", "app.jar", "demo.Main", "64"]) == 0
    out = capsys.readouterr().out
    assert "Plain Java (baseline)" in out and "Fastest target" in out


@pytest.mark.skipif(sys.platform.startswith("win"), reason="symbolic links need a privilege on Windows")
def test_session_folder_with_spaces(env, tmp_path):
    """The tornado launcher splits options at spaces (e.g. ~/Library/Application Support on macOS):
    output paths given to TornadoVM must not contain any, and the files must still land in the session."""
    store = SessionStore(tmp_path / "Application Support" / "sessions")
    cfg = RunConfig(classpath="app.jar", main_class="demo.Main", device_tasks=["compute.mxm"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "tornado-bytecodes"], wait=True)
    assert session.status == COMPLETED, session.message
    command = session.passes[0]["command"]
    dump = command[command.index("--dumpProfiler") + 1]
    assert " " not in dump and dump.endswith("pass-1/profile.json")
    folder = store.path(session.id)
    assert (folder / "pass-1" / "profile.json").is_file()
    assert any(a["tool"] == "tornado-profiler" for a in session.artifacts)
    assert not Path(dump).exists()  # the temporary link is gone


def test_classpath_with_spaces_starts_plain_java(env, store, tmp_path):
    """macOS keeps the MatMul example under ~/Library/Application Support: the tornado launcher would
    split that classpath, so the run starts java with TornadoVM's flags instead."""
    classes = tmp_path / "Application Support" / "examples" / "matmul" / "classes"
    classes.mkdir(parents=True)
    cfg = RunConfig(classpath=str(classes), main_class="MatMul", app_args=["1024", "20"], device_tasks=["s0.t0"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    command = session.passes[0]["command"]
    assert command[command.index("-cp") + 1] == str(classes)  # one argument, unsplit
    assert "--dumpProfiler" not in command and any(c.startswith("-Dtornado.profiler.dump.dir=") for c in command)
    assert "-Ds0.t0.device=2:0" in command and command[-3:] == ["MatMul", "1024", "20"]


def test_classpath_without_spaces_keeps_the_launcher(env, store, tmp_path):
    cfg = RunConfig(classpath=str(tmp_path / "classes"), main_class="MatMul")
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert "--dumpProfiler" in session.passes[0]["command"]


def test_repetitions_summarize_one_launch(env, store):
    """TornadoVM appends to the profile after every execution: with repetitions, the summary must
    describe one launch, like the wall time, not the sum of all launches."""
    cfg = RunConfig(classpath="app.jar", main_class="demo.Main", repetitions=3, warmup_runs=1)
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert session.status == COMPLETED and len(session.passes[0]["wall_times"]) == 3
    assert session.summaries["tornado-profiler"]["executions"] == 5  # one launch of the fake app
    folder = store.path(session.id) / "pass-1"
    assert sorted(p.name for p in folder.glob("profile*.json")) == [
        "profile.json", "profile.launch-1.json", "profile.launch-2.json", "profile.launch-3.json"]


def test_plain_launcher_runs_java_without_tornadovm(tmp_path, store, monkeypatch):
    """Java profiling: an ordinary Java program, no TornadoVM SDK needed."""
    from tornado_perf_core.models import JAVA_BASELINE
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    fake_java = tmp_path / "java"
    fake_java.write_text("#!/bin/sh\necho \"java $*\"\n")
    fake_java.chmod(0o755)
    env = discover(Settings())
    env.jdk.java = str(fake_java)
    cfg = RunConfig(classpath="app.jar", main_class="demo.Main", app_args=["7"], launcher="plain")
    command = build_command(cfg, JAVA_BASELINE, [], ["--dumpProfiler", "x"], ["-Xmx1g"], env.jdk.java, ["-Dtornado=1"])
    assert command == [str(fake_java), "-Xmx1g", "-cp", "app.jar", "demo.Main", "7"]
    with pytest.raises(ValueError, match="plain-Java target"):
        build_command(cfg, env.target("ptx:2:0") or JAVA_BASELINE.__class__(backend="ptx", vendor="nvidia",
                      device_type="gpu", name="x"), [], [], [], env.jdk.java)
