#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for `nsys profile` / `nsys stats` used by the tests."""
import subprocess
import sys
from pathlib import Path



def write_report(report: str, prefix: str) -> None:
    import os
    if os.environ.get("FAKE_NSYS_OLD"):  # an older Nsight Systems: the reports have the old names
        report = {"gpukernsum": "cuda_gpu_kern_sum", "gpumemtimesum": "cuda_gpu_mem_time_sum"}.get(report, "")
        prefix = prefix + "_old"
    elif report not in ("cuda_gpu_kern_sum", "cuda_gpu_mem_time_sum"):
        return
    name = {"cuda_gpu_kern_sum": "gpukernsum", "cuda_gpu_mem_time_sum": "gpumemtimesum"}.get(report, report) \
        if os.environ.get("FAKE_NSYS_OLD") else report
    if report == "cuda_gpu_kern_sum":
        Path(f"{prefix}_{name}.csv").write_text(
            "Generating SQLite file\n"
            "Time (%),Total Time (ns),Instances,Avg (ns),Med (ns),Min (ns),Max (ns),StdDev (ns),Name\n"
            "90.0,2400000,5,480000,480000,470000,490000,1000,matrixMultiplication\n"
            "10.0,100000,5,20000,20000,20000,20000,0,lookUpBufferAddress\n")
    elif report == "cuda_gpu_mem_time_sum":
        Path(f"{prefix}_{name}.csv").write_text(
            "Time (%),Total Time (ns),Count,Avg (ns),Med (ns),Min (ns),Max (ns),StdDev (ns),Operation\n"
            "70.0,800000,5,160000,160000,150000,170000,10,[CUDA memcpy Host-to-Device]\n")


args = sys.argv[1:]
if args and args[0] == "--version":
    print("NVIDIA Nsight Systems version 2025.1.1.0-fake")
elif args and args[0] == "profile":
    out = Path(args[args.index("-o") + 1])
    rest = args[args.index("-o") + 2:]
    code = subprocess.call(rest)
    out.with_suffix(".nsys-rep").write_bytes(b"fake report")
    sys.exit(code)
elif args and args[0] == "stats":
    prefix = args[args.index("--output") + 1]
    with open(Path(prefix).parent / "nsys-stats-calls.log", "a", encoding="utf-8") as log:  # for the tests
        log.write(" ".join(a for a in args if a.startswith("--force-export") or a.startswith("cuda") or a.startswith("gpu")) + "\n")
    reports = [args[i + 1] for i, a in enumerate(args) if a == "--report"]
    for one in reports:
        for report in one.split(","):
            write_report(report, prefix)
