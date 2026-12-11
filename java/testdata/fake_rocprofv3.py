#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for `rocprofv3 --kernel-trace --stats --output-format csv -d DIR -o NAME -- COMMAND` used by the tests.

Runs the command, then writes DIR/<host>/<pid>/NAME_kernel_stats.csv as rocprofv3 1.0 does, with the kernel name of
TornadoVM's HIP backend on the rog (MatMul_matrixMultiplication). KERNEL_TOTAL_NS and KERNEL_CALLS below are the kernel's
total time and calls (tests copy this file and change them); with ROCPROF_FAIL in the command it exits like a crash."""
import subprocess
import sys
from pathlib import Path

KERNEL_TOTAL_NS = 3000000
KERNEL_CALLS = 5

args = sys.argv[1:]
if args and args[0] == "--version":
    print("rocprofv3 version 1.0.0-fake")
    sys.exit(0)
if "--" not in args or "-d" not in args:
    print("usage: rocprofv3 [options] -- COMMAND", file=sys.stderr)
    sys.exit(2)
out = Path(args[args.index("-d") + 1])
name = args[args.index("-o") + 1] if "-o" in args else "results"
command = args[args.index("--") + 1:]
if "ROCPROF_FAIL" in " ".join(command):
    print("rocprofv3: HSA_STATUS_ERROR_OUT_OF_RESOURCES", file=sys.stderr)
    sys.exit(134)
code = subprocess.call(command)
folder = out / "fakehost" / "12345"
folder.mkdir(parents=True, exist_ok=True)
avg = KERNEL_TOTAL_NS / KERNEL_CALLS
(folder / f"{name}_kernel_stats.csv").write_text(
    '"Name","Calls","TotalDurationNs","AverageNs","Percentage","MinNs","MaxNs","StdDev"\n'
    f'"MatMul_matrixMultiplication",{KERNEL_CALLS},{KERNEL_TOTAL_NS},{avg},97.5,{avg},{avg},0.0\n'
    f'"lookUpBufferAddress",{KERNEL_CALLS},77000,15400.0,2.5,15400,15400,0.0\n', encoding="utf-8")
sys.exit(code)
