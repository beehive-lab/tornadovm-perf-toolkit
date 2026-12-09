# SPDX-License-Identifier: Apache-2.0
import shutil
from pathlib import Path

import pytest

from tornado_perf_core.advisor import advise, advise_session
from tornado_perf_core.comparison import compare
from tornado_perf_core.discovery import discover
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import RunConfig, Session, SessionStore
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


def test_fp64_finding_from_generated_kernels(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], app_args=["--fp64"])
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "tornado-kernels"], wait=True)
    assert session.summaries["tornado-kernels"]["fp64"] is True
    found = {f.id: f for f in advise(session, store)}
    assert found["fp64-on-gpu"].severity == "medium"  # GeForce: slow FP64
    session.target["name"] = "NVIDIA A100-SXM4-40GB"
    assert {f.id: f for f in advise(session, store)}["fp64-on-gpu"].severity == "info"
    cfg.app_args = []
    clean = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "tornado-kernels"], wait=True)
    assert "fp64-on-gpu" not in {f.id for f in advise(clean, store)}


def _vendor_session(metrics: dict) -> Session:
    return Session(id="x", name="x", status="completed", target={"device_type": "gpu", "backend": "ptx"},
                   summaries={"nsight-systems": {"kernels": [
                       {"name": "matmul", "time_ns": 9e6, "calls": 5, "metrics": metrics},
                       {"name": "tiny", "time_ns": 1e5, "calls": 5, "metrics": {"Achieved Occupancy (%)": 5}}]}})


@pytest.mark.parametrize("metrics,expected", [
    ({"Achieved Occupancy (%)": 22.0}, "low-occupancy"),
    ({"XVE Array:Idle (%)": 63.0}, "device-idle"),
    ({"GPU Memory Bandwidth (%)": 85.0}, "memory-bound"),
])
def test_vendor_metric_findings(metrics, expected):
    found = {f.id: f for f in advise(_vendor_session(metrics))}
    assert expected in found and "matmul" in found[expected].title
    assert all("tiny" not in f.title for f in found.values())  # small kernels are ignored


def test_energy_in_comparison(env, tmp_path):
    store = SessionStore(tmp_path / "s")
    cfg = RunConfig(name="e", main_class="demo.Main", device_tasks=["compute.mxm"])
    parent = Runner(store).start_comparison(env, cfg, [env.target("ptx:2:0"), env.target("spirv:0:0")],
                                            ["tornado-profiler"], wait=True)
    children = [store.get(c) for c in parent.children]
    rows = compare(children)["rows"]
    assert all(r["energy_j"] and r["power_mw"] for r in rows)
    assert any("energy-efficient" in h["text"] for h in compare(children)["hints"])
    ids = [f["id"] for run in advise_session(store, parent.id)["runs"] for f in run["findings"]]
    # the fast PTX device draws 250 W, the slow SPIR-V device 40 W: the slow one uses less energy
    assert ids.count("energy") == 1


def test_cuda_c_kernels_are_recognised(tmp_path):
    """TornadoVM's CUDA backend prints CUDA C (extern "C" __global__ void ...), not PTX."""
    from tornado_perf_core.adapters.tornado_native import TornadoKernelsAdapter
    from tornado_perf_core.adapters.base import Artifact
    (tmp_path / "stdout.log").write_text('extern "C" __global__ void MatMul_matrixMultiplication(long long *ctx, '
                                         "double *a) {\n  double x = a[0];\n}\nMatMul size=1024\n")
    summary = TornadoKernelsAdapter().summarize(tmp_path, [Artifact("tornado-kernels", "kernels", "stdout.log",
                                                                    "Generated kernel code")])
    assert summary["metrics"]["kernels"] == 1 and summary["fp64"] is True


def test_tornadovm_helpers_are_not_double_precision(tmp_path):
    """TornadoVM 8.2's HIP C puts helpers such as tc_isnan(double x) before every kernel (rog: a float-only MatMul on
    a Radeon 890M was flagged as FP64). Only the program's own code counts."""
    from pathlib import Path
    from tornado_perf_core.adapters.tornado_native import TornadoKernelsAdapter
    from tornado_perf_core.adapters.base import Artifact
    real = (Path(__file__).parent / "data" / "kernels_hip_rog.txt").read_text(encoding="utf-8")
    art = [Artifact("tornado-kernels", "kernels", "stdout.log", "Generated kernel code")]

    def summary(text):
        (tmp_path / "stdout.log").write_text(text, encoding="utf-8")
        return TornadoKernelsAdapter().summarize(tmp_path, art)

    hip = summary(real)
    assert hip["metrics"] == {"kernels": 1, "fp64_lines": 0} and hip["fp64"] is False
    # a double in the kernel itself still counts
    doubled = summary(real.replace("  float v15;", "  double v15;"))
    assert doubled["fp64"] is True and doubled["fp64_examples"] == ["double v15;"]
    # a helper definition outside the guard is still TornadoVM's
    unguarded = summary("static __device__ __forceinline__ bool tc_isnan(double x) { return x != x; }\n"
                        'extern "C" __global__ void k(float *a) {\n  a[0] = 1.0f;\n}\n')
    assert unguarded["fp64"] is False
