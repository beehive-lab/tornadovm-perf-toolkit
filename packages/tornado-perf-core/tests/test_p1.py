# SPDX-License-Identifier: Apache-2.0
"""Projects, repetitions, re-run, before/after diff, advisor and the JSON command-line contract."""
import json
import os
import shutil
import sys
import zipfile
from pathlib import Path

import pytest

from tornado_perf_core.advisor import advise, advise_session
from tornado_perf_core.cli import main
from tornado_perf_core.comparison import diff
from tornado_perf_core.discovery import discover
from tornado_perf_core.projects import ProjectStore, detect, jar_main_class, previous_run
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, RunConfig, SessionStore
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


@pytest.fixture
def store(tmp_path):
    return SessionStore(tmp_path / "sessions")


def _maven_project(root: Path) -> Path:
    src = root / "app" / "src" / "main" / "java" / "demo"
    src.mkdir(parents=True)
    (root / "app" / "pom.xml").write_text("<project/>", encoding="utf-8")
    (src / "MatMul.java").write_text("package demo;\npublic class MatMul {\n"
                                     "  public static void main(String[] args) {}\n}\n", encoding="utf-8")
    (src / "Util.java").write_text("package demo;\nclass Util {}\n", encoding="utf-8")
    (root / "app" / "target" / "classes").mkdir(parents=True)
    return root / "app"


def test_detect_maven_jar_and_classes(tmp_path, monkeypatch):
    monkeypatch.setenv("PATH", "")  # no mvn: the project is still created, with a note
    project = detect(_maven_project(tmp_path))
    assert project.source == "maven"
    assert project.main_classes == ["demo.MatMul"]
    assert project.config["main_class"] == "demo.MatMul"
    assert project.config["classpath"].startswith(str(tmp_path / "app" / "target" / "classes"))
    assert any("Maven not found" in n for n in project.notes)

    jar = tmp_path / "app.jar"
    with zipfile.ZipFile(jar, "w") as zf:
        zf.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: demo.Ma\r\n inMat\r\n")
    assert jar_main_class(jar) == "demo.MainMat"
    assert detect(jar).config["mode"] == "jar"

    classes = tmp_path / "out" / "classes"
    classes.mkdir(parents=True)
    (tmp_path / "out" / "lib").mkdir()
    assert "lib" in detect(classes).config["classpath"]


def test_project_store_learns_tasks_and_history(tmp_path, env, store, monkeypatch):
    monkeypatch.setenv("PATH", "")
    projects = ProjectStore(tmp_path / "projects")
    project = projects.save(detect(_maven_project(tmp_path), run_build_tool=False))
    monkeypatch.undo()
    cfg = project.run_config()
    cfg.device_tasks = ["compute.mxm"]
    cfg.repetitions, cfg.warmup_runs = 3, 1
    session = Runner(store).start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler", "tornado-bytecodes"],
                                  wait=True)
    assert session.status == COMPLETED and session.project == project.id
    assert len(session.wall_times) == 3 and session.passes[0]["warmup_runs"] == 1
    assert session.wall_time_cv is not None
    project = projects.learn_tasks(projects.get(project.id), session)
    assert "compute.mxm" in project.known_tasks
    assert [s.id for s in projects.history(project.id, store)] == [session.id]


