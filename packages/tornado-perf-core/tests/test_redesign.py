# SPDX-License-Identifier: Apache-2.0
"""Goals, baselines, 'run next' and the command-line builder ("Copy as command")."""
import json
import shlex
import shutil
import sys
from pathlib import Path

import pytest

from tornado_perf_core.advisor import advise
from tornado_perf_core.baselines import baseline_for, clear_baseline, is_baseline, reference_for, set_baseline
from tornado_perf_core.cli import main
from tornado_perf_core.commands import app_args, code_args, command_line, jvm_args
from tornado_perf_core.discovery import discover
from tornado_perf_core.goals import GOALS, goal_tools, goals_for
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import RunConfig, SessionStore
from tornado_perf_core.settings import Settings

DATA = Path(__file__).parent / "data"


@pytest.fixture
def sdk(tmp_path):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", root / "bin" / "tornado.py")
    return root


@pytest.fixture
def env(sdk, monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings(tornado_sdk=str(sdk)))


def test_goals_by_target_kind(env):
    assert [g.id for g in goals_for("jvm")] == ["quick", "java", "custom"]
    assert {g.id for g in goals_for("code")} == {g.id for g in GOALS}
    assert goal_tools("quick", "code", env, [env.target("ptx:2:0")]) == ["tornado-profiler", "jfr"]
    assert goal_tools("breakdown", "app") == ["tornado-profiler", "tornado-bytecodes"]
    # no vendor profiler installed: the kernel goal keeps what is available
    for tool in env.tools.values():  # whatever this machine has installed (e.g. nsys in /usr/local/cuda)
        if tool.id not in ("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr"):
            tool.installed = False
    assert goal_tools("kernels", "code", env, [env.target("ptx:2:0")]) == ["tornado-profiler", "tornado-kernels"]
    env.tools["nsight-systems"].installed = True
    env.hardware.os = "linux"
    assert "nsight-systems" in goal_tools("kernels", "code", env, [env.target("ptx:2:0")])
    assert "nsight-systems" not in goal_tools("kernels", "code", env, [env.target("opencl:1:2")])  # AMD GPU
    assert goal_tools("custom", "jvm", custom=["jfr"]) == ["jfr"]
    with pytest.raises(ValueError):
        goal_tools("devices", "jvm")


def test_baselines_and_reference(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    runner = Runner(store)
    cfg = RunConfig(name="b", main_class="demo.Main", device_tasks=["compute.mxm"], project="p")
    first = runner.start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    second = runner.rerun(env, first.id, wait=True)
    third = runner.rerun(env, first.id, wait=True)
    assert reference_for(store, third) == (store.get(second.id), "previous")
    set_baseline(store, first.id)
    assert is_baseline(store, store.get(first.id))
    ref, kind = reference_for(store, store.get(third.id))
    assert (ref.id, kind) == (first.id, "baseline")
    assert baseline_for(store, store.get(first.id)) is None  # a baseline has no reference of its own
    clear_baseline(store, first.id)
    assert reference_for(store, store.get(third.id))[1] == "previous"


def test_findings_suggest_the_next_goal(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], app_args=["--heavy-transfers"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    found = {f.id: f for f in advise(session, store)}
    assert found["transfers-dominate"].next == {"goal": "breakdown", "label": "See every transfer and allocation"}
    assert "next" in found["transfers-dominate"].to_dict()


def test_copy_as_command_runs(sdk, tmp_path, capsys, monkeypatch):
    """The command the app shows for a profile is accepted by the CLI and produces the same session."""
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    cfg = {"classpath": "app.jar", "main_class": "demo.Main", "app_args": ["--size", "{size}"],
           "device_tasks": ["compute.mxm"], "repetitions": 2, "baseline_args": ["--sequential"]}
    args = code_args("sweep", cfg, ["java", "ptx:2:0"], goal="size",
                     sweep={"parameter": "size", "values": "64,1024", "where": "arg"})
    line = command_line(args)
    assert line.startswith("tornado-perf sweep --target java --target ptx:2:0 --goal size")
    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    argv = shlex.split(line)[1:] if not sys.platform.startswith("win") else args
    assert main(["--settings", str(settings), "--tornado-sdk", str(sdk), "--json", *argv]) == 0
    out = json.loads(capsys.readouterr().out)
    assert out["session"]["kind"] == "sweep" and out["sweep"]["crossover"]
    assert command_line(["run"], host="me@gpu") == "tornado-perf remote me@gpu run"
    trace = app_args({"name": "srv", "command": "./start.sh --port 1", "ready": "url",
                      "ready_value": "http://127.0.0.1:1/", "workload": "./load.sh", "stop": "after-workload"},
                     goal="breakdown")
    assert trace[:5] == ["trace", "--name", "srv", "--goal", "breakdown"] and trace[-2:] == ["--command",
                                                                                         "./start.sh --port 1"]
    assert jvm_args(42, goal="java", duration=10) == ["attach", "--pid", "42", "--duration", "10", "--goal", "java"]


def test_cli_goal_rules(sdk, tmp_path, capsys, monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    base = ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]
    code = main([*base, "run", "--target", "ptx:2:0", "--goal", "devices", "--", "-cp", "a", "M"])
    assert code == 1 and "tornado-perf compare" in json.loads(capsys.readouterr().out)["error"]
    code = main([*base, "run", "--target", "ptx:2:0", "--goal", "breakdown", "--task", "compute.mxm", "--",
                 "-cp", "a", "M"])
    out = json.loads(capsys.readouterr().out)
    assert code == 0 and out["session"]["tools"] == ["tornado-profiler", "tornado-bytecodes"]
    sid = out["session"]["id"]
    assert main([*base, "baseline", "set", sid]) == 0
    capsys.readouterr()
    main([*base, "rerun", sid])
    out = json.loads(capsys.readouterr().out)
    assert out["diff"]["against"] == "baseline" and out["diff"]["before"] == sid
    main([*base, "goals"])
    assert len(json.loads(capsys.readouterr().out)["goals"]) == len(GOALS)


def test_goal_availability_on_a_mac_and_with_nvidia():
    from types import SimpleNamespace
    from tornado_perf_core.goals import availability
    from tornado_perf_core.models import JAVA_BASELINE, Target
    metal = Target(backend="metal", vendor="apple", device_type="gpu", name="Apple M4 Pro", device_id="0:0")
    mac = SimpleNamespace(targets=[metal, JAVA_BASELINE], tools={},
                          hardware=SimpleNamespace(os="macos", cpu_vendor="apple"))
    assert availability("energy", mac)["available"] is False
    assert "Apple Metal" in availability("energy", mac)["note"]
    assert "Generated kernel code only" in availability("kernels", mac)["note"]
    assert availability("quick", mac) == {"available": True, "note": ""}
    assert "compared with plain Java" in availability("devices", mac)["note"]
    ptx = Target(backend="ptx", vendor="nvidia", device_type="gpu", name="RTX 4090", device_id="0:0")
    rog = SimpleNamespace(targets=[ptx, JAVA_BASELINE], tools={},
                          hardware=SimpleNamespace(os="linux", cpu_vendor="amd"))
    assert availability("energy", rog)["available"] is True
