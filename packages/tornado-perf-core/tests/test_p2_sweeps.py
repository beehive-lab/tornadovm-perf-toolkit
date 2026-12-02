# SPDX-License-Identifier: Apache-2.0
import shutil
from pathlib import Path

import pytest

from tornado_perf_core.discovery import discover
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, RunConfig, SessionStore
from tornado_perf_core.settings import Settings
from tornado_perf_core.sweeps import SweepSpec, parse_values, sweep_result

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


def test_parse_values():
    assert parse_values("128, 256 512") == ["128", "256", "512"]
    assert parse_values("128..1024x2") == ["128", "256", "512", "1024"]
    with pytest.raises(ValueError):
        parse_values("10..100x1")


def test_spec_validation():
    with pytest.raises(ValueError):
        SweepSpec("x", ["1"], where="jvm", template="-Dfoo=1")
    with pytest.raises(ValueError):
        SweepSpec("x", ["1"], where="setting", template="timeout_s")
    with pytest.raises(ValueError):
        SweepSpec("x", [])


def test_size_sweep_finds_crossover(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(name="mm", main_class="demo.Main", app_args=["--size", "{size}"], baseline_args=["--sequential"],
                    device_tasks=["compute.mxm"])
    targets = [env.target("java"), env.target("ptx:2:0"), env.target("opencl:1:1")]
    parent = Runner(store).start_sweep(env, cfg, targets, ["tornado-profiler"], SweepSpec("size", ["64", "1024"]),
                                       wait=True)
    assert parent.kind == "sweep" and parent.status == COMPLETED and len(parent.children) == 6
    children = [store.get(c) for c in parent.children]
    assert {c.config["sweep_value"] for c in children} == {"64", "1024"}
    assert all(c.status == COMPLETED for c in children)
    result = sweep_result(parent, children)
    assert result["values"] == ["64", "1024"]
    assert result["crossover"]["accelerator_beats_java"]["value"] == "1024"
    assert result["crossover"]["gpu_beats_cpu"]["value"] == "64"
    assert any("faster than plain Java" in line for line in result["summary"])
    again = Runner(store).rerun(env, parent.id, wait=True)
    assert again.kind == "sweep" and len(again.children) == 6


def test_parameter_sweep_jvm_and_setting(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(name="mm", main_class="demo.Main", device_tasks=["compute.mxm"])
    spec = SweepSpec("option", ["1", "2"], where="jvm", template="-Dmy.option={value}")
    parent = Runner(store).start_sweep(env, cfg, [env.target("ptx:2:0")], ["tornado-profiler"], spec, wait=True)
    child = store.get(parent.children[1])
    assert "-Dmy.option=2" in child.config["jvm_options"]
    assert "-Dmy.option=2" in " ".join(child.passes[0]["command"])
    result = sweep_result(parent, [store.get(c) for c in parent.children])
    assert result["best_value"]["ptx:2:0"] in ("1", "2") and "best option" in result["summary"][0]

    spec = SweepSpec("warm-up", ["0", "2"], where="setting", template="warmup_runs")
    parent = Runner(store).start_sweep(env, cfg, [env.target("ptx:2:0")], ["tornado-profiler"], spec, wait=True)
    assert store.get(parent.children[1]).passes[0]["warmup_runs"] == 2


def test_missing_placeholder_is_reported(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(name="mm", main_class="demo.Main", app_args=["512"])
    with pytest.raises(ValueError, match=r"\{size\}"):
        Runner(store).start_sweep(env, cfg, [env.target("ptx:2:0")], [], SweepSpec("size", ["1"]))
