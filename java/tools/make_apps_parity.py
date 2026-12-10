# SPDX-License-Identifier: Apache-2.0
"""Write the My apps parity fixtures: TornadoVM profiles (the jitLLM stand-in's, and one with
numbered graphs, compile times and missing columns), jitLLM metrics files (decimal commas, text
before the JSON), and the Python edition's steps_analysis / jitllm_metrics answers for them.
AppsParityTest reads them.

    .venv/bin/python java/tools/make_apps_parity.py
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

from tornado_perf_core.appmetrics import jitllm_metrics, read_metrics_json, steps_analysis
from tornado_perf_core.apps import load_recipes
from tornadovm_pulse import ProfileData

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "java/core/src/test/resources/parity/apps"
FAKE = ROOT / "packages/tornado-perf-core/tests/data/fake_jitllm.py"


def jitllm_outputs(tokens: int) -> tuple[str, str]:
    """Run the jitLLM stand-in: its profile and its metrics file."""
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "m.gguf").write_bytes(b"x")
        env = {**os.environ, "JITLLM_ROOT": str(tmp),
               "JAVA_TOOL_OPTIONS": f"-Djitllm.metrics.output=file -Djitllm.metrics.file={tmp / 'metrics.json'}"}
        subprocess.run([sys.executable, str(FAKE), "run", "-m", str(tmp / "m.gguf"), "--gpu", "--prompt", "one two three",
                        "--max-new-tokens", str(tokens), "--profiler", "--profiler-dump-file", str(tmp / "profile.json")],
                       env=env, check=True, capture_output=True)
        return (tmp / "profile.json").read_text(encoding="utf-8"), (tmp / "metrics.json").read_text(encoding="utf-8")


def generic_profile() -> str:
    """Repeated graphs without a start rule, numbered names, compile columns on the first run only, a
    graph without copy times."""
    entries = []
    for it in range(4):
        for g, t in (("init", 7_000_000), ("layer_0", 2_000_000), ("layer_1", 2_500_000), ("layer_10", 3_000_000),
                     ("head", 900_000)):
            m = {"TOTAL_TASK_GRAPH_TIME": str(t * (5 if it == 0 else 1) + it), "TOTAL_KERNEL_TIME": str(t // 3),
                 "TOTAL_DISPATCH_KERNEL_TIME": "150"}
            if g != "head":
                m.update({"COPY_IN_TIME": str(1000 + it), "COPY_OUT_TIME": "333"})
            if it == 0:
                m.update({"TOTAL_GRAAL_COMPILE_TIME": "1200000", "TOTAL_DRIVER_COMPILE_TIME": "800000"})
            if g == "init" and it > 0:
                continue  # runs once
            m[f"{g}.t0"] = {"BACKEND": "PTX", "METHOD": f"demo.{g}", "DEVICE_ID": "0:0", "DEVICE": "GPU",
                            "TASK_KERNEL_TIME": str(t // 3)}
            entries.append({g: m})
    return "\n".join(json.dumps(e, indent=2) for e in entries) + "\n"


def main() -> None:
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True)
    recipe = load_recipes()["jitllm"]
    rules, default = recipe.steps, recipe.steps_default
    cases = {}
    for name, (profile, metrics) in {"jitllm-5": jitllm_outputs(5), "jitllm-1": jitllm_outputs(1)}.items():
        (OUT / f"{name}.profile.json").write_text(profile, encoding="utf-8")
        (OUT / f"{name}.metrics.json").write_text(metrics, encoding="utf-8")
        cases[name] = {"recipe": "jitllm",
                       "steps": steps_analysis(ProfileData.from_file(OUT / f"{name}.profile.json").records, rules, default),
                       "metrics": jitllm_metrics(read_metrics_json(metrics))}
    (OUT / "generic.profile.json").write_text(generic_profile(), encoding="utf-8")
    records = ProfileData.from_file(OUT / "generic.profile.json").records
    cases["generic"] = {"recipe": "", "steps": steps_analysis(records, [], {})}
    cases["generic-rules"] = {"recipe": "", "profile": "generic",
                              "rules": [{"contains": "^init$", "phase": "warm-up"}, {"contains": r"layer_\d$", "phase": "layers"}],
                              "default": {"phase": "tail", "unit": "pass", "start": "^layer_0$"}}
    cases["generic-rules"]["steps"] = steps_analysis(records, cases["generic-rules"]["rules"], cases["generic-rules"]["default"])
    log = "jitLLM 1.0\nloading model\n{\"old\": 1}\n" + '{\n  "eval_rate": 12,5,\n  "eval_count": 3,\n  "execution_path": "PTX"\n}\n'
    (OUT / "log.metrics.txt").write_text(log, encoding="utf-8")
    cases["log"] = {"metrics": jitllm_metrics(read_metrics_json(log))}
    (OUT / "expected.json").write_text(json.dumps(cases, indent=1, sort_keys=True), encoding="utf-8")
    print(f"wrote {len(cases)} cases to {OUT}")


if __name__ == "__main__":
    main()