def test_rerun_and_diff(env, store):
    runner = Runner(store)
    cfg = RunConfig(name="demo", main_class="demo.Main", device_tasks=["compute.mxm"], project="p1",
                    app_args=["--heavy-transfers"])
    first = runner.start(env, cfg, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    second = runner.rerun(env, first.id, overrides={"app_args": []}, wait=True)
    assert second.status == COMPLETED and second.tools == first.tools
    assert previous_run(store, second).id == first.id
    result = diff(first, second)
    copy_in = next(r for r in result["rows"] if r["metric"] == "Copy-in time")
    assert copy_in["change"] == pytest.approx(-0.9) and copy_in["verdict"] == "better"
    assert result["tasks"][0]["task"] == "compute.mxm"
    assert "Wall time" in result["summary"] or "Not enough" in result["summary"]



@pytest.mark.parametrize("after,verdict", [
    ([1.5, 1.52, 1.49], "Wall time regressed by 50.0%, a real change (p < 0.001; after/before 1.498, "
                        "95% interval 1.453 to 1.546)."),
    ([1.012, 1.0121, 1.0119], "Wall time changed by 1.2%: real (p < 0.001) but under 3%."),
    ([1.01, 1.025, 1.0], "Wall time changed by 1.0%, not distinguishable from noise (p = 0.506; 95% interval "
                         "of after/before 0.977 to 1.041); repeat with more repetitions."),
    ([1.3], "Wall time regressed by 30.0%."),  # one launch: no test
])
def test_diff_says_whether_the_change_is_real(store, after, verdict):
    def session(times):
        s = store.create("t", kind="run", status=COMPLETED, target={"key": "ptx:2:0"}, tools=[])
        s.passes = [{"index": 1, "exit_code": 0, "wall_time_s": times[0], "wall_times": times, "dir": "pass-1"}]
        store.save(s)
        return s
    before = [1.0, 1.0001, 0.9999] if after[0] == 1.012 else [1.0, 1.02, 0.99]
    result = diff(session(before), session(after))
    assert result["summary"] == verdict
    assert result["test"]["significant"] is (None if len(after) == 1 else verdict.endswith("1.546)."))


def _findings(env, store, args, target="ptx:2:0", tools=("tornado-profiler", "tornado-bytecodes"), **cfg):
    config = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], app_args=args, **cfg)
    session = Runner(store).start(env, config, env.target(target), list(tools), wait=True)
    return {f.id: f for f in advise(session, store)}, session


def test_a_kernel_that_takes_the_time_is_the_finding(env, store):
    found, session = _findings(env, store, ["--naive-kernel"])
    f = found["kernel-bound"]
    assert f.severity == "medium" and f.impact_share >= 0.8 and "KernelContext" in f.snippet
    # no generated kernel in this run (goal quick): the advice covers a kernel with and without local memory
    assert "not recorded in this run" in f.explanation and f.evidence["generated kernel"] == "not recorded"
    assert f.fix.startswith("If the kernel does not use local memory yet") and "If it already does" in f.fix
    assert "transfers-dominate" not in found and "problem-too-small" not in found
    plain, _ = _findings(env, store, [])
    assert "kernel-bound" not in plain  # the kernel is a small part there
    on_cpu, _ = _findings(env, store, ["--naive-kernel"], target="opencl:1:1")
    assert "kernel-bound" not in on_cpu  # GPUs only
    tools = ("tornado-profiler", "tornado-kernels")
    naive, _ = _findings(env, store, ["--naive-kernel"], tools=tools)
    tiled, s = _findings(env, store, ["--naive-kernel", "--local-memory"], tools=tools)
    assert s.summaries["tornado-kernels"]["local_memory"] and not naive["kernel-bound"].evidence.get("local memory")
    assert "already uses local memory" in tiled["kernel-bound"].explanation
    assert "outputs per thread" in tiled["kernel-bound"].fix and "s00" in tiled["kernel-bound"].snippet
    assert "matrix units where TornadoVM exposes them" in tiled["kernel-bound"].fix
    recorded = naive["kernel-bound"]  # the generated kernel shows no local memory: tiling, no guessing
    assert recorded.fix.startswith("Reuse data from local") and "generated kernel" not in recorded.evidence
    simd, s = _findings(env, store, ["--naive-kernel", "--local-memory", "--matrix-units"], tools=tools)
    f = simd["kernel-bound"]
    assert s.summaries["tornado-kernels"]["matrix_units"] and f.evidence["matrix units"]
    assert "local memory (KernelContext) and the device's matrix units" in f.explanation
    assert "where TornadoVM exposes them" not in f.fix and "accumulator tiles" in f.fix

