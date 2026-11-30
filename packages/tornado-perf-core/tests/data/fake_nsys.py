#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for `nsys profile` / `nsys stats` used by the tests."""
import subprocess
import sys
from pathlib import Path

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
    report = args[args.index("--report") + 1]
    prefix = args[args.index("--output") + 1]
    if report == "cuda_gpu_kern_sum":
        Path(f"{prefix}_cuda_gpu_kern_sum.csv").write_text(
            "Generating SQLite file\n"
            "Time (%),Total Time (ns),Instances,Avg (ns),Med (ns),Min (ns),Max (ns),StdDev (ns),Name\n"
            "90.0,2400000,5,480000,480000,470000,490000,1000,matrixMultiplication\n"
            "10.0,100000,5,20000,20000,20000,20000,0,lookUpBufferAddress\n")
    elif report == "cuda_gpu_mem_time_sum":
        Path(f"{prefix}_cuda_gpu_mem_time_sum.csv").write_text(
            "Time (%),Total Time (ns),Count,Avg (ns),Med (ns),Min (ns),Max (ns),StdDev (ns),Operation\n"
            "70.0,800000,5,160000,160000,150000,170000,10,[CUDA memcpy Host-to-Device]\n")
