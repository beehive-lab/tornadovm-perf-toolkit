# SPDX-License-Identifier: Apache-2.0
"""Trace: the user's own command, with TornadoVM's profiler injected through JAVA_TOOL_OPTIONS."""
import shlex
import shutil
import socket
import subprocess
import sys
from pathlib import Path

import pytest

from tornado_perf_core.advisor import advise
from tornado_perf_core.comparison import diff
from tornado_perf_core.discovery import discover
from tornado_perf_core.projects import previous_run
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, FAILED, SessionStore
from tornado_perf_core.settings import Settings
from tornado_perf_core.trace import (TraceConfig, finish_collect, injected_env, jvm_options, prepare_collect,
                                     start_trace, stop_trace)

DATA = Path(__file__).parent / "data"
POSIX_ONLY = pytest.mark.skipif(sys.platform.startswith("win"), reason="servers are stopped with SIGTERM")


@pytest.fixture
def env(tmp_path, monkeypatch):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", root / "bin" / "tornado.py")
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings(tornado_sdk=str(root)))


@pytest.fixture
def runner(tmp_path):
    return Runner(SessionStore(tmp_path / "Application Support" / "sessions"))  # a space, as on macOS


def app_cmd(*args) -> str:
    return " ".join(shlex.quote(a) if not sys.platform.startswith("win") else f'"{a}"'
                    for a in [sys.executable, str(DATA / "fake_app.py"), *args])


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def test_options_and_env(tmp_path):
    opts = jvm_options(["tornado-profiler", "tornado-bytecodes", "jfr"], tmp_path)
    assert "-Dtornado.profiler=True" in opts and "-Dtornado.log.profiler=True" in opts
    assert f"-Dtornado.dump.bytecodes.dir={tmp_path / 'bytecodes'}" in opts  # to a file, not the app output
    assert any("recording-%p.jfr" in o and "dumponexit=true" in o for o in opts)
    env = injected_env({"JAVA_TOOL_OPTIONS": "-Dexisting=1"}, ["-Da=b"])
    assert env["JAVA_TOOL_OPTIONS"] == "-Dexisting=1 -Da=b"  # the user's own options are kept
    with pytest.raises(ValueError):
        TraceConfig(command="x", stop="after-workload").validate()
    with pytest.raises(ValueError):
        TraceConfig(command="").validate()