def test_kernel_times_alone_from_a_vendor_profiler_keep_the_kernel_finding(env, store):
    _, session = _findings(env, store, ["--naive-kernel"])
    times = {"kernels": [{"name": "mxm", "time_ns": 9e8, "calls": 100, "metrics": {"Avg (ns)": 9e6}}], "metrics": {}}
    session.summaries["nsight-systems"] = times  # Nsight Systems: kernel times, no occupancy or stalls
    store.save(session)
    found = {f.id: f for f in advise(session, store)}
    f = found["kernel-bound"]
    assert f.explanation.endswith("Nsight Systems recorded the kernel times, not why they are long.")
    assert f.evidence["kernel times from"] == "Nsight Systems" and "Nsight Compute" in f.fix
    times["kernels"][0]["metrics"]["Achieved Occupancy"] = 31.5  # a profiler that says why: its finding instead
    store.save(session)
    found = {f.id: f for f in advise(session, store)}
    assert "kernel-bound" not in found and "low-occupancy" in found

def test_generated_kernels_with_local_memory_and_metal_kernels_are_recognised():
    from tornado_perf_core.adapters.tornado_native import _KERNEL_MARKERS, _LOCAL_MEMORY
    code = ("__kernel void a(__global float *x) { __local float t[256]; }\n"
            "kernel void b(device float* x [[buffer(0)]]) { threadgroup float t[256]; }\n"
            'extern "C" __global__ void c(float *x) { }\n')
    assert len(_KERNEL_MARKERS.findall(code)) == 3
    # TornadoVM's signatures always carry a local-memory pointer; only array declarations count
    metal = "kernel void MatMul_mxm(device long *_kernel_context [[buffer(0)]], threadgroup uchar *_local_region [[threadgroup(2)]], uint3 _thread_position_in_threadgroup [[thread_position_in_threadgroup]]) {\n  threadgroup_barrier(mem_flags::mem_threadgroup);\n}"
    helper = "static inline void st(simdgroup_float8x8 m, threadgroup float *p, int base) { }"
    opencl = "__kernel void mxm(__global long *_kernel_context, __constant uchar *_constant_region, __local uchar *_local_region, __global int *_atomics) {\n  barrier(CLK_LOCAL_MEM_FENCE);\n}"
    assert not _LOCAL_MEMORY.search(metal) and not _LOCAL_MEMORY.search(helper) and not _LOCAL_MEMORY.search(opencl)
    # CUDA / HIP C and PTX: the local region is a shared buffer in every kernel; only other arrays count
    for none in ("extern __shared__ char _local_region[];", ".shared .align 8 .b8 _local_region[];",
                 ".param .u64 .ptr .shared .align 8 kernel_param_1", "OpTypePointer Workgroup %uchar"):
        assert not _LOCAL_MEMORY.search(none), none
    for some in ("__shared__ float ul_0[256];", "__shared__ volatile float ul_1[64];", ".shared .align 4 .b8 ul_0[1024];"):
        assert _LOCAL_MEMORY.search(some), some
    assert _LOCAL_MEMORY.search(metal.replace("{\n", "{\n  threadgroup float v0[256];\n"))  # as on an M4 Pro
    assert _LOCAL_MEMORY.search(opencl.replace("{\n", "{\n  __local float ul_0[256];\n"))
    from tornado_perf_core.adapters.tornado_native import uses_matrix_units
    prelude = ("static inline simdgroup_float8x8 tc_simdgroup_load(device const float *p, int base) {\n"
               "  simdgroup_float8x8 m;\n  simdgroup_load(m, p + base);\n  return m;\n}\n")
    assert not uses_matrix_units(prelude + metal)  # helpers before the kernel, not used by it
    assert uses_matrix_units(prelude + metal.replace("{\n", "{\n  simdgroup_float8x8 acc = tc_simdgroup_load(arg1, 0);\n"))
    assert uses_matrix_units('extern "C" __global__ void k(half *a) { wmma::mma_sync(c, a, b, c); }')
    assert uses_matrix_units(".entry k() {\n  wmma.mma.sync.aligned.row.col.m16n16k16.f32.f16 {%f1}, {%r1}, {%r2}, {%f1};\n}")
    assert uses_matrix_units('extern "C" __global__ __launch_bounds__(256) void k(float *d) {\n'
                             '  acc = __builtin_amdgcn_mfma_f32_32x32x8f16(a, b, acc, 0, 0, 0);\n}')  # HIP

