# SPDX-License-Identifier: Apache-2.0
"""Device comparison (same application on several targets) and actionable hints."""
from __future__ import annotations

import math

from .sessions import Session

COMPONENTS = ("kernel_time", "copy_in_time", "copy_out_time", "dispatch_time", "compile_time")
DEVICE_TOOLS = {"nvidia": "nsight-systems", "intel": "vtune", "amd": "rgp"}


def _row(session: Session) -> dict:
    target = session.target or {}
    pulse = session.summaries.get("tornado-profiler", {})
    totals = pulse.get("metrics", {})
    jfr = session.summaries.get("jfr", {}).get("metrics", {})
    fw = pulse.get("first_vs_warm", [])
    first = sum(r.get("first", 0) for r in fw)
    warm = sum(r.get("warm_mean", 0) for r in fw if r.get("executions", 0) > 1)
    tg = totals.get("task_graph_time", 0.0)
    known = sum(totals.get(c, 0.0) for c in COMPONENTS)
    return {
        "session": session.id,
        "label": target.get("label", session.name),
        "backend": target.get("backend", ""),
        "vendor": target.get("vendor", ""),
        "device_type": target.get("device_type", ""),
        "status": session.status,
        "wall_time_s": session.wall_time_s,
        "task_graph_time_ns": tg,
        **{f"{c}_ns": totals.get(c, 0.0) for c in COMPONENTS},
        "other_time_ns": max(tg - known, 0.0),
        "first_to_warm": (first / warm) if warm > 0 else None,
        "gc_time_ms": jfr.get("gc_time_ms"),
        "jit_time_ms": jfr.get("jit_time_ms"),
    }


def compare(sessions: list[Session]) -> dict:
    rows = [_row(s) for s in sessions]
    baseline = next((r for r in rows if r["backend"] == "java" and r["wall_time_s"]), None)
    for r in rows:
        r["speedup"] = (baseline["wall_time_s"] / r["wall_time_s"]) if baseline and r["wall_time_s"] else None
    return {"rows": rows, "baseline": baseline["session"] if baseline else None, "hints": hints(rows)}


def _share(row: dict, *components: str) -> float:
    total = row["task_graph_time_ns"] or 0.0
    return sum(row.get(f"{c}_ns", 0.0) for c in components) / total if total > 0 else 0.0


def hints(rows: list[dict]) -> list[dict]:
    """Rule-based observations. Each hint: {level: info|warn, target, text, action?}."""
    out: list[dict] = []
    timed = [r for r in rows if r["wall_time_s"]]
    accel = [r for r in timed if r["backend"] != "java"]
    baseline = next((r for r in timed if r["backend"] == "java"), None)
    if accel:
        best = min(accel, key=lambda r: r["wall_time_s"])
        out.append({"level": "info", "target": best["label"],
                    "text": f"Fastest target: {best['label']} ({best['wall_time_s']:.2f} s)."})
        gpus = [r for r in accel if r["device_type"] == "gpu"]
        cpus = [r for r in accel if r["device_type"] == "cpu"]
        if gpus and cpus and min(cpus, key=lambda r: r["wall_time_s"])["wall_time_s"] < \
                min(gpus, key=lambda r: r["wall_time_s"])["wall_time_s"]:
            out.append({"level": "warn", "target": "", "text": "The multi-core CPU beats every GPU at this input "
                        "size: transfers and launch overheads outweigh GPU throughput. Try larger inputs or keep "
                        "data on the device across iterations."})
        if baseline and all(r["wall_time_s"] >= baseline["wall_time_s"] for r in accel):
            out.append({"level": "warn", "target": "", "text": "Plain Java is faster than every accelerated run. "
                        "Check the first-vs-warm ratio: short runs are dominated by JIT compilation of kernels."})
    for r in rows:
        if not r["task_graph_time_ns"]:
            continue
        transfer = _share(r, "copy_in_time", "copy_out_time")
        kernel = _share(r, "kernel_time")
        dispatch = _share(r, "dispatch_time")
        if transfer > 0.4:
            out.append({"level": "warn", "target": r["label"], "text": f"Data transfers take {transfer:.0%} of "
                        "TornadoVM time. Transfer read-only data once (DataTransferMode.FIRST_EXECUTION), keep "
                        "intermediate buffers on the device, or batch work into fewer task-graph executions."})
        if kernel > 0.6:
            tool = DEVICE_TOOLS.get(r["vendor"]) if r["device_type"] == "gpu" else (
                "vtune" if r["vendor"] == "intel" else "uprof")
            out.append({"level": "info", "target": r["label"], "text": f"Kernels take {kernel:.0%} of TornadoVM "
                        "time: optimize the kernels themselves.", "action": tool})
        if dispatch > 0.2:
            out.append({"level": "warn", "target": r["label"], "text": f"Kernel dispatch takes {dispatch:.0%}: many "
                        "small kernels. Merge tasks or increase the work per kernel."})
        ftw = r.get("first_to_warm")
        if ftw and not math.isnan(ftw) and ftw > 5:
            out.append({"level": "info", "target": r["label"], "text": f"The first execution is {ftw:.0f}x slower "
                        "than warm executions (JIT compilation and first transfers). Compare steady-state numbers "
                        "or warm up before measuring."})
        gc = r.get("gc_time_ms")
        if gc and r["wall_time_s"] and gc / 1000 > 0.1 * r["wall_time_s"]:
            out.append({"level": "warn", "target": r["label"], "text": f"GC takes {gc / 1000:.2f} s: reduce host "
                        "allocation (reuse TornadoVM arrays, avoid boxing)."})
    return out
