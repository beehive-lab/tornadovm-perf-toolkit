# SPDX-License-Identifier: Apache-2.0
"""What happens inside an app run: its own metrics and its TornadoVM executions as steps.

TornadoVM's profiler writes one entry per task-graph execution, in order, without timestamps. A
*step* is one pass over the app's task graphs: it ends when a graph runs a second time, or where
the recipe says a pass starts (for an LLM, one forward pass, i.e. one token). The recipe names steps (prefill, decode, ...) by the
graphs they contain. Device times laid back to back give the run's sequence.
"""
from __future__ import annotations

import json
import re
import statistics
from pathlib import Path

TIME_COLUMNS = {"time_ns": "TOTAL_TASK_GRAPH_TIME", "kernel_ns": "TOTAL_KERNEL_TIME", "copy_in_ns": "COPY_IN_TIME",
                "copy_out_ns": "COPY_OUT_TIME", "dispatch_ns": "TOTAL_DISPATCH_KERNEL_TIME"}
COMPILE_COLUMNS = ("TOTAL_GRAAL_COMPILE_TIME", "TOTAL_DRIVER_COMPILE_TIME", "TOTAL_BYTE_CODE_GENERATION")
MAX_SEQUENCE = 4000  # steps sent to the UI


def read_metrics_json(text: str) -> dict:
    """The last JSON object in the file; numbers written with a decimal comma (some locales)
    are read as decimals."""
    text = text.strip()
    start = text.rfind("\n{")
    chunk = text[start + 1:] if start >= 0 else text
    try:
        return json.loads(chunk)
    except json.JSONDecodeError:
        return json.loads(re.sub(r":\s*(-?\d+),(\d+)", r": \1.\2", chunk))


def jitllm_metrics(data: dict) -> dict:
    """jitLLM's metrics (durations in ns, rates in tokens/s) in the toolkit's words."""
    tornado = data.get("tornadovm") or {}
    ms = lambda v: (v or 0) / 1e6  # noqa: E731
    rows = [
        {"metric": "Prefill", "value": data.get("prompt_eval_rate"), "unit": "tok/s",
         "detail": f"{data.get('prompt_eval_count', 0)} tokens in {ms(data.get('prompt_eval_duration')):.0f} ms"},
        {"metric": "Decode", "value": data.get("eval_rate"), "unit": "tok/s",
         "detail": f"{data.get('eval_count', 0)} tokens in {ms(data.get('eval_duration')):.0f} ms"},
        {"metric": "Total", "value": data.get("total_rate"), "unit": "tok/s",
         "detail": f"{data.get('total_count', 0)} tokens in {ms(data.get('total_duration')):.0f} ms"},
        {"metric": "Model load", "value": ms(data.get("load_duration")), "unit": "ms", "detail": ""},
    ]
    for key, label in (("plan_creation_duration", "TornadoVM plan creation"), ("jit_duration", "TornadoVM JIT"),
                       ("read_only_weights_copy_in_duration", "Weights copied to the device")):
        if key in tornado:
            rows.append({"metric": label, "value": ms(tornado[key]), "unit": "ms", "detail": ""})
    path = data.get("execution_path") or data.get("execution_combination")
    return {"rows": rows, "execution_path": path or "", "raw": data}


PARSERS = {"jitllm": jitllm_metrics}


