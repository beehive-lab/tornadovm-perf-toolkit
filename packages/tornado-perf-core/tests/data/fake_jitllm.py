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


def run(graph, time_ns):
    executions.append({graph: {"TOTAL_TASK_GRAPH_TIME": str(time_ns), "TOTAL_KERNEL_TIME": str(time_ns // 2),
                               "COPY_IN_TIME": "1000", "COPY_OUT_TIME": "500", "TOTAL_DISPATCH_KERNEL_TIME": "200",
                               f"{graph}.t0": {"BACKEND": "METAL", "METHOD": f"demo.{graph}", "DEVICE_ID": "0:0",
                                               "DEVICE": "Apple M4 Pro", "TASK_KERNEL_TIME": str(time_ns // 2)}}})
    if "--print-bytecodes" in args:
        print(f"\x1b[1mInterpreter instance running bytecodes for:\x1b[0m METAL -- Apple M4 Pro Running in thread: main\n"
              f"\x1b[32mbc:\x1b[0m  ALLOC uk.ac.manchester.tornado.api.types.arrays.FloatArray@1a2b on METAL -- Apple M4 Pro , size=1024, batchSize=0\n"
              f"\x1b[32mbc:\x1b[0m  LAUNCH  task {graph}.t0 - run on METAL -- Apple M4 Pro, numThreadBatch=0, offset=0 [event list=0]\n"
              f"\x1b[32mbc:\x1b[0m  END\n", flush=True)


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
