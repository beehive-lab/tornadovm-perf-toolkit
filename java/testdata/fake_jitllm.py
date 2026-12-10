#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for jitLLM's launcher (tests of the app recipe).

    jitllm run -m MODEL --gpu --prompt TEXT --max-new-tokens N [--seed S]
               [--profiler --profiler-dump-file FILE] [--print-bytecodes]

Like the real launcher it ignores tornado.* settings in JAVA_TOOL_OPTIONS (it puts its own on the
java command line) but honours -Djitllm.metrics.* there. Prefill: one batched pass over the prompt;
decode: activationUpdate, layer_0, layer_1, logits per generated token.
"""
import json
import os
import re
import sys
from pathlib import Path

args = sys.argv[1:]
opts = os.environ.get("JAVA_TOOL_OPTIONS", "")
if opts:
    print(f"Picked up JAVA_TOOL_OPTIONS: {opts}", file=sys.stderr, flush=True)
assert os.environ.get("JITLLM_ROOT"), "JITLLM_ROOT is not set"
assert args[0] == "run" and Path(args[args.index("-m") + 1]).is_file(), "needs: run -m MODEL"
tokens = int(args[args.index("--max-new-tokens") + 1])
prompt = args[args.index("--prompt") + 1]
executions = []
on_device: set[str] = set()


def run(graph, time_ns):
    executions.append({graph: {"TOTAL_TASK_GRAPH_TIME": str(time_ns), "TOTAL_KERNEL_TIME": str(time_ns // 2),
                               "COPY_IN_TIME": "1000", "COPY_OUT_TIME": "500", "TOTAL_DISPATCH_KERNEL_TIME": "200",
                               f"{graph}.t0": {"BACKEND": "METAL", "METHOD": f"demo.{graph}", "DEVICE_ID": "0:0",
                                               "DEVICE": "Apple M4 Pro", "TASK_KERNEL_TIME": str(time_ns // 2)}}})
    if "--print-bytecodes" in args:
        dev = "METAL -- Apple M4 Pro"
        fa = "uk.ac.manchester.tornado.api.types.arrays.FloatArray"
        bc = lambda text: f"\x1b[32mbc:\x1b[0m  {text}\n"  # noqa: E731 - coloured like TornadoVM 8.2
        weights = {"activationUpdate": "a001", "layer_0": "b001", "layer_1": "b002", "logits": "c001"}.get(graph, "d001")
        # weights: allocated and copied once, then reused on the device (as TornadoVM does)
        ops = ([f"ALLOC {fa}@{weights} on  {dev} , size={64 << 20}, batchSize=0",
                f"TRANSFER_HOST_TO_DEVICE_ONCE  [Object Hash Code=0x{weights}] {fa}@{weights} on  {dev} , "
                f"size={64 << 20}, batchSize=0, offset=0 [event list=-1]"] if weights not in on_device
               else [f"ON_DEVICE_BUFFER [0x{weights}] {fa}@{weights} on  {dev} "])
        on_device.add(weights)
        ops += [
            f"ALLOC {fa}@e001 on  {dev} , size=16384, batchSize=0",
            f"TRANSFER_HOST_TO_DEVICE_ALWAYS  [0xe001] {fa}@e001 on  {dev} , size=16384, batchSize=0, offset=0 [event list=-1]",
            f"LAUNCH  task {graph}.t0 - run on {dev}, numThreadBatch=0, offset=0 [event list=0]"]
        if graph == "logits":
            ops += [f"ALLOC {fa}@f001 on  {dev} , size=512000, batchSize=0",
                    f"TRANSFER_DEVICE_TO_HOST_ALWAYS  [0xf001] {fa}@f001 on  {dev} , size=512000, batchSize=0, offset=0 [event list=1]"]
        ops += [f"DEALLOC [0xe001] {fa}@e001 [Status:  Persisted ] on  {dev} ", "BARRIER  event-list 2", "END"]
        print(f"\x1b[1mInterpreter instance running bytecodes for:\x1b[0m {dev} Running in thread: main\n"
              + "".join(bc(o) for o in ops), flush=True)


for layer in range(2):
    run(f"batchPrefillLayer_{layer}", 5_000_000)
for token in range(tokens):
    for graph in ("activationUpdate", "layer_0", "layer_1", "logits"):
        run(graph, (40_000_000 if token == 0 else 1_000_000))
print(" ".join(["word"] * tokens), flush=True)

if "--profiler" in args:
    Path(args[args.index("--profiler-dump-file") + 1]).write_text(
        "\n".join(json.dumps(e, indent=2) for e in executions) + "\n", encoding="utf-8")
metrics_file = re.search(r"-Djitllm\.metrics\.file=(\S+)", opts)
if "-Djitllm.metrics.output=file" in opts and metrics_file:
    # a comma-decimal locale, as String.format("%.4f") writes on e.g. el_GR
    Path(metrics_file.group(1)).write_text(
        '{\n  "total_duration": 2000000000,\n  "load_duration": 900000000,\n  "prompt_eval_count": %d,\n'
        '  "prompt_eval_duration": 100000000,\n  "eval_count": %d,\n  "eval_duration": 1000000000,\n'
        '  "total_count": %d,\n  "prompt_eval_rate": 120,5000,\n  "eval_rate": %d,0000,\n  "total_rate": 40,1000,\n'
        '  "has_prefill_phase": true,\n  "tornadovm": {\n    "plan_creation_duration": 300000000,\n'
        '    "jit_duration": 250000000,\n    "read_only_weights_copy_in_duration": 150000000\n  }\n}\n'
        % (len(prompt.split()), tokens, len(prompt.split()) + tokens, tokens), encoding="utf-8")
