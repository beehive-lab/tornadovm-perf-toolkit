#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for the TornadoVM launcher used by the tests.

Supports --devices, --version, --enableProfiler/--dumpProfiler, --printBytecodes and --jvm.
Writes a profiler dump whose kernel time depends on the selected device so that device
comparison has something to compare.
"""
import json
import os
import re
import sys
import time
from pathlib import Path

DATA = Path(__file__).resolve().parent
sys.stdout.reconfigure(encoding="utf-8")  # Windows consoles default to a legacy code page
args = sys.argv[1:]
if "--devices" in args:
    print((DATA / "devices_mixed.txt").read_text(encoding="utf-8"))
    sys.exit(0)
if "--printJavaFlags" in args:
    print("/opt/jdk/bin/java -server -XX:+UnlockExperimentalVMOptions --add-modules ALL-SYSTEM,tornado.runtime")
    sys.exit(0)
if "--version" in args:
    print("version=1.1.1-dev\nbranch=develop")
    sys.exit(0)

# Like the real launcher's argparse: "--jvm VALUE" / "--params VALUE" fail when VALUE starts with
# "-" (it looks like an option); "--jvm=VALUE" / "--params=VALUE" always work.
for option in ("--jvm", "-J", "--params"):
    if option in args:
        i = args.index(option)
        if i + 1 >= len(args) or args[i + 1].startswith("-"):
            print(f"tornado.py: error: argument {option}: expected one argument", file=sys.stderr)
            sys.exit(2)
jvm = next((a.split("=", 1)[1] for a in args if a.startswith("--jvm=")), "")
if not jvm and "--jvm" in args:
    jvm = args[args.index("--jvm") + 1]
device = re.search(r"\.device=(\d+:\d+)", jvm)
device = device.group(1) if device else "0:0"
scale = {"0:0": 1.0, "1:0": 0.5, "1:1": 3.0, "1:2": 0.8, "2:0": 0.4}.get(device, 1.0)
if "--fail" in " ".join(args):
    print("simulated failure", file=sys.stderr)
    sys.exit(3)

joined = " ".join(args)
# Stand-in for the program's code: flags in "demo.flags" in the classpath folder behave like the
# program's arguments, so a test can "edit the code" and re-run the same command (agent API loop).
if "-cp" in args and args.index("-cp") + 1 < len(args):
    code = Path(args[args.index("-cp") + 1]) / "demo.flags"
    if code.is_file():
        joined += " " + code.read_text(encoding="utf-8").strip()
heavy = "--heavy-transfers" in joined
naive = "--naive-kernel" in joined  # the kernel takes nearly all the time (no data reuse)
kernel_ns = 6_000_000 if naive else 600_000
if "--bailout" in joined:
    print("[TornadoVM] Warning: Bailout from compilation of task compute.mxm. Running the sequential implementation.")
if "--dumpProfiler" in args:
    out = Path(args[args.index("--dumpProfiler") + 1])
    blocks = []
    for i in range(5):
        first = 20 if i == 0 else 1
        compile_ns = 500_000 if (i == 0 or "--recompile" in joined) else 0
        blocks.append(json.dumps({"compute": {
            "TOTAL_TASK_GRAPH_TIME": str(int((3_000_000 if heavy else 6_500_000 if naive else 1_000_000) * scale * first)),
            "TOTAL_KERNEL_TIME": str(int(kernel_ns * scale)),
            "COPY_IN_TIME": str(int((2_000_000 if heavy else 200_000) * scale)),
            "COPY_OUT_TIME": str(int(100_000 * scale)),
            "TOTAL_GRAAL_COMPILE_TIME": str(compile_ns),
            "TOTAL_DISPATCH_KERNEL_TIME": "20000",
            "TOTAL_COPY_IN_SIZE_BYTES": "4096",
            "compute.mxm": {"BACKEND": "PTX", "METHOD": "demo.MatMul.matrixMultiplication",
                            "DEVICE_ID": device, "DEVICE": "Fake Device " + device,
                            "POWER_USAGE_mW": str(int(250_000 if scale < 1 else 40_000)),
                            "TASK_KERNEL_TIME": str(int(kernel_ns * scale))}}}, indent=4))
    with open(out, "a", encoding="utf-8") as fh:  # TornadoVM appends after every execution
        fh.write("\n\n".join(blocks) + "\n")
if "--printBytecodes" in args:
    for _ in range(2):  # two executions of the same task graphs
        print((DATA / "bytecodes.txt").read_text(encoding="utf-8"))
if "--printKernel" in args:
    kind = "double" if "--fp64" in joined else "float"
    tile = "  __local float tile[256];\n" if "--local-memory" in joined else ""  # a KernelContext kernel
    if "--matrix-units" in joined:  # e.g. Metal simdgroup matrices
        tile += "  simdgroup_multiply_accumulate(acc, ma, mb, acc);\n"
    print(f"#pragma OPENCL EXTENSION cl_khr_fp64 : enable\n__kernel void matrixMultiplication(__global {kind} *a) {{\n"
          f"{tile}  {kind} sum = 0;\n}}")
m = re.search(r"StartFlightRecording=filename=([^,]+)", jvm)
if m:
    Path(m.group(1)).write_bytes(b"FLR\0fake")
extra_ms = re.search(r"--extra-ms[= ](\d+)", joined)  # e.g. time spent copying data (agent API demo)
if extra_ms:
    time.sleep(int(extra_ms.group(1)) / 1000)
jitter_ms = re.search(r"--jitter-ms[= ](\d+)", joined)  # noisy timings (adaptive repetitions)
if jitter_ms:  # alternately none and all of it, per runner process: always noisy, never by chance steady
    import tempfile
    counter = Path(tempfile.gettempdir()) / f"fake-tornado-jitter-{os.getppid()}"
    try:
        launch = int(counter.read_text(encoding="utf-8") or 0)
    except (OSError, ValueError):
        launch = 0
    counter.write_text(str(launch + 1), encoding="utf-8")
    time.sleep((launch % 2) * int(jitter_ms.group(1)) / 1000)
size_match = re.search(r"--size[= ](\d+)", joined)
size = int(size_match.group(1)) if size_match else 0
# Gaps of 80+ ms between the cases the tests compare, so slow CI runners' start-up noise does not matter.
if "--sequential" in joined:  # plain Java: no overhead, grows quickly with the input size
    time.sleep(0.01 + size * 4e-4)
else:  # accelerator: fixed launch/transfer overhead, grows slowly
    time.sleep(0.3 * scale + size * 1e-5)
print("RESULT ok device", device, "args", " ".join(args))
