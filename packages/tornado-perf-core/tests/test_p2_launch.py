# SPDX-License-Identifier: Apache-2.0
"""Plain-java launch, JMH and attach to a running JVM."""
import json
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest

from tornado_perf_core.attach import list_jvms, parse_jcmd_list, run_attach
from tornado_perf_core.discovery import discover
from tornado_perf_core.launch import build_java_command, flags_to_properties
from tornado_perf_core.runner import Runner, build_command
from tornado_perf_core.sessions import COMPLETED, RunConfig, SessionStore, detect_tool
from tornado_perf_core.settings import Settings

DATA = Path(__file__).parent / "data"


@pytest.fixture
def env(tmp_path, monkeypatch):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", root / "bin" / "tornado.py")
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings(tornado_sdk=str(root)))


def test_flags_to_properties():
    props = flags_to_properties(["--enableProfiler", "silent", "--dumpProfiler", "/t/p.json", "--printBytecodes"])
    assert props == ["-Dtornado.profiler=True", "-Dtornado.log.profiler=True",  # as in TornadoVM's tornado.py
                     "-Dtornado.profiler=True", "-Dtornado.log.profiler=True",
                     "-Dtornado.profiler.dump.dir=/t/p.json", "-Dtornado.print.bytecodes=True"]
    assert flags_to_properties(["--enableProfiler", "console"]) == ["-Dtornado.profiler=True"]
    with pytest.raises(ValueError):
        flags_to_properties(["--unknown"])


def test_java_and_jmh_commands(env):
    target = env.target("ptx:2:0")
    cfg = RunConfig(launcher="java", classpath="app.jar", main_class="demo.Main", app_args=["512"],
                    device_tasks=["s0.t0"])
    cmd = build_command(cfg, target, ["tornado"], ["--printBytecodes"], [], "/jdk/bin/java", ["--add-modules", "X"])
    assert cmd == ["/jdk/bin/java", "--add-modules", "X", "-Dtornado.print.bytecodes=True",
                   "-Ds0.t0.device=2:0", "-cp", "app.jar", "demo.Main", "512"]
    jmh = RunConfig(mode="jmh", jar="benchmarks.jar", jmh_args=["MatMul.*", "-f", "1"])
    cmd = build_command(jmh, target, ["tornado"], [], [], "/jdk/bin/java", ["--add-modules", "X"], "/r/jmh.json")
    assert cmd[:5] == ["/jdk/bin/java", "-jar", "benchmarks.jar", "MatMul.*", "-f"]
    assert cmd[-2:] == ["-jvmArgsAppend", "--add-modules X"] and "/r/jmh.json" in cmd


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake java is a POSIX script")
def test_jmh_run_end_to_end(env, tmp_path):
    fake_java = tmp_path / "java"
    fake_java.write_text("#!/usr/bin/env python3\n"
                         "import json, sys\n"
                         "out = sys.argv[sys.argv.index('-rff') + 1]\n"
                         "assert '--add-modules' in sys.argv[sys.argv.index('-jvmArgsAppend') + 1]\n"
                         "json.dump([{'benchmark': 'demo.MatMulBench.gpu', 'mode': 'avgt', 'params': {'size': '512'},"
                         " 'primaryMetric': {'score': 1.25, 'scoreError': 0.05, 'scoreUnit': 'ms/op'}}], open(out, 'w'))\n",
                         encoding="utf-8")
    fake_java.chmod(0o755)
    env.jdk.java = str(fake_java)
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(mode="jmh", jar="benchmarks.jar", jmh_args=["MatMul"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert session.status == COMPLETED, session.message
    assert "jmh" in session.tools
    bench = session.summaries["jmh"]["benchmarks"][0]
    assert (bench["benchmark"], bench["score"], bench["unit"]) == ("demo.MatMulBench.gpu", 1.25, "ms/op")
    result = next(a for a in session.artifacts if a["tool"] == "jmh")
    assert detect_tool(store.path(session.id) / result["path"]) == "jmh"


def test_parse_jcmd_list():
    out = "12345 demo.Main 512\n23456 jdk.jcmd/sun.tools.jcmd.JCmd -l\n345 uk.ac.manchester.tornado.Example\n"
    procs = parse_jcmd_list(out)
    assert [p.pid for p in procs] == [12345, 345]
    assert procs[1].tornado and not procs[0].tornado


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jcmd") is None, reason="needs a JDK")
def test_attach_jfr_to_running_jvm(env, tmp_path):
    classes = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(classes), str(DATA / "Busy.java")], check=True)
    proc = subprocess.Popen(["java", "-cp", str(classes), "Busy", "60000"], stdout=subprocess.PIPE, text=True)
    try:
        assert proc.stdout.readline().strip() == "busy started"
        time.sleep(1)
        jvms = {p.pid: p for p in list_jvms(env)}
        assert proc.pid in jvms and jvms[proc.pid].main.startswith("Busy")
        store = SessionStore(tmp_path / "Application Support" / "sessions")  # a space, as on macOS
        session = run_attach(Runner(store), env, proc.pid, "Busy", ["jfr"], 3, wait=True)
        assert session.kind == "attach" and session.status == COMPLETED, session.message
        assert any(a["kind"] == "jfr" for a in session.artifacts)
        jfr = session.summaries["jfr"]
        assert jfr["metrics"]["busy_samples"] > 0
        assert any(m["method"].startswith("Busy.") for m in jfr["app_methods"])
        assert session.name == "attach · Busy (pid %d)" % proc.pid
    finally:
        proc.kill()


def test_jfr_summary_splits_busy_native_idle():
    from tornado_perf_core.adapters.jvm import summarize_jfr_json

    def frame(cls, name):
        return {"method": {"type": {"name": cls}, "name": name}}

    def sample(kind, *frames):
        return {"type": kind, "values": {"stackTrace": {"frames": [frame(c, n) for c, n in frames]}}}

    events = [sample("jdk.NativeMethodSample", ("sun.nio.ch.KQueue", "poll"), ("sun.nio.ch.KQueueSelectorImpl", "doSelect"))] * 90
    events += [sample("jdk.ExecutionSample", ("java.lang.Math", "fma"), ("org.beehive.jitllm.Sampler", "sample"))] * 6
    events += [sample("jdk.NativeMethodSample", ("uk.ac.manchester.tornado.drivers.opencl.OCLCommandQueue", "clFinish"),
                      ("uk.ac.manchester.tornado.runtime.TornadoVM", "execute"))] * 4
    events += [{"type": "jdk.GarbageCollection", "values": {"duration": "PT0.012S"}}]
    summary = summarize_jfr_json({"recording": {"events": events}})
    m = summary["metrics"]
    assert (m["samples"], m["busy_samples"], m["native_samples"], m["idle_samples"]) == (100, 6, 4, 90)
    assert m["idle_share"] == 0.9 and m["gc_count"] == 1 and m["gc_time_ms"] == pytest.approx(12)
    assert summary["hot_methods"][0]["method"] == "java.lang.Math.fma"
    assert summary["app_methods"][0]["method"] == "org.beehive.jitllm.Sampler.sample"
    assert summary["native_methods"][0]["method"].endswith("OCLCommandQueue.clFinish")
    assert all("KQueue" not in r["method"] for r in summary["hot_methods"] + summary["native_methods"])
