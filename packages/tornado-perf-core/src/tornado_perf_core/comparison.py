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
        "wall_time_cv": session.wall_time_cv,
        "repetitions": len(session.wall_times),
        "task_graph_time_ns": tg,
        **{f"{c}_ns": totals.get(c, 0.0) for c in COMPONENTS},
        "other_time_ns": max(tg - known, 0.0),
        "first_to_warm": (first / warm) if warm > 0 else None,
        "gc_time_ms": jfr.get("gc_time_ms"),
        "power_mw": totals.get("power_mw"),
        "energy_j": totals.get("energy_j"),
        "jit_time_ms": jfr.get("jit_time_ms"),
    }


def compare(sessions: list[Session]) -> dict:
    rows = [_row(s) for s in sessions]
    baseline = next((r for r in rows if r["backend"] == "java" and r["wall_time_s"]), None)
    for r in rows:
        r["speedup"] = (baseline["wall_time_s"] / r["wall_time_s"]) if baseline and r["wall_time_s"] else None
    return {"rows": rows, "baseline": baseline["session"] if baseline else None, "hints": hints(rows)}


ENERGY_BASIS = "TornadoVM's power reading x device time (kernels, transfers, dispatch; one-time compilation excluded)"


def _energy_hint(rows: list[dict]) -> list[dict]:
    rated = [r for r in rows if r.get("energy_j")]
    unrated = [r["label"] for r in rows if r["status"] == "completed" and not r.get("energy_j")]
    if not rated:
        return []
    why = (f" No power reading for {', '.join(unrated)}: TornadoVM reports power only for NVIDIA GPUs (NVML) and "
           "Intel GPUs (Level Zero), not for plain Java or CPUs, so their energy cannot be compared." if unrated else "")
    if len(rated) == 1:
        r = rated[0]
        return [{"level": "info", "target": r["label"],
                 "text": f"Energy: {r['energy_j']:.3f} J at {r['power_mw'] / 1000:.1f} W (estimate: {ENERGY_BASIS})."
                         + why}]
    best = min(rated, key=lambda r: r["energy_j"])
    others = ", ".join(f"{r['label']} {r['energy_j']:.3f} J" for r in rated if r is not best)
    return [{"level": "info", "target": best["label"],
             "text": f"Most energy-efficient: {best['label']} ({best['energy_j']:.3f} J; {others}; estimate: "
                     f"{ENERGY_BASIS})." + why}]


def drop_covered(hints: list[dict], advice: dict | None) -> list[dict]:
    """Hints that repeat a finding shown next to them (e.g. the first-run cost) are left out."""
    if not advice:
        return hints
    found = {f["id"] for run in advice.get("runs", []) for f in run.get("findings", [])}
    return [h for h in hints if h.get("finding") not in found]


def _share(row: dict, *components: str) -> float:
    total = row["task_graph_time_ns"] or 0.0
    return sum(row.get(f"{c}_ns", 0.0) for c in components) / total if total > 0 else 0.0


def hints(rows: list[dict]) -> list[dict]:
    """Rule-based observations. Each hint: {level: info|warn, target, text, action?}."""
    out: list[dict] = _energy_hint(rows)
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
            out.append({"level": "info", "target": r["label"], "finding": "first-run-cost",
                        "text": f"The first execution is {ftw:.0f}x slower "
                        "than warm executions (JIT compilation and first transfers). Compare steady-state numbers "
                        "or warm up before measuring."})
        gc = r.get("gc_time_ms")
        if gc and r["wall_time_s"] and gc / 1000 > 0.1 * r["wall_time_s"]:
            out.append({"level": "warn", "target": r["label"], "text": f"GC takes {gc / 1000:.2f} s: reduce host "
                        "allocation (reuse TornadoVM arrays, avoid boxing)."})
    return out


DIFF_METRICS = (
    ("wall_time_s", "Wall time (median)", "s"),
    ("task_graph_time_ns", "TornadoVM task-graph time", "ns"),
    ("kernel_time_ns", "Kernel time", "ns"),
    ("copy_in_time_ns", "Copy-in time", "ns"),
    ("copy_out_time_ns", "Copy-out time", "ns"),
    ("dispatch_time_ns", "Dispatch time", "ns"),
    ("compile_time_ns", "Compilation time", "ns"),
    ("gc_time_ms", "GC time", "ms"),
)


