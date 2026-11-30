# SPDX-License-Identifier: Apache-2.0
"""Join TornadoVM tasks (Pulse), bytecode tasks (Viz), device kernels (vendor tools) and
Java host methods (JFR/async-profiler) into one per-task view."""
from __future__ import annotations

import re

from .sessions import Session

DEVICE_KERNEL_TOOLS = ("nsight-systems", "vtune", "rocprofv3")
HOST_TOOLS = ("jfr", "async-profiler", "vtune", "uprof", "perf")


def simple_name(method: str) -> str:
    """``pkg.Class.method`` / ``Class::method(args)`` -> ``method``."""
    method = re.sub(r"\(.*$", "", method or "")
    return re.split(r"[.:$]+", method)[-1] if method else ""


def _matches(kernel_name: str, method: str, task: str) -> bool:
    low = kernel_name.lower()
    candidates = [simple_name(method), task.rsplit(".", 1)[-1]]
    return any(c and len(c) > 2 and re.search(rf"(^|[^a-z0-9]){re.escape(c.lower())}([^a-z0-9]|$)", low)
               for c in candidates)


def correlate(session: Session) -> dict:
    pulse = session.summaries.get("tornado-profiler", {})
    viz_tasks = set(session.summaries.get("tornado-bytecodes", {}).get("tasks", []))
    device_kernels = []
    for tool in DEVICE_KERNEL_TOOLS:
        for k in session.summaries.get(tool, {}).get("kernels", []):
            device_kernels.append({**k, "tool": tool})
    host = []
    for tool in HOST_TOOLS:
        host += [{**m, "tool": tool} for m in session.summaries.get(tool, {}).get("hot_methods", [])]

    used = set()
    rows = []
    tasks = pulse.get("kernels", [])
    for task in tasks:
        matched = [i for i, k in enumerate(device_kernels) if _matches(k["name"], task.get("method", ""),
                                                                        task["name"])]
        used.update(matched)
        method = simple_name(task.get("method", ""))
        host_hits = [h for h in host if method and simple_name(h.get("method", "")) == method]
        rows.append({
            "task": task["name"],
            "method": task.get("method", ""),
            "device": task.get("device", ""),
            "tornado_kernel_ns": task.get("time_ns", 0.0),
            "in_bytecode_log": task["name"] in viz_tasks if viz_tasks else None,
            "device_kernels": [device_kernels[i] for i in matched],
            "device_kernel_ns": sum(device_kernels[i]["time_ns"] for i in matched) or None,
            "host_samples_share": sum(h.get("share", 0.0) for h in host_hits) or None,
        })
    unmatched = [k for i, k in enumerate(device_kernels) if i not in used]
    return {"rows": rows, "unmatched_device_kernels": unmatched, "host_hot_methods": host[:30],
            "has_device_data": bool(device_kernels), "has_tornado_data": bool(tasks)}