def steps_analysis(records, rules: list[dict], default: dict | None = None) -> dict:
    """Group executions into steps and name them. ``records`` is TornadoPulse's execution table."""
    default = default or {}
    if records is None or records.empty:
        return {"steps": [], "phases": [], "graphs": [], "unit": default.get("unit", "step")}
    rows = records.to_dict("records")
    compiles = [c for c in COMPILE_COLUMNS if c in records.columns]
    steps: list[dict] = []
    current: list[dict] = []
    seen: set[str] = set()

    def close():
        if not current:
            return
        names = [r["Task Graph"] for r in current]
        phase = next((rule["phase"] for rule in rules
                      if any(re.search(rule["contains"], n) for n in names)), default.get("phase", "run"))
        step = {"index": len(steps), "phase": phase, "graphs": len(current), "first": names[0]}
        for key, col in TIME_COLUMNS.items():
            step[key] = float(sum((r.get(col) or 0) for r in current if r.get(col) == r.get(col)))
        step["compile_ns"] = float(sum((r.get(c) or 0) for r in current for c in compiles if r.get(c) == r.get(c)))
        steps.append(step)

    starts = re.compile(default["start"]) if default.get("start") else None
    for row in rows:
        name = row["Task Graph"]
        if name in seen or (starts is not None and current and starts.search(name)):
            close()
            current, seen = [], set()
        current.append(row)
        seen.add(name)
    close()

    start = 0.0
    for step in steps:
        step["start_ns"] = start
        start += step["time_ns"]

    phases = []
    for phase in dict.fromkeys(s["phase"] for s in steps):
        own = [s for s in steps if s["phase"] == phase]
        times = [s["time_ns"] for s in own]
        warm = times[1:] or times
        phases.append({"phase": phase, "steps": len(own), "total_ns": sum(times), "first_ns": times[0],
                       "median_ns": statistics.median(warm), "p90_ns": _percentile(warm, 0.9),
                       "kernel_ns": sum(s["kernel_ns"] for s in own),
                       "copy_ns": sum(s["copy_in_ns"] + s["copy_out_ns"] for s in own),
                       "dispatch_ns": sum(s["dispatch_ns"] for s in own),
                       "compile_ns": sum(s["compile_ns"] for s in own)})

    # task graphs, numbered ones folded together (layer_0 ... layer_31 -> layer_*)
    graphs: dict[str, dict] = {}
    for row in rows:
        family = re.sub(r"\d+", "*", row["Task Graph"])
        g = graphs.setdefault(family, {"graph": family, "executions": 0, "names": set(),
                                       **{k: 0.0 for k in TIME_COLUMNS}})
        g["executions"] += 1
        g["names"].add(row["Task Graph"])
        for key, col in TIME_COLUMNS.items():
            value = row.get(col)
            g[key] += float(value) if value == value and value is not None else 0.0
    total = sum(g["time_ns"] for g in graphs.values()) or 1.0
    graph_rows = []
    for g in sorted(graphs.values(), key=lambda x: -x["time_ns"]):
        g["instances"] = len(g.pop("names"))
        g["share"] = g["time_ns"] / total
        g["avg_ns"] = g["time_ns"] / g["executions"]
        graph_rows.append(g)
    return {"steps": steps[:MAX_SEQUENCE], "step_count": len(steps), "phases": phases, "graphs": graph_rows,
            "unit": default.get("unit", "step")}


def _percentile(values: list[float], q: float) -> float:
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(q * (len(ordered) - 1) + 0.5))] if ordered else 0.0


def app_summary(session_dir: Path, session) -> dict:
    """Summary of an app recording: its own metrics and its TornadoVM steps."""
    from .apps import load_recipes
    out: dict = {"app": session.config.get("app"), "depth": session.config.get("app_depth"),
                 "values": session.config.get("app_values") or {}}
    recipe = load_recipes(session_dir.parent).get(out["app"])
    if recipe:
        out["name"] = recipe.name
    metrics_art = next((a for a in session.artifacts if a["tool"] == "app" and a["kind"] == "metrics"), None)
    if metrics_art and recipe and recipe.metrics in PARSERS:
        try:
            out["metrics"] = PARSERS[recipe.metrics](read_metrics_json(
                (session_dir / metrics_art["path"]).read_text(encoding="utf-8", errors="replace")))
        except (ValueError, OSError) as exc:
            out["notes"] = [f"Could not read the app's metrics: {exc}"]
    profile_art = next((a for a in session.artifacts if a["kind"] == "profile"), None)
    if profile_art:
        from tornadovm_pulse import ProfileData
        profile = ProfileData.from_file(session_dir / profile_art["path"])
        out["steps"] = steps_analysis(profile.records, recipe.steps if recipe else [],
                                      recipe.steps_default if recipe else {})
    return out