def diff(before: Session, after: Session) -> dict:
    """Before/after comparison of two runs (lower is better for every metric)."""
    b, a = _row(before), _row(after)
    rows = []
    for key, label, unit in DIFF_METRICS:
        old, new = b.get(key), a.get(key)
        if old in (None, 0) and new in (None, 0):
            continue
        change = ((new - old) / old) if old and new is not None else None
        rows.append({"metric": label, "unit": unit, "before": old, "after": new, "change": change,
                     "verdict": None if change is None or abs(change) < 0.03 else
                     ("better" if change < 0 else "worse")})
    tasks_b = {k["name"]: k["time_ns"] for k in before.summaries.get("tornado-profiler", {}).get("kernels", [])}
    tasks_a = {k["name"]: k["time_ns"] for k in after.summaries.get("tornado-profiler", {}).get("kernels", [])}
    tasks = [{"task": t, "before": tasks_b.get(t), "after": tasks_a.get(t),
              "change": ((tasks_a[t] - tasks_b[t]) / tasks_b[t]) if tasks_b.get(t) and t in tasks_a else None}
             for t in dict.fromkeys([*tasks_b, *tasks_a])]
    wall = next((r for r in rows if r["metric"].startswith("Wall")), None)
    noise = max(before.wall_time_cv or 0, after.wall_time_cv or 0)
    from .agent.stats import compare_times  # standard library only; imported here to avoid a cycle
    test = compare_times(before.wall_times, after.wall_times)
    summary = "Not enough data to compare."
    if wall and wall["change"] is not None:
        pct = abs(wall["change"]) * 100
        direction = "improved" if wall["change"] < 0 else "regressed"
        if test["significant"] is not None:  # 2 or more launches on each side: Welch's t-test
            p = test["p_value"]
            pv = "p < 0.001" if p < 0.001 else f"p = {p:.3f}"
            lo, hi = test["ci95"]
            if test["significant"]:
                summary = (f"Wall time {direction} by {pct:.1f}%, a real change ({pv}; after/before "
                           f"{test['ratio']:.3f}, 95% interval {lo:.3f} to {hi:.3f}).")
            elif p < 0.05:
                summary = f"Wall time changed by {pct:.1f}%: real ({pv}) but under 3%."
            else:
                summary = (f"Wall time changed by {pct:.1f}%, not distinguishable from noise ({pv}; 95% interval "
                           f"of after/before {lo:.3f} to {hi:.3f}); repeat with more repetitions.")
        elif noise and pct / 100 < 2 * noise:
            summary = (f"Wall time changed by {pct:.1f}%, within measurement noise "
                       f"(variation {noise:.0%}); repeat with more repetitions.")
        else:
            summary = f"Wall time {direction} by {pct:.1f}%."
    result = {"before": before.id, "after": after.id, "rows": rows, "tasks": tasks, "summary": summary, "test": test}
    # a failed or cancelled side: say so, rather than explain differences that are not measurements
    unfinished = {side: {"status": s.status, "message": s.message or ""} for side, s in (("before", before), ("after", after))
                  if s.status in ("failed", "cancelled")}
    if unfinished:
        for side in unfinished.values():  # the cause, not the program's output
            side["message"] = side["message"].split(" Last output:")[0].strip()
        result.update(unfinished=unfinished, rows=[], tasks=[])
        result["summary"] = " ".join(f"The {side} session {s.id} {s.status}"
                                     + (f": {unfinished[side]['message']}" if unfinished[side]["message"] else ".")
                                     for side, s in (("before", before), ("after", after)) if side in unfinished) \
            + " Nothing to compare: run it again."
        return result
    # Different tools: each profiler adds its own overhead (Nsight's tracing, the bytecode log, JFR), so
    # a change can come from the tools rather than the program.
    tools_before, tools_after = sorted(before.tools or []), sorted(after.tools or [])
    if tools_before != tools_after:
        result["tools"] = {"before": tools_before, "after": tools_after}
        summary = (f"{summary} The runs used different tools (before: {', '.join(tools_before) or 'none'}; after: "
                   f"{', '.join(tools_after) or 'none'}): profilers add their own overhead, so compare runs made with "
                   "the same goal.")
        result["summary"] = summary
    # Different tool options (--tool-option): they change what a profiler records and its overhead
    # (Nsight's osrt trace took a run from 17 s to 34 s), so a change can come from them
    def options(s: Session) -> list[str]:
        opts = (s.config or {}).get("tool_options") or {}
        return [f"{tool}.{key}={value}" for tool in sorted(opts) for key, value in sorted((opts[tool] or {}).items())]

    options_before, options_after = options(before), options(after)
    if options_before != options_after:
        result["tool_options"] = {"before": options_before, "after": options_after}
        summary = (f"{summary} The runs used different tool options (before: {', '.join(options_before) or 'none'}; "
                   f"after: {', '.join(options_after) or 'none'}): they change what the profilers record and their "
                   "overhead, so compare runs made with the same options.")
        result["summary"] = summary
    # NVIDIA GPUs (env.gpu_state): kernel times follow the GPU's power and thermal state, so diff says so
    # when the two runs worked in different states. A laptop GPU at its power limit in both is the same state.
    from .env.gpu_state import condition, describe, states_differ
    cond_b, cond_a = condition(before.environment), condition(after.environment)
    if cond_b and cond_a and states_differ(cond_b, cond_a):
        held = {side: c["held"] for side, c in (("before", cond_b), ("after", cond_a)) if c["held"]}
        if held:
            result["gpu_throttled_s"] = held
        result["gpu_state"] = {"before": cond_b, "after": cond_a}
        summary = (f"{summary} The GPU worked in a different state in the two runs (before: {describe(cond_b)}; "
                   f"after: {describe(cond_a)}): its clock follows its power and temperature limits, so compare "
                   "runs made in the same state (on mains power, cool).")
        result["summary"] = summary
    # per-device locks (TORNADO_PERF_LOCK_SCOPE=device): measurements on other devices overlapped a side
    concurrent = {side: s.environment.get("concurrent") for side, s in (("before", before), ("after", after))
                  if (s.environment or {}).get("concurrent")}
    if concurrent:
        result["concurrent"] = concurrent
        sides = "; ".join(f"{side}: {', '.join(sorted({o.get('device', '?') for o in runs}))}"
                          for side, runs in concurrent.items())
        result["summary"] = (summary + f" Measured while other devices were measuring ({sides}): they share the "
                             "CPU, memory and PCIe, so the numbers may be disturbed.")
    return result
