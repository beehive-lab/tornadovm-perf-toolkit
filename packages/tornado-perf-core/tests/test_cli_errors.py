# SPDX-License-Identifier: Apache-2.0
"""--json errors are always the error document, with a stable error_code; an interrupted run stops
the program it started."""
import json
import os
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

from tornado_perf_core.cli import main
from tornado_perf_core.sessions import SessionStore

DATA = Path(__file__).parent / "data"
SRC = Path(__file__).resolve().parents[1] / "src"


@pytest.fixture
def base(tmp_path):
    sdk = tmp_path / "sdk"
    (sdk / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, sdk / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", sdk / "bin" / "tornado.py")
    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    return ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]


@pytest.mark.parametrize("argv,code", [
    (["run", "--target", "bogus", "--", "-cp", "a", "M"], "unknown-target"),
    (["run", "--target", "java"], "app-missing"),
    (["advise", "nope"], "unknown-session"),
    (["diff", "nope", "latest"], "unknown-session"),
    (["project", "show", "nope"], "unknown-project"),
    (["run", "--target", "java", "--goal", "nope", "--", "M"], "unknown-goal"),
    (["run", "--target", "ptx:2:0", "--goal", "devices", "--", "-cp", "a", "M"], "goal-needs-command"),
    (["sessions", "delete"], "error"),
])
def test_json_errors_have_a_code(base, capsys, argv, code):
    assert main([*base, *argv]) == 1
    out = json.loads(capsys.readouterr().out)
    assert out["contract"] == 1 and out["error_code"] == code and out["error"]
    assert "Errno" not in out["error"]


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX signals")
def test_terminated_cli_stops_its_program(base, tmp_path):
    env = {k: v for k, v in os.environ.items() if k not in ("TORNADO_SDK", "TORNADOVM_HOME")}
    env["PYTHONPATH"] = str(SRC)
    proc = subprocess.Popen([sys.executable, "-m", "tornado_perf_core.cli", *base, "run", "--target", "ptx:2:0",
                             "--", "-cp", "a", "demo.Main", "--size", "900000"],
                            stdout=subprocess.PIPE, text=True, env=env)
    store = SessionStore(tmp_path / "sessions")
    deadline = time.time() + 30
    while time.time() < deadline and not any((p / "pass-1" / "command.txt").is_file()
                                             for p in (tmp_path / "sessions").glob("*")):
        time.sleep(0.1)
    time.sleep(0.3)
    proc.send_signal(signal.SIGTERM)
    out, _ = proc.communicate(timeout=30)
    assert proc.returncode == 1 and json.loads(out)["error_code"] == "interrupted"
    [session] = store.list()
    assert session.status == "cancelled"


