# SPDX-License-Identifier: Apache-2.0
"""Sweeps: run the same application over a list of parameter values (and devices).

* **Input-size sweep** — app arguments contain ``{size}``; each size runs on every selected device
  and the result shows the *crossover point*: the first size from which an accelerator beats
  plain Java, and from which the GPU beats the multi-core CPU.
* **Parameter sweep** — any other placeholder in the app arguments (for example ``{wg}`` for a
  work-group size the application passes to ``WorkerGrid``), a JVM option template
  (``-Dmy.option={value}``), or a run setting (``warmup_runs``, ``repetitions``). The result shows
  the best value per device.
"""
from __future__ import annotations

import re
from dataclasses import asdict, dataclass, field

from .models import Target
from .sessions import RunConfig, Session

WHERE = ("arg", "jvm", "setting")
SETTINGS = ("warmup_runs", "repetitions")


@dataclass
class SweepSpec:
    parameter: str  # placeholder name for "arg", display name otherwise; "size" for input-size sweeps
    values: list[str]
    where: str = "arg"  # arg | jvm | setting
    template: str = ""  # where=jvm: JVM option with {value}; where=setting: the RunConfig field

    def __post_init__(self):
        self.values = [str(v).strip() for v in self.values if str(v).strip()]
        if self.where not in WHERE:
            raise ValueError(f"where must be one of {WHERE}")
        if not self.values:
            raise ValueError("A sweep needs at least one value.")
        if self.where == "jvm" and "{value}" not in self.template:
            raise ValueError("The JVM option template must contain {value}, e.g. -Dmy.option={value}")
        if self.where == "setting" and self.template not in SETTINGS:
            raise ValueError(f"Sweepable settings: {', '.join(SETTINGS)}")

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict) -> "SweepSpec":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})

    def apply(self, config: RunConfig, value: str, target: Target) -> RunConfig:
        cfg = RunConfig.from_dict(asdict(config))
        cfg.sweep_value = value
        if self.where == "arg":
            token = "{" + self.parameter + "}"
            if not any(token in a for a in [*cfg.app_args, *cfg.baseline_args, *cfg.jvm_options]):
                raise ValueError(f"Add {token} to the application arguments, e.g. `{token} 20`.")
            cfg.app_args = [a.replace(token, value) for a in cfg.app_args]
            cfg.baseline_args = [a.replace(token, value) for a in cfg.baseline_args]
            cfg.jvm_options = [a.replace(token, value) for a in cfg.jvm_options]
        elif self.where == "jvm":
            if target.backend != "java":  # TornadoVM options mean nothing to the plain-Java baseline
                cfg.jvm_options = [*cfg.jvm_options, self.template.replace("{value}", value)]
        else:
            setattr(cfg, self.template, max(0, int(value)))
        return cfg


def _sort_key(value: str):
    try:
        return (0, float(value), value)
    except ValueError:
        return (1, 0.0, value)


def sweep_result(parent: Session, children: list[Session]) -> dict:
    spec = SweepSpec.from_dict(parent.config.get("sweep", {"parameter": "?", "values": ["?"]}))
    values = sorted(dict.fromkeys(c.config.get("sweep_value", "") for c in children), key=_sort_key)
    targets: dict[str, dict] = {}
    cells: dict[tuple[str, str], Session] = {}
    for c in children:
        key = c.target.get("key", "")
        targets.setdefault(key, c.target)
        cells[(c.config.get("sweep_value", ""), key)] = c
    rows = []
    for v in values:
        row = {"value": v, "times": {}, "cv": {}, "status": {}}
        for key in targets:
            s = cells.get((v, key))
            row["times"][key] = s.wall_time_s if s and s.status == "completed" else None
            row["cv"][key] = s.wall_time_cv if s else None
            row["status"][key] = s.status if s else "missing"
        rows.append(row)

    def kind(key):  # java | cpu | gpu | other
        t = targets[key]
        return "java" if t.get("backend") == "java" else t.get("device_type", "other")

    java = [k for k in targets if kind(k) == "java"]
    accel = [k for k in targets if kind(k) != "java"]
    gpus = [k for k in targets if kind(k) == "gpu"]
    cpus = [k for k in targets if kind(k) == "cpu"]

    def best(row, keys):
        timed = [(row["times"][k], k) for k in keys if row["times"].get(k)]
        return min(timed) if timed else (None, None)

    crossover = {}
    for row in rows:
        b_time, b_key = best(row, accel)
        j_time, _ = best(row, java)
        row["best"] = b_key
        row["speedup_vs_java"] = (j_time / b_time) if j_time and b_time else None
        if j_time and b_time and b_time < j_time and "accelerator_beats_java" not in crossover:
            crossover["accelerator_beats_java"] = {"value": row["value"], "target": targets[b_key].get("label")}
        g_time, g_key = best(row, gpus)
        c_time, _ = best(row, cpus)
        if g_time and c_time and g_time < c_time and "gpu_beats_cpu" not in crossover:
            crossover["gpu_beats_cpu"] = {"value": row["value"], "target": targets[g_key].get("label")}

    best_value = {}
    for key in targets:
        timed = [(r["times"][key], r["value"]) for r in rows if r["times"].get(key)]
        if timed:
            best_value[key] = min(timed)[1]

    summary = []
    if spec.parameter == "size" or spec.where == "arg" and spec.parameter.lower() in ("size", "n", "length"):
        if "accelerator_beats_java" in crossover:
            c = crossover["accelerator_beats_java"]
            summary.append(f"From {spec.parameter} = {c['value']}, {c['target']} is faster than plain Java.")
        elif java and accel:
            summary.append("No accelerator beats plain Java at any of these sizes; try larger inputs.")
        if "gpu_beats_cpu" in crossover:
            c = crossover["gpu_beats_cpu"]
            summary.append(f"From {spec.parameter} = {c['value']}, the GPU ({c['target']}) beats the multi-core CPU.")
        elif gpus and cpus:
            summary.append("The multi-core CPU is faster than the GPU at every size tried.")
    else:
        for key, v in best_value.items():
            summary.append(f"{targets[key].get('label')}: best {spec.parameter} = {v}.")
    return {"spec": spec.to_dict(), "values": values,
            "targets": [{"key": k, "label": t.get("label", k), "kind": kind(k)} for k, t in targets.items()],
            "rows": rows, "crossover": crossover, "best_value": best_value, "summary": summary}


def parse_values(text: str) -> list[str]:
    """``"128, 256 512"`` or ``"128..2048x2"`` (geometric range) -> list of values."""
    text = text.strip()
    m = re.fullmatch(r"(\d+)\s*\.\.\s*(\d+)\s*x\s*(\d+)", text)
    if m:
        start, stop, factor = (int(g) for g in m.groups())
        if factor < 2 or start < 1:
            raise ValueError("Use a factor of 2 or more and a positive start, e.g. 128..4096x2")
        out, v = [], start
        while v <= stop and len(out) < 50:
            out.append(str(v))
            v *= factor
        return out
    return [v for v in re.split(r"[,\s]+", text) if v]