def test_trace_program(env, runner):
    cfg = TraceConfig(name="matmul", command=app_cmd("program", "5"),
                      sources=["tornado-profiler", "tornado-bytecodes", "tornado-kernels"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.kind == "trace" and session.status == COMPLETED, session.message
    assert session.target["key"] == "ptx:2:0"  # detected from the profiler (PTX before OpenCL)
    pulse = session.summaries["tornado-profiler"]
    assert pulse["metrics"]["kernel_time"] == 500_000 and pulse["executions"] == 5
    assert session.summaries["tornado-bytecodes"]["metrics"]["executions"] == 15
    assert session.summaries["tornado-kernels"]["metrics"]["kernels"] == 5
    assert "transfers-dominate" in {f.id for f in advise(session, runner.store)}
    log = (runner.store.path(session.id) / "pass-1" / "stdout.log").read_text(encoding="utf-8")
    assert "Picked up JAVA_TOOL_OPTIONS" in log
    # re-run and before/after work like for normal runs
    again = runner.rerun(env, session.id, wait=True)
    assert again.kind == "trace" and previous_run(runner.store, again).id == session.id
    assert diff(session, again)["rows"]


@POSIX_ONLY
def test_trace_server_with_ready_and_workload(env, runner):
    port = free_port()
    workload = app_cmd("program", "0").split(" ")[0] + " -c " + shlex.quote(
        f"import urllib.request as u; [u.urlopen('http://127.0.0.1:{port}/work').read() for _ in range(4)]")
    cfg = TraceConfig(name="server", command=app_cmd("server", str(port)), ready="url",
                      ready_value=f"http://127.0.0.1:{port}/", workload=workload, stop="after-workload",
                      sources=["tornado-profiler", "jfr"], ready_timeout_s=30)
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == COMPLETED, session.message
    assert session.summaries["tornado-profiler"]["executions"] == 4
    assert any(a["kind"] == "jfr" for a in session.artifacts)  # written on SIGTERM, %p resolved
    assert "server stopped" in (runner.store.path(session.id) / "pass-1" / "stdout.log").read_text(encoding="utf-8")


@POSIX_ONLY
def test_trace_after_time_and_manual_stop(env, runner):
    port = free_port()
    cfg = TraceConfig(name="srv", command=app_cmd("server", str(port)), ready="log", ready_value="listening on",
                      stop="after-time", stop_after_s=1, sources=["tornado-profiler"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == COMPLETED, session.message
    assert "No TornadoVM profiler output" in session.message  # no request, no task graph executed

    port = free_port()
    cfg = TraceConfig(name="srv", command=app_cmd("server", str(port)), ready="port", ready_value=str(port),
                      stop="manual", sources=["tornado-profiler"])
    session = start_trace(runner, env, cfg)
    import time
    import urllib.request
    for _ in range(100):
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}/work").read()
            break
        except OSError:
            time.sleep(0.1)
    assert stop_trace(runner, session.id)
    runner.handles[session.id].thread.join(timeout=60) if session.id in runner.handles else None
    done = runner.store.get(session.id)
    assert done.status == COMPLETED and done.summaries["tornado-profiler"]["executions"] == 1


def test_trace_failures(env, runner):
    cfg = TraceConfig(name="bad", command=app_cmd("program", "0"), ready="log", ready_value="never printed",
                      ready_timeout_s=5)
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == FAILED and "exited" in session.message and "Last output: done" in session.message
    session = start_trace(runner, env, TraceConfig(name="missing", command="definitely-not-a-command-xyz"),
                          wait=True)
    assert session.status == FAILED and "Could not start" in session.message


def test_collect_variant(env, runner):
    session, how = prepare_collect(runner, env, "ide run", ["tornado-profiler", "tornado-bytecodes"])
    assert how["posix_shell"].startswith("export JAVA_TOOL_OPTIONS=") and how["needs_output"]
    # the user runs the application with the shown settings, output redirected to the given file
    with open(how["output_file"], "w", encoding="utf-8") as out:
        subprocess.run([sys.executable, str(DATA / "fake_app.py"), "program", "3"], stdout=out, check=True,
                       env={**__import__("os").environ, "JAVA_TOOL_OPTIONS": how["jvm_options"]})
    done = finish_collect(runner, env, session.id)
    assert done.status == COMPLETED and done.summaries["tornado-profiler"]["executions"] == 3
    assert done.summaries["tornado-bytecodes"]["metrics"]["executions"] == 9
    with pytest.raises(ValueError):
        finish_collect(runner, env, session.id)  # already collected


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jcmd") is None or sys.platform.startswith("win"),
                    reason="needs a JDK; stops with SIGTERM")
def test_trace_real_jvm_jfr(env, runner, tmp_path):
    classes = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(classes), str(DATA / "Busy.java")], check=True)
    cfg = TraceConfig(name="busy", command=f"java -cp {shlex.quote(str(classes))} Busy 60000",
                      stop="after-time", stop_after_s=3, sources=["jfr"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == COMPLETED, session.message
    jfr = session.summaries["jfr"]
    assert jfr["metrics"]["busy_samples"] > 0
    assert any(m["method"].startswith("Busy.") for m in jfr["app_methods"])


def test_build_jvm_command_variants():
    from tornado_perf_core.attach import build_jvm_command, parse_command_line, parse_properties
    text = ("123:\nVM Arguments:\njvm_args: -Dproxy=1 -Xmx8g --add-modules ALL-SYSTEM -Dtornado.profiler=True "
            "-XX:StartFlightRecording=name=x\njava_command: org.beehive.jitllm.server.OpenAIServer --model /m.gguf "
            "--host 127.0.0.1 --port 8080 --gpu --ui --open\njava_class_path (initial): /a.jar:/b.jar\n")
    props = parse_properties("#comment\njava.home=/opt/jdk-21\nuser.dir=/work/jitllm\n")
    info = build_jvm_command(parse_command_line(text), props, own_env={"JAVA_TOOL_OPTIONS": "-Dproxy=1"})
    java = str(Path("/opt/jdk-21") / "bin" / ("java.exe" if sys.platform.startswith("win") else "java"))
    # env-provided (-Dproxy=1) and previously injected profiler/JFR options are dropped
    assert info["argv"] == [java, "-Xmx8g", "--add-modules", "ALL-SYSTEM", "-cp", "/a.jar:/b.jar",
                            "org.beehive.jitllm.server.OpenAIServer", "--model", "/m.gguf", "--host", "127.0.0.1",
                            "--port", "8080", "--gpu", "--ui", "--open"]
    assert info["ready_url"] == "http://127.0.0.1:8080/" and info["working_dir"] == "/work/jitllm"
    assert info["name"] == "OpenAIServer" and any("--open" in n for n in info["notes"])
    jar = build_jvm_command({"jvm_args": "", "java_command": "app.jar serve", "class_path": "app.jar"}, {}, {})
    assert jar["argv"][1:] == ["-jar", "app.jar", "serve"]
    mod = build_jvm_command({"jvm_args": "--module-path /m", "java_command": "demo/demo.Main 1", "class_path": ""},
                            {"jdk.module.main": "demo"}, {})
    assert mod["argv"][1:] == ["--module-path", "/m", "-m", "demo/demo.Main", "1"]
    with pytest.raises(ValueError):
        build_jvm_command({"jvm_args": "", "java_command": "", "class_path": ""}, {}, {})


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jcmd") is None or sys.platform.startswith("win"),
                    reason="needs a JDK; stops with SIGTERM")
def test_copy_command_from_running_jvm_and_trace_it(env, runner, tmp_path):
    from tornado_perf_core.attach import jvm_command
    classes = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(classes), str(DATA / "Busy.java")], check=True)
    proc = subprocess.Popen(["java", "-Xmx128m", "-cp", "classes", "Busy", "60000", "--port", "8099"], cwd=tmp_path,
                            stdout=subprocess.PIPE, text=True)
    try:
        assert proc.stdout.readline().strip() == "busy started"
        info = jvm_command(env, proc.pid)
    finally:
        proc.kill()
    assert "-Xmx128m" in info["argv"] and info["argv"][-3:] == ["60000", "--port", "8099"]
    assert info["working_dir"] == str(tmp_path) and info["ready_url"].endswith(":8099/")
    cfg = TraceConfig(name=info["name"], command=info["command"], working_dir=info["working_dir"], stop="after-time",
                      stop_after_s=2, sources=["jfr"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == COMPLETED, session.message
    assert any(m["method"].startswith("Busy.") for m in session.summaries["jfr"]["app_methods"])


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX shell syntax (~ is the user profile on Windows)")
def test_split_command_like_a_shell(monkeypatch):
    from tornado_perf_core.trace import split_command
    monkeypatch.setenv("HOME", "/home/me")
    argv, env = split_command("JITLLM_KEEP_ALIVE=5m A=~/x java -cp '/Applications/jitLLM Desktop.app/lib/*' Main "
                              "--models-dir ~/.jitllm/models")
    assert env == {"JITLLM_KEEP_ALIVE": "5m", "A": "/home/me/x"}
    assert argv == ["java", "-cp", "/Applications/jitLLM Desktop.app/lib/*", "Main", "--models-dir",
                    "/home/me/.jitllm/models"]
    with pytest.raises(ValueError):
        split_command("ONLY=1")


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX command syntax")
def test_trace_with_env_assignment(env, runner):
    cfg = TraceConfig(name="env", command="TORNADO_PERF_TEST_VAR=hello " + app_cmd("program", "1"),
                      sources=["tornado-profiler"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == COMPLETED, session.message


def test_parent_pid_is_dropped():
    from tornado_perf_core.attach import build_jvm_command
    info = build_jvm_command({"jvm_args": "", "java_command": "a.Server --parent-pid 4242 --port 11435",
                              "class_path": "/Applications/jitLLM Desktop.app/Contents/Resources/runtime/lib/x.jar"},
                             {"java.home": "/Applications/jitLLM Desktop.app/Contents/Resources/runtime"}, {})
    assert "--parent-pid" not in info["argv"] and info["argv"][-2:] == ["--port", "11435"]
    assert any("parent" in n for n in info["notes"]) and info["ready_url"] == "http://127.0.0.1:11435/"
    if not sys.platform.startswith("win"):
        assert "'/Applications/jitLLM Desktop.app/Contents/Resources/runtime/bin/java'" in info["command"]


@POSIX_ONLY
def test_port_already_in_use_is_reported(env, runner):
    import http.server
    import socketserver
    import threading

    class Quick(http.server.ThreadingHTTPServer):
        def server_bind(self):  # skip the reverse-DNS lookup (slow on some CI machines)
            socketserver.TCPServer.server_bind(self)
            self.server_name, self.server_port = "127.0.0.1", self.server_address[1]

    busy = Quick(("127.0.0.1", 0), http.server.SimpleHTTPRequestHandler)
    threading.Thread(target=busy.serve_forever, daemon=True).start()
    port = busy.server_address[1]
    try:
        cfg = TraceConfig(name="dup", command=app_cmd("server", str(port)), ready="url",
                          ready_value=f"http://127.0.0.1:{port}/", workload="true", stop="after-workload")
        with pytest.raises(ValueError, match="already answering"):
            start_trace(runner, env, cfg)
    finally:
        busy.shutdown()


@POSIX_ONLY
def test_failed_workload_is_reported(env, runner):
    port = free_port()
    cfg = TraceConfig(name="wl", command=app_cmd("server", str(port)), ready="port", ready_value=str(port),
                      workload="exit 7", stop="after-workload", sources=["tornado-profiler"])
    session = start_trace(runner, env, cfg, wait=True)
    assert "workload exited with code 7" in session.message


def test_app_failing_on_its_own_is_failed(env, runner, tmp_path):
    script = tmp_path / "fail.py"
    script.write_text("import sys\nprint('java.net.BindException: Address already in use')\nsys.exit(1)\n",
                      encoding="utf-8")
    port = free_port()
    cfg = TraceConfig(name="bind", command=" ".join(f'"{p}"' if sys.platform.startswith("win") else shlex.quote(p)
                                                    for p in [sys.executable, str(script)]),
                      stop="manual", sources=["tornado-profiler"])
    session = start_trace(runner, env, cfg, wait=True)
    assert session.status == FAILED
    assert "exited with code 1" in session.message and "Address already in use" in session.message


def test_command_jdk():
    from tornado_perf_core.trace import _command_jdk
    if not sys.platform.startswith("win"):
        cmd = "/Users/t/Library/Java/JavaVirtualMachines/jdk-27.jdk/Contents/Home/bin/java -cp x Main"
        assert _command_jdk(cmd) == "jdk-27.jdk (from the command)"
    assert _command_jdk("./start-server.sh") == ""