def test_the_machine_lock_spans_session_folders(tmp_path, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock, machine_lock_path
    mine, theirs = MeasureLock(tmp_path / "mine"), MeasureLock(tmp_path / "theirs")  # e.g. another user's
    assert mine.acquire("s1", wait=False)
    try:
        holder = theirs.busy()
        assert holder is not None and holder["session"] == "s1"
        assert not theirs.acquire("s2", wait=False)
        assert mine.busy() is not None  # probing does not release it
    finally:
        mine.release()
    assert theirs.busy() is None
    monkeypatch.setenv("TORNADO_PERF_MACHINE_LOCK", "")
    assert machine_lock_path() is None
    mine, theirs = MeasureLock(tmp_path / "mine"), MeasureLock(tmp_path / "theirs")
    assert mine.acquire("s1", wait=False)
    try:
        assert theirs.busy() is None  # turned off: only the folder's lock
    finally:
        mine.release()
    monkeypatch.delenv("TORNADO_PERF_MACHINE_LOCK")
    if not sys.platform.startswith("win"):
        assert machine_lock_path() == Path("/tmp/tornado-perf-measure.lock")


def test_a_launcher_that_lists_no_devices_says_what_it_printed(tmp_path):
    from tornado_perf_core.env.tornado_probe import detect_tornado
    (tmp_path / "bin").mkdir()
    (tmp_path / "bin" / "tornado.py").write_text(
        "print('Error: this TornadoVM build needs JDK 22 or later')\n", encoding="utf-8")
    (tmp_path / "bin" / "tornado.py").chmod(0o755)
    install = detect_tornado(str(tmp_path))
    assert install.found and not install.targets and not install.version
    assert install.errors == [
        "`tornado --devices` listed no devices. It printed: Error: this TornadoVM build needs JDK 22 or later",
        "`tornado --version` printed no version. It printed: Error: this TornadoVM build needs JDK 22 or later"]


def test_a_launcher_that_rejects_the_program_arguments_says_why(tmp_path):
    from tornado_perf_core.runner import _output_hint
    log = tmp_path / "out.log"
    log.write_text("usage: tornado.py [-h] ...\ntornado.py: error: unrecognized arguments: --transfers=once\n",
                   encoding="utf-8")
    assert "pass them with --params" in _output_hint(log)


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX launcher script")
def test_the_launcher_gets_the_jdk_the_toolkit_reports(tmp_path, monkeypatch):
    from tornado_perf_core.env.tornado_probe import detect_tornado
    jdk = tmp_path / "jdk-25"
    (jdk / "bin").mkdir(parents=True)
    (jdk / "bin" / "java").write_text("#!/bin/sh\necho 'openjdk version \"25\"'\n", encoding="utf-8")
    (jdk / "bin" / "java").chmod(0o755)
    (tmp_path / "bin").mkdir()
    (tmp_path / "bin" / "tornado.py").write_text(  # like TornadoVM's launcher: says which Java it found
        "import os, shutil\nprint('JAVA_HOME=' + os.environ.get('JAVA_HOME', '') + ' java=' + str(shutil.which('java')))\n",
        encoding="utf-8")
    (tmp_path / "bin" / "tornado.py").chmod(0o755)
    monkeypatch.setenv("JAVA_HOME", str(tmp_path / "shell-jdk-21"))  # the shell's JDK, not the toolkit's
    install = detect_tornado(str(tmp_path), java_home=str(jdk))
    assert f"JAVA_HOME={jdk} java={jdk / 'bin' / 'java'}" in install.errors[0]


def test_a_jdk_home_with_a_contents_home_it_does_not_have_is_the_jdk(tmp_path):
    from tornado_perf_core.env.jdk_probe import jdk_home
    jdk = tmp_path / "25.0.2-tem"
    (jdk / "bin").mkdir(parents=True)
    (jdk / "bin" / "java").write_text("", encoding="utf-8")
    bundle = tmp_path / "jdk-27.jdk" / "Contents" / "Home"
    (bundle / "bin").mkdir(parents=True)
    (bundle / "bin" / "java").write_text("", encoding="utf-8")
    assert jdk_home(str(jdk / "Contents" / "Home")) == str(jdk)  # what the macOS app was given
    assert jdk_home(str(jdk)) == str(jdk)
    assert jdk_home(str(tmp_path / "jdk-27.jdk")) == str(bundle)
    assert jdk_home(str(tmp_path / "nowhere")) == ""


def test_per_device_locks_let_other_devices_measure(tmp_path, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    a, b = MeasureLock(tmp_path, "cuda:0:0"), MeasureLock(tmp_path, "cuda:0:1")
    assert a.acquire("s1", wait=False)
    try:
        assert not b.acquire("s2", wait=False)  # the default: one measurement on the machine
    finally:
        a.release()
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    a, b, again = (MeasureLock(tmp_path, k) for k in ("cuda:0:0", "cuda:0:1", "cuda:0:0"))
    assert a.path.name == ".measure-cuda-0-0.lock" and a.machine.name.endswith("-cuda-0-0.lock")
    assert a.acquire("s1", wait=False) and b.acquire("s2", wait=False)
    try:
        assert not again.acquire("s3", wait=False)  # still one at a time per device
        assert a.others("s1") == [{"device": "cuda-0-1", "session": "s2"}]
        assert b.others("s2") == [{"device": "cuda-0-0", "session": "s1"}]
    finally:
        a.release()
        b.release()
    assert a.others("s1") == []
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "machine")
    assert MeasureLock(tmp_path, "cuda:0:0").others() == []


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX launcher script")
def test_tornado_java_flags_are_read_with_the_jdk_the_toolkit_reports(tmp_path, monkeypatch):
    from types import SimpleNamespace
    from tornado_perf_core.launch import java_flags, runtime_java
    jdk = tmp_path / "jdk-25"
    (jdk / "bin").mkdir(parents=True)
    (jdk / "bin" / "java").write_text("#!/bin/sh\n", encoding="utf-8")
    (jdk / "bin" / "java").chmod(0o755)
    launcher = tmp_path / "tornado.py"  # like TornadoVM's: prints the java it starts and its flags
    launcher.write_text("import os\nh = os.environ.get('JAVA_HOME', '')\nprint(h + '/bin/java -Dhome=' + h + ' --enable-preview')\n",
                        encoding="utf-8")
    monkeypatch.setenv("JAVA_HOME", str(tmp_path / "shell-jdk-21"))  # the shell's JDK, not the toolkit's
    command = [sys.executable, str(launcher)]
    assert java_flags(command, "", str(jdk)) == [f"-Dhome={jdk}", "--enable-preview"]
    env = SimpleNamespace(jdk=SimpleNamespace(home=str(jdk), java=str(jdk / "bin" / "java")),
                          tornado=SimpleNamespace(launcher=command, sdk=""))
    assert runtime_java(SimpleNamespace(launcher="tornado"), env) == str(jdk / "bin" / "java")


def test_per_device_locks_a_recording_takes_every_device(tmp_path, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    gpu = MeasureLock(tmp_path, "cuda:0:0")
    assert gpu.acquire("profile", wait=False)
    try:  # an app recording may run on any device: it waits for the profile on cuda:0:0
        assert not MeasureLock(tmp_path, "", ["cuda:0:0", "cuda:0:1", "java"]).acquire("recording", wait=False)
    finally:
        gpu.release()
    recording = MeasureLock(tmp_path, "", ["cuda:0:0", "cuda:0:1", "java"])
    assert recording.acquire("recording", wait=False)
    try:
        assert not MeasureLock(tmp_path, "cuda:0:1").acquire("profile", wait=False)
        assert recording.others("recording") == []  # its own locks are not "other devices"
    finally:
        recording.release()


def test_looking_at_a_lock_neither_takes_it_nor_writes_who_holds_it(tmp_path, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    mine, free = MeasureLock(tmp_path, "cuda:0:0"), MeasureLock(tmp_path, "cuda:0:1")
    assert mine.acquire("s1", wait=False)
    try:
        assert free.busy() is None and not free.info.exists()  # a free lock: nothing written
        assert mine.others("s1") == [] and not free.info.exists()
        before = mine.info.read_text(encoding="utf-8")
        assert free.others("s2") == [{"device": "cuda-0-0", "session": "s1"}]
        assert mine.info.read_text(encoding="utf-8") == before  # the holder's record is untouched
    finally:
        mine.release()


@pytest.mark.skipif(sys.platform.startswith("win") or os.geteuid() == 0, reason="POSIX permissions (not as root)")
def test_a_lock_file_this_user_cannot_open_is_judged_by_its_holder_file(tmp_path, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    theirs = tmp_path / ".measure-cuda-0-1.lock"  # another user's, not writable for us
    theirs.write_bytes(b"")
    theirs.chmod(0o444)
    mine = MeasureLock(tmp_path, "cuda:0:0")
    assert mine.others("s1") == []  # nobody says they hold it: free
    (tmp_path / ".measure-cuda-0-1.lock.json").write_text(json.dumps({"session": "theirs"}), encoding="utf-8")
    assert mine.others("s1") == [{"device": "cuda-0-1", "session": "theirs"}]


def test_a_sweep_can_profile_every_value_with_a_run_goal(base, capsys):
    argv = [*base, "sweep", "--param", "kernel", "--values", "simd,tiled", "--target", "ptx:2:0", "--goal", "kernels",
            "--", "-cp", "a", "demo.Main", "--kernel={kernel}"]
    assert main(argv) == 0, capsys.readouterr()
    out = json.loads(capsys.readouterr().out)
    assert out["session"]["kind"] == "sweep" and "tornado-kernels" in out["session"]["tools"]
    assert main([*base, "sweep", "--param", "n", "--values", "1,2", "--target", "ptx:2:0", "--goal", "devices",
                 "--", "-cp", "a", "demo.Main", "{n}"]) == 1  # a compare goal still needs `compare`
    assert json.loads(capsys.readouterr().out)["error_code"] == "goal-needs-command"


def test_tool_options_from_the_command_line(base, capsys):
    argv = [*base, "run", "--target", "ptx:2:0", "--tool-option", "nsight-systems.trace=cuda,nvtx,osrt",
            "--", "-cp", "a", "demo.Main"]
    assert main(argv) == 0, capsys.readouterr()
    session = json.loads(capsys.readouterr().out)["session"]
    assert session["config"]["tool_options"] == {"nsight-systems": {"trace": "cuda,nvtx,osrt"}}
    for bad in ("nsight-systems.trace=cuda;rm", "jfr.settings=profile,filename=/tmp/x", "nope.key=1", "trace"):
        assert main([*base, "run", "--target", "ptx:2:0", "--tool-option", bad, "--", "-cp", "a", "demo.Main"]) == 1
        assert "nsight-systems.trace" in json.loads(capsys.readouterr().out)["error"] or bad.startswith("jfr")


def test_tool_options_round_trip_through_the_equivalent_command():
    from tornado_perf_core.commands import code_args
    from tornado_perf_core.tool_options import check_tool_options
    cfg = {"main_class": "demo.Main", "classpath": "a", "tool_options": {"nsight-systems": {"trace": "cuda,nvtx,osrt"},
                                                                        "jfr": {"settings": "default"}}}
    args = code_args("run", cfg, ["ptx:2:0"], "", ["tornado-profiler"], None)
    assert "--tool-option=jfr.settings=default" in args and "--tool-option=nsight-systems.trace=cuda,nvtx,osrt" in args
    assert check_tool_options({"jfr": {"settings": "default"}}) == {"jfr": {"settings": "default"}}