def test_diff_of_a_failed_run_says_so(env, store):
    runner = Runner(store)
    good = runner.start(env, RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p"),
                        env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    bad = runner.start(env, RunConfig(main_class="demo.Main", app_args=["--fail"], device_tasks=["compute.mxm"],
                                      project="p"), env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert bad.status == "failed"
    result = diff(good, bad)
    assert "Last output:" in bad.message  # the session keeps the program's output; diff gives only the cause
    cause = bad.message.split(" Last output:")[0]
    assert result["unfinished"] == {"after": {"status": "failed", "message": cause}}
    assert result["rows"] == [] and result["tasks"] == []
    assert result["summary"] == f"The after session {bad.id} failed: {cause} Nothing to compare: run it again."
    assert "unfinished" not in diff(good, good)


def test_diff_says_when_the_runs_used_different_tool_options(env, store):
    runner = Runner(store)
    config = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p")
    plain = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    traced = runner.start(env, RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p",
                                         tool_options={"nsight-systems": {"trace": "cuda,nvtx,osrt"}, "jfr": {"settings": "default"}}),
                          env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    result = diff(plain, traced)
    assert result["tool_options"] == {"before": [], "after": ["jfr.settings=default", "nsight-systems.trace=cuda,nvtx,osrt"]}
    assert result["summary"].endswith("The runs used different tool options (before: none; after: jfr.settings=default, "
                                      "nsight-systems.trace=cuda,nvtx,osrt): they change what the profilers record and "
                                      "their overhead, so compare runs made with the same options.")
    assert "tool_options" not in diff(traced, traced)


def test_diff_says_when_the_runs_used_different_tools(env, store):
    runner = Runner(store)
    config = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p")
    quick = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    traced = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler", "tornado-bytecodes"], wait=True)
    result = diff(quick, traced)
    assert result["tools"] == {"before": ["tornado-profiler"], "after": ["tornado-bytecodes", "tornado-profiler"]}
    assert result["summary"].endswith("The runs used different tools (before: tornado-profiler; after: "
                                      "tornado-bytecodes, tornado-profiler): profilers add their own overhead, so "
                                      "compare runs made with the same goal.")
    assert "tools" not in diff(quick, quick)

def test_the_nvidia_gpu_state_is_parsed_from_nvidia_smi():
    from tornado_perf_core.env.gpu_state import parse_nvidia_smi, throttled
    [gpu] = parse_nvidia_smi((DATA / "nvidia_smi_q.txt").read_text(encoding="utf-8"))
    assert gpu["name"] == "NVIDIA GeForce RTX 5080 Laptop GPU" and gpu["pstate"] == "P4"
    assert (gpu["sm_clock_mhz"], gpu["sm_clock_max_mhz"], gpu["power_w"], gpu["power_limit_w"], gpu["temperature_c"]) == \
        (1492.0, 3090.0, 21.63, 80.0, 71.0)
    assert gpu["throttle_counters_s"] == {"sw_power_cap": 7261.02, "sw_thermal": 7261.02, "hw_thermal": 0.0,
                                          "hw_power_brake": 0.0}
    assert gpu["active_reasons"] == ["SW Thermal Slowdown"]
    later = {**gpu, "throttle_counters_s": {**gpu["throttle_counters_s"], "sw_thermal": 7263.52}}
    assert throttled([gpu], [later]) == {"sw_thermal": 2.5}


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake nvidia-smi is a POSIX script")
def test_a_run_records_the_gpu_state_and_diff_says_when_it_was_held_back(env, store, monkeypatch, tmp_path):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    (bin_dir / "nvidia-smi").symlink_to(DATA / "fake_nvidia_smi.py")
    monkeypatch.setenv("PATH", f"{bin_dir}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.setenv("FAKE_SMI_STATE", str(tmp_path / "calls"))
    runner = Runner(store)
    config = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p")
    hot = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    gpu = hot.environment["gpu"]
    assert gpu["before"][0]["sm_clock_mhz"] == 1492.0 and gpu["counters_s"] == {"sw_thermal": 2.0}
    # held back while busy: from the samples, not the counters
    assert list(gpu["throttled_s"]) == ["sw_thermal"] and gpu["throttled_s"]["sw_thermal"] >= 0.5
    assert gpu["sampled"]["busy_sm_clock_mhz"] == 1492.0 and gpu["sampled"]["sm_clock_max_mhz"] == 3090.0
    on_cpu = runner.start(env, config, env.target("opencl:1:1"), ["tornado-profiler"], wait=True)
    assert "gpu" not in on_cpu.environment  # not an NVIDIA device
    # a laptop's counters grow while the GPU idles: an idle GPU is not "held back"
    monkeypatch.setenv("FAKE_SMI_IDLE", "1")
    idle = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert idle.environment["gpu"]["counters_s"] == {"sw_thermal": 2.0} and idle.environment["gpu"]["throttled_s"] == {}
    assert idle.environment["gpu"]["sampled"]["busy_s"] == 0
    monkeypatch.delenv("FAKE_SMI_IDLE")
    monkeypatch.setenv("FAKE_SMI_OLD_DRIVER", "1")  # clocks_throttle_reasons.* instead
    old = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    assert "sw_thermal" in old.environment["gpu"]["throttled_s"]
    result = diff(idle, hot)
    held = hot.environment["gpu"]["throttled_s"]["sw_thermal"]
    assert result["gpu_throttled_s"] == {"after": {"sw_thermal": held}}
    assert result["gpu_state"]["after"]["busy_sm_clock_mhz"] == 1492.0
    assert (f"The GPU worked in a different state in the two runs (before: not held back, 80 W limit; after: thermal "
            f"slowdown {held:.1f} s, 1492 of 3090 MHz while busy, 80 W limit)") in result["summary"]
    # held back the same way in both runs (a laptop GPU at its power limit): the same state, nothing to say
    same = diff(old, hot)
    assert "gpu_state" not in same and "gpu_throttled_s" not in same and "GPU" not in same["summary"]
    assert "gpu_state" not in diff(idle, idle)

def test_a_measurement_that_started_and_ended_inside_a_run_is_recorded(store, monkeypatch):
    """rog: CUDA on the RTX 5080 ran from 20:37:39 to 20:38:10, HIP on the Radeon 890M from 20:37:43 to 20:37:58.
    The HIP run saw CUDA's lock; the CUDA run saw nothing, looking only at its start and end (its launches took
    5.0-5.6 s against 2.7 s alone, and diff called that a real regression). The overlap log tells it."""
    import json
    from tornado_perf_core.measure_lock import OVERLAP_LOG, MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    log = store.root / OVERLAP_LOG
    store.root.mkdir(parents=True, exist_ok=True)
    # an old run that crashed (a start, no end, its lock free) is not concurrent with anything later
    log.write_text(json.dumps({"device": "opencl-1-0", "session": "crashed", "start": 1.0}) + "\n", encoding="utf-8")
    cuda = MeasureLock(store.root, "cuda:0:0")
    assert cuda.acquire("cuda-run", wait=False)
    try:
        assert cuda.others("cuda-run") == []
        hip = MeasureLock(store.root, "hip:0:0")
        assert hip.acquire("hip-run", wait=False)
        assert hip.others("hip-run") == [{"device": "cuda-0-0", "session": "cuda-run"}]
        hip.release()  # ended before the CUDA run: its lock is free again
        assert cuda.others("cuda-run") == [{"device": "hip-0-0", "session": "hip-run"}]
    finally:
        cuda.release()
    later = MeasureLock(store.root, "cuda:0:0")  # a run after both: nothing overlapped it
    assert later.acquire("later-run", wait=False)
    try:
        assert later.others("later-run") == []
    finally:
        later.release()
    entries = [json.loads(line) for line in log.read_text(encoding="utf-8").splitlines()]
    assert [(e["session"], "end" in e) for e in entries[1:]] == [
        ("cuda-run", False), ("hip-run", False), ("hip-run", True), ("cuda-run", True), ("later-run", False),
        ("later-run", True)]


def test_without_per_device_locks_nothing_is_logged(store):
    from tornado_perf_core.measure_lock import OVERLAP_LOG, MeasureLock
    lock = MeasureLock(store.root, "cuda:0:0")
    store.root.mkdir(parents=True, exist_ok=True)
    assert lock.acquire("run", wait=False)
    lock.release()
    assert not (store.root / OVERLAP_LOG).exists()


def test_a_run_alongside_another_device_is_recorded_and_diff_says_so(env, store, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    runner = Runner(store)
    config = RunConfig(main_class="demo.Main", device_tasks=["compute.mxm"], project="p")
    alone = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    other = MeasureLock(store.root, "opencl:1:0")  # another process measuring on another GPU
    assert other.acquire("someone-else", wait=False)
    try:
        beside = runner.start(env, config, env.target("ptx:2:0"), ["tornado-profiler"], wait=True)
    finally:
        other.release()
    assert beside.status == COMPLETED and beside.environment["lock"] == "device"
    assert beside.environment["concurrent"] == [{"device": "opencl-1-0", "session": "someone-else"}]
    assert "concurrent" not in alone.environment
    result = diff(alone, beside)
    assert result["concurrent"] == {"after": beside.environment["concurrent"]}
    assert result["summary"].endswith("Measured while other devices were measuring (after: opencl-1-0): they share "
                                      "the CPU, memory and PCIe, so the numbers may be disturbed.")
    assert "concurrent" not in diff(alone, alone)

def test_advisor_findings(env, store):
    found, _ = _findings(env, store, ["--heavy-transfers"])
    assert "transfers-dominate" in found and found["transfers-dominate"].severity == "high"
    assert "first-run-cost" in found
    first = found["first-run-cost"]
    # re-running cannot change it (every run is a new JVM that compiles again): no buttons that suggest so
    assert first.try_it is None and first.next is None
    assert "plan.execute();" in first.snippet and "every run" in first.explanation
    assert "repeated-transfers" in found  # bytecode log transfers the same objects repeatedly
    assert "single-run" in found
    t = found["transfers-dominate"]
    assert t.tasks[0]["method"] == "demo.MatMul.matrixMultiplication"
    ctx = t.to_dict()["prompt_context"]
    assert "DataTransferMode.FIRST_EXECUTION" in ctx and "demo.MatMul.matrixMultiplication" in ctx

    found, _ = _findings(env, store, ["--recompile"])
    assert "plan-rebuilt" in found

    found, _ = _findings(env, store, ["--bailout"])
    assert found["not-accelerated"].severity == "high"
    assert "Bailout" in found["not-accelerated"].evidence["messages"][0]


def test_advisor_comparison_level_findings(env, store):
    cfg = RunConfig(name="cmp", main_class="demo.Main", device_tasks=["compute.mxm"])
    # spirv 0:0 is the default device; ptx 2:0 is faster in the fake launcher
    parent = Runner(store).start_comparison(env, cfg, [env.target("spirv:0:0"), env.target("ptx:2:0")],
                                            ["tornado-profiler"], wait=True)
    advice = advise_session(store, parent.id)
    ids = [f["id"] for run in advice["runs"] for f in run["findings"]]
    assert ids.count("wrong-default-device") == 1
    wrong = next(f for run in advice["runs"] for f in run["findings"] if f["id"] == "wrong-default-device")
    assert "getDevice(2, 0)" in wrong["snippet"]


def test_json_contract(sdk, tmp_path, monkeypatch, capsys):
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "s")}), encoding="utf-8")
    base = ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]

    def call(*args):
        code = main([*base, *args])
        return code, json.loads(capsys.readouterr().out)

    monkeypatch.setenv("PATH", "")
    code, out = call("project", "create", str(_maven_project(tmp_path)), "--no-build-tool")
    monkeypatch.undo()
    project = out["project"]["id"]
    assert code == 0 and out["contract"] == 1
    code, out = call("run", "--target", "ptx:2:0", "--project", project, "--task", "compute.mxm", "--repeat", "2")
    assert code == 0 and out["session"]["status"] == "completed"
    assert {"session", "folder", "advice"} <= set(out)
    first = out["session"]["id"]
    code, out = call("rerun", first)
    assert out["diff"]["before"] == first
    code, out = call("diff", first, "latest", "--fail-above", "100")
    assert code == 0 and out["diff"]["rows"]
    code, out = call("advise", first)
    assert out["advice"]["runs"][0]["findings"]
    code, out = call("project", "show", project)
    assert "compute.mxm" in out["project"]["known_tasks"] and len(out["sessions"]) == 2
    code, out = call("advise", "does-not-exist")
    assert code == 1 and "error" in out
