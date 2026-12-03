# SPDX-License-Identifier: Apache-2.0
"""Write the vendor-tool parity fixtures: exports as the vendor tools write them (banner lines,
quoted names with commas, units in headers, missing cells), the Python edition's summaries of
them, the commands each wrapping tool builds and the JVM options of perf and async-profiler.
VendorParityTest reads them.

    .venv/bin/python java/tools/make_vendor_parity.py
"""
import json
import shutil
from pathlib import Path

from tornado_perf_core.adapters import ADAPTERS
from tornado_perf_core.adapters.base import Artifact, RunContext
from tornado_perf_core.models import Target, ToolStatus

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "java/core/src/test/resources/parity/vendor"

FILES = {
    "nsys-stats_cuda_gpu_kern_sum.csv": (
        "Generating SQLite file nsys.sqlite\nProcessing [nsys.sqlite] with [cuda_gpu_kern_sum.py]...\n\n"
        "Time (%),Total Time (ns),Instances,Avg (ns),Med (ns),Min (ns),Max (ns),StdDev (ns),Name\n"
        "71.5,\"1,234,567\",10,123456.7,120000.0,110000,150000,1200.5,\"mxm(float*, float*, float*, int)\"\n"
        "28.5,492000,4,123000.0,123000.0,123000,123000,0.0,reduce\n"
        ",,,,,,,,\n"),
    "nsys-stats_cuda_gpu_mem_time_sum.csv": (
        "Time (%),Total Time (ns),Count,Avg (ns),Operation\n"
        "60.0,30000,3,10000.0,[CUDA memcpy Host-to-Device]\n40.0,20000,2,10000.0,[CUDA memcpy Device-to-Host]\n"),
    "vtune-hotspots.csv": (
        "Function,CPU Time,Module,Source File\n"
        "uk.ac.manchester.Main.compute,2.500000,libjvm.so,Main.java\n"
        "\"java.util.HashMap.get(Object)\",0.500000,libjvm.so,\n"
        "[Outside any known module],0.0,,\n"),
    "vtune-gpu.csv": (
        "Computing Task,Computing Task:Total Time,Computing Task:Instance Count,GPU Utilization (%)\n"
        "mxm,0.012500,10,87.5%\nreduce,0.002,4,\n"),
    "uprof/run1/report.csv": (
        "AMD uProf report\n\nEXECUTION ENVIRONMENT\nCPU,AMD Ryzen\n\n"
        "FUNCTION,CPU_TIME,Module\n\"Main::compute\",120,java\n\"Map.get\",30,java\nidle,0,kernel\n\n"
        "MODULES,CPU_TIME\njava,150\n"),
    "perf-report.txt": (
        "# Overhead  Symbol\n#\n    45.20%  [.] Interpreter\n    30.00%  [k] do_syscall_64\n"
        "     4.80%  [.] LMain;::compute\n# comment 9.0% [.] no\n\n"),
    "rocprof/host/run_kernel_stats.csv": (
        "\"Name\",\"Calls\",\"TotalDurationNs\",\"AverageNs\",\"Percentage\"\n"
        "\"mxm\",10,500000,50000.0,83.3\n\"reduce(int, int)\",5,100000,20000.0,16.7\n"),
    "async-profiler.collapsed": (
        "java/lang/Thread.run;Main.main;Main.compute 70\njava/lang/Thread.run;Main.main;Main.compute 30\n"
        "Main.main;java/util/HashMap.get 25\nbroken line\nMain.main;Main.io x\n[unknown];libc.so 5\n"),
    "jmh.json": json.dumps([
        {"benchmark": "demo.Bench.mxm", "mode": "avgt", "threads": 1, "forks": 2, "params": {"size": "512"},
         "primaryMetric": {"score": 12.5, "scoreError": 0.4, "scoreUnit": "ms/op"}},
        {"benchmark": "demo.Bench.reduce", "mode": "thrpt", "primaryMetric": {"score": 1000}}]),
    "capture1.rgp": "RGP", "capture2.rgp": "RGP",
}

SUMMARIES = {  # tool -> [(kind, path, label)]
    "nsight-systems": [("report", "nsys.nsys-rep", "Nsight Systems report"),
                       ("export", "nsys-stats_cuda_gpu_kern_sum.csv", "cuda_gpu_kern_sum"),
                       ("export", "nsys-stats_cuda_gpu_mem_time_sum.csv", "cuda_gpu_mem_time_sum")],
    "vtune": [("export", "vtune-hotspots.csv", "hotspots"), ("export", "vtune-gpu.csv", "gpu")],
    "uprof": [("export", "uprof/run1/report.csv", "report")],
    "perf": [("export", "perf-report.txt", "perf report")],
    "rocprofv3": [("export", "rocprof/host/run_kernel_stats.csv", "kernel_stats")],
    "async-profiler": [("flamegraph", "async-profiler.collapsed", "Collapsed stacks")],
    "jmh": [("report", "jmh.json", "JMH results")],
    "rgp": [("report", "capture1.rgp", "RGP capture"), ("report", "capture2.rgp", "RGP capture")],
}

TARGETS = {"ptx": Target(backend="ptx", vendor="nvidia", device_type="gpu", name="RTX", device_id="0:0"),
           "intel-gpu": Target(backend="spirv", vendor="intel", device_type="gpu", name="Arc", device_id="0:0"),
           "cpu": Target(backend="opencl", vendor="intel", device_type="cpu", name="Core", device_id="1:0")}


def main() -> None:
    shutil.rmtree(OUT, ignore_errors=True)
    files = OUT / "files"
    for name, text in FILES.items():
        (files / name).parent.mkdir(parents=True, exist_ok=True)
        (files / name).write_text(text, encoding="utf-8")
    expected = {"summaries": {}, "empty": {}, "wrap": {}, "jvm_options": {}}
    for tool, arts in SUMMARIES.items():
        adapter = ADAPTERS[tool]
        expected["summaries"][tool] = adapter.summarize(files, [Artifact(tool, k, p, label) for k, p, label in arts])
        expected["empty"][tool] = adapter.summarize(files, [])
    tools = {"nsight-systems": ToolStatus("nsight-systems", "Nsight", True, path="/opt/nsys/bin/nsys"),
             "async-profiler": ToolStatus("async-profiler", "async-profiler", True, path="/opt/ap/bin/asprof",
                                          notes=["agent: /opt/ap/lib/libasyncProfiler.so"])}
    command = ["java", "-cp", "app.jar", "demo.Main", "512"]
    for tkey, target in TARGETS.items():
        for options in ({}, {"vtune": {"analysis": "memory-access"}, "nsight-systems": {"trace": "cuda"},
                             "uprof": {"config": "assess"}, "async-profiler": {"event": "alloc"}}):
            ctx = RunContext(session_dir=Path("/S"), run_dir=Path("/S/pass-1"), target=target, os_name="linux",
                             tools=tools, options=options)
            key = f"{tkey}{'+options' if options else ''}"
            expected["wrap"][key] = {t: ADAPTERS[t].wrap(ctx, command) for t in
                                     ("nsight-systems", "vtune", "uprof", "perf", "rocprofv3")}
            expected["jvm_options"][key] = {t: ADAPTERS[t].jvm_options(ctx) for t in ("perf", "async-profiler", "jmh")}
    expected["manual"] = {a.id: a.instructions(None) for a in ADAPTERS.values() if a.manual_capture}
    (OUT / "expected.json").write_text(json.dumps(expected, indent=1, sort_keys=True), encoding="utf-8")
    print(f"wrote {len(SUMMARIES)} tools to {OUT}")


if __name__ == "__main__":
    main()
