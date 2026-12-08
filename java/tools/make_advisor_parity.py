# SPDX-License-Identifier: Apache-2.0
"""Write the advisor parity fixtures: sessions recorded by the Python edition (with the stand-in
TornadoVM launcher of its tests) plus a few written by hand, and the Python advisor's findings for
each. The Java edition's AdvisorParityTest reads both and must give the same findings.

    .venv/bin/python java/tools/make_advisor_parity.py
"""
import json
import shutil
import sys
import tempfile
from pathlib import Path

from tornado_perf_core.advisor import advise_session
from tornado_perf_core.comparison import compare, diff, drop_covered
from tornado_perf_core.discovery import discover
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, RunConfig, SessionStore
from tornado_perf_core.settings import Settings

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "packages/tornado-perf-core/tests/data"
OUT = ROOT / "java/core/src/test/resources/parity/advisor"


def main() -> None:
    if OUT.exists():
        shutil.rmtree(OUT)
    store = SessionStore(OUT / "sessions")
    with tempfile.TemporaryDirectory() as tmp:
        sdk = Path(tmp) / "sdk"
        (sdk / "bin").mkdir(parents=True)
        for name in ("devices_mixed.txt", "bytecodes.txt"):
            shutil.copy(DATA / name, sdk / "bin" / name)
        shutil.copy(DATA / "fake_tornado.py", sdk / "bin" / "tornado.py")
        env = discover(Settings(tornado_sdk=str(sdk)))
        runner = Runner(store)
        ids = {}

        def run(name, args, target, tools, **kw):
            cfg = RunConfig(name=name, classpath=tmp, main_class="demo.Main", app_args=args,
                            device_tasks=["compute.mxm"], **kw)
            ids[name] = runner.start(env, cfg, env.target(target), tools, wait=True).id

        tools = ["tornado-profiler", "tornado-bytecodes", "tornado-kernels"]
        run("plain", ["1024"], "spirv:0:0", tools)
        run("heavy", ["--heavy-transfers"], "ptx:2:0", tools, repetitions=3)
        run("recompile", ["--recompile"], "opencl:1:0", tools)
        run("fp64", ["--fp64"], "opencl:1:2", tools)
        run("bailout", ["--bailout"], "spirv:0:0", ["tornado-profiler"])
        run("naive", ["--naive-kernel"], "ptx:2:0", tools)
        run("unrecorded", ["--naive-kernel"], "ptx:2:0", ["tornado-profiler"])  # no generated kernel
        run("tiled", ["--naive-kernel", "--local-memory"], "ptx:2:0", tools)
        run("simd", ["--naive-kernel", "--local-memory", "--matrix-units"], "ptx:2:0", tools)
        cfg = RunConfig(name="cmp", classpath=tmp, main_class="demo.Main", app_args=["512"], device_tasks=["compute.mxm"],
                        baseline_args=["--sequential"])
        ids["comparison"] = runner.start_comparison(env, cfg, [env.target(k) for k in ("spirv:0:0", "opencl:1:0", "opencl:1:1", "java")],
                                                    ["tornado-profiler"], wait=True).id

    # written by hand: data from tools the stand-in launcher does not produce
    def craft(name, kind="run", target=None, summaries=None, passes=None):
        s = store.create(name, kind=kind, status=COMPLETED, target=target or {}, tools=list((summaries or {}).keys()))
        s.summaries = summaries or {}
        s.passes = passes or [{"index": 1, "exit_code": 0, "wall_time_s": 2.0, "wall_times": [2.0, 2.6, 1.7], "dir": "pass-1"}]
        store.save(s)
        ids[name] = s.id

    gpu = {"backend": "ptx", "vendor": "nvidia", "device_type": "gpu", "name": "NVIDIA GeForce RTX 3070", "device_id": "2:0",
           "key": "ptx:2:0", "label": "PTX 2:0 · NVIDIA GeForce RTX 3070"}
    craft("vendor", target=gpu, summaries={"nsight-systems": {"kernels": [
        {"name": "mxm", "time_ns": 9e6, "metrics": {"Achieved Occupancy": 31.5}},
        {"name": "reduce", "time_ns": 3e6, "metrics": {"Stall %": 55.0}},
        {"name": "copy", "time_ns": 2e6, "metrics": {"DRAM Bandwidth %": 82.0}}]}})
    craft("java", target={"backend": "java", "key": "java", "label": "Plain Java (baseline)", "device_type": "jvm"},
          summaries={"jfr": {"metrics": {"gc_time_ms": 900.0, "gc_count": 12, "samples": 400},
                             "hot_methods": [{"method": "demo.Main.loop", "samples": 300, "share": 0.75}],
                             "app_methods": [{"method": "demo.Main.loop", "samples": 300, "share": 0.75},
                                             {"method": "demo.Main.fill", "samples": 60, "share": 0.15}]}})
    # before/after with 3 launches each: Welch's t-test in diff (real, real but small)
    for name, times in (("timed", [1.0, 1.02, 0.99]), ("slower", [1.5, 1.52, 1.49]), ("slightly", [1.01, 1.025, 1.0]),
                        ("steady", [1.0, 1.0001, 0.9999]), ("nudged", [1.012, 1.0121, 1.0119])):
        craft(name, target=gpu, passes=[{"index": 1, "exit_code": 0, "wall_time_s": times[0], "wall_times": times,
                                         "dir": "pass-1"}])
    # NVIDIA GPU state: one side held back by its thermal limit (diff says so; under 0.5 s is ignored)
    for name, held in (("cool", {"sw_power_cap": 0.2}), ("hot", {"sw_thermal": 2.0, "sw_power_cap": 0.2})):
        craft(name, target=gpu, passes=[{"index": 1, "exit_code": 0, "wall_time_s": 1.0, "wall_times": [1.0, 1.02, 0.99],
                                         "dir": "pass-1"}])
        s = store.get(ids[name])
        s.environment = {"gpu": {"before": [{"bus_id": "00000000:64:00.0", "pstate": "P0", "sm_clock_mhz": 2900.0}],
                                 "throttled_s": held}}
        store.save(s)
    # a failed run: diff says so instead of comparing
    craft("broken", target=gpu, passes=[{"index": 1, "exit_code": 1, "wall_time_s": None, "wall_times": [], "dir": "pass-1"}])
    broken = store.get(ids["broken"])
    broken.status, broken.message = "failed", "Pass 1 exited with code 1. Error: Could not find or load main class MatMul"
    store.save(broken)
    # a kernel-bound run whose vendor profile has kernel times only (Nsight Systems): the finding stays
    naive = store.get(ids["naive"])
    nsys = store.create("nsys", kind="run", status=COMPLETED, target=naive.target, tools=[*naive.tools, "nsight-systems"])
    nsys.summaries = {**naive.summaries, "nsight-systems": {"kernels": [
        {"name": "matrixMultiplication", "time_ns": 9e8, "calls": 100, "metrics": {"Avg (ns)": 9e6}}], "metrics": {}}}
    nsys.passes = naive.passes
    store.save(nsys)
    ids["nsys"] = nsys.id
    craft("attach", kind="attach", summaries={"jfr": {"metrics": {"samples": 200, "idle_share": 0.95, "gc_count": 0}}},
          passes=[{"index": 1, "exit_code": 0, "wall_time_s": 30.0, "dir": "pass-1"}])

    expected = {name: advise_session(store, sid) for name, sid in ids.items()}
    children = [store.get(c) for c in store.get(ids["comparison"]).children]
    comparison = compare(children)
    comparison["hints_shown"] = drop_covered(comparison["hints"], expected["comparison"])
    diffs = {f"{a}->{b}": diff(store.get(ids[a]), store.get(ids[b]))
             for a, b in (("plain", "heavy"), ("plain", "recompile"), ("heavy", "plain"), ("vendor", "java"),
                                ("timed", "slower"), ("timed", "slightly"), ("steady", "nudged"),
                                ("cool", "hot"), ("timed", "broken"))}
    (OUT / "expected.json").write_text(json.dumps({"ids": ids, "advice": expected, "comparison": comparison,
                                                   "diffs": diffs}, indent=1), encoding="utf-8")
    print(f"{len(ids)} sessions, {sum(len(r['findings']) for a in expected.values() for r in a['runs'])} findings -> {OUT}")


if __name__ == "__main__":
    sys.exit(main())
