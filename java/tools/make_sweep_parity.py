# SPDX-License-Identifier: Apache-2.0
"""Write the sweep parity fixtures: sweep sessions written with the Python edition's store (times
chosen to exercise the crossover rules, ties, failed and missing cells, repetitions), the Python
sweep_result for each, and parse_values / SweepSpec.apply answers. SweepsParityTest reads them.

    .venv/bin/python java/tools/make_sweep_parity.py
"""
import json
import shutil
from dataclasses import asdict
from pathlib import Path

from tornado_perf_core.models import Target
from tornado_perf_core.sessions import COMPLETED, FAILED, RunConfig, SessionStore
from tornado_perf_core.sweeps import SweepSpec, parse_values, sweep_result

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "java/core/src/test/resources/parity/sweeps"

JAVA = Target(backend="java", vendor="other", device_type="jvm", name="JVM (no acceleration)")
GPU = Target(backend="ptx", vendor="nvidia", device_type="gpu", name="NVIDIA GeForce RTX 3070", device_id="2:0")
GPU2 = Target(backend="opencl", vendor="nvidia", device_type="gpu", name="NVIDIA GeForce RTX 3070", device_id="1:1")
CPU = Target(backend="opencl", vendor="intel", device_type="cpu", name="Intel Core i9", device_id="1:0")


def sweep(store, name, spec, cells):
    """cells: (value, target, status, wall times) -> a sweep parent with one child per cell."""
    parent = store.create(name, kind="sweep", status=COMPLETED,
                          config={**asdict(RunConfig(name=name, app_args=["{size}"])), "sweep": spec.to_dict()})
    for value, target, status, times in cells:
        cfg = asdict(RunConfig(name=name, sweep_value=value))
        passes = [{"index": 1, "exit_code": 0 if status == COMPLETED else 1, "wall_time_s": times[0] if times else None,
                   "wall_times": times, "dir": "pass-1"}]
        child = store.create(f"{name} {value}", status=status, config=cfg, target=target.to_dict(), passes=passes,
                             parent=parent.id)
        parent.children.append(child.id)
    store.save(parent)
    return parent


def main() -> None:
    if OUT.exists():
        shutil.rmtree(OUT)
    store = SessionStore(OUT / "sessions")
    size = SweepSpec(parameter="size", values=["128", "256", "1024", "4096"])
    parents = [
        # the GPU wins from 1024, the CPU from 256; java slower from 256
        sweep(store, "crossover", size, [
            ("128", JAVA, COMPLETED, [0.10]), ("128", CPU, COMPLETED, [0.30]), ("128", GPU, COMPLETED, [0.50]),
            ("256", JAVA, COMPLETED, [0.40]), ("256", CPU, COMPLETED, [0.35]), ("256", GPU, COMPLETED, [0.50, 0.52, 0.49]),
            ("1024", JAVA, COMPLETED, [3.0]), ("1024", CPU, COMPLETED, [0.9]), ("1024", GPU, COMPLETED, [0.6, 0.7]),
            ("4096", JAVA, FAILED, [0.0]), ("4096", CPU, COMPLETED, [4.0]), ("4096", GPU, COMPLETED, [1.0]),
        ]),
        # nothing beats java; the CPU always beats the GPU; a missing cell
        sweep(store, "no crossover", size, [
            ("1024", JAVA, COMPLETED, [0.1]), ("1024", CPU, COMPLETED, [0.2]), ("1024", GPU, COMPLETED, [0.3]),
            ("128", JAVA, COMPLETED, [0.05]), ("128", GPU, COMPLETED, [0.4]),
        ]),
        # a work-group parameter, ties between devices and values, non-numeric values
        sweep(store, "work-group", SweepSpec(parameter="wg", values=["32", "64", "128", "auto"]), [
            ("64", GPU, COMPLETED, [0.5]), ("32", GPU, COMPLETED, [0.5]), ("128", GPU, COMPLETED, [0.7]),
            ("auto", GPU, COMPLETED, [0.45]), ("64", GPU2, COMPLETED, [0.5]), ("32", GPU2, COMPLETED, [0.6]),
            ("auto", GPU2, FAILED, []),
        ]),
        sweep(store, "jvm option", SweepSpec(parameter="unroll", values=["1", "2.5", "1e1"], where="jvm",
                                             template="-Dunroll={value}"), [
            ("1e1", GPU, COMPLETED, [0.2]), ("2.5", GPU, COMPLETED, [0.3]), ("1", GPU, COMPLETED, [0.25]),
        ]),
        sweep(store, "empty", size, []),
    ]
    expected = {"results": {p.id: sweep_result(p, [store.get(c) for c in p.children]) for p in parents}}
    expected["parse_values"] = {t: parse_values(t) for t in ["128, 256 512", "128..2048x2", "1..100x3", " 7 ", "a,b,,c",
                                                             "1..1000000000x2"]}
    base = RunConfig(app_args=["--size", "{size}", "{wg}"], baseline_args=["{size}"], jvm_options=["-Dn={size}"])
    applied = []
    for spec, value, target in [(SweepSpec("size", ["10"]), "10", GPU), (SweepSpec("wg", ["64"]), "64", JAVA),
                                (SweepSpec("u", ["4"], where="jvm", template="-Du={value}"), "4", GPU),
                                (SweepSpec("u", ["4"], where="jvm", template="-Du={value}"), "4", JAVA),
                                (SweepSpec("warm", ["3"], where="setting", template="warmup_runs"), "3", GPU),
                                (SweepSpec("reps", ["-2"], where="setting", template="repetitions"), "-2", GPU)]:
        cfg = spec.apply(base, value, target)
        applied.append({"spec": spec.to_dict(), "value": value, "target": target.backend,
                        "app_args": cfg.app_args, "baseline_args": cfg.baseline_args, "jvm_options": cfg.jvm_options,
                        "warmup_runs": cfg.warmup_runs, "repetitions": cfg.repetitions, "sweep_value": cfg.sweep_value})
    expected["apply"] = applied
    (OUT / "expected.json").write_text(json.dumps(expected, indent=1, sort_keys=True), encoding="utf-8")
    print(f"{len(parents)} sweeps -> {OUT}")


if __name__ == "__main__":
    main()
