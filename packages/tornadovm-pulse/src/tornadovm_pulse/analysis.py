# SPDX-License-Identifier: Apache-2.0
"""UI-free analysis of TornadoVM profiler output.

Input is either the raw profiler dump (``--enableProfiler silent --dumpProfiler FILE``:
JSON objects separated by blank lines) or the CSV that TornadoVMPulse produces from it.
All times are kept in nanoseconds; convert for display with :func:`convert_time`.
"""
from __future__ import annotations

import io
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pandas as pd

from .profiler_log import CSV_COLUMNS, analyze_metrics, extract_metrics, parse_json_text, result_rows

TIME_FACTORS = {"ns": 1.0, "us": 1e-3, "ms": 1e-6, "sec": 1e-9}

# Metric names written by the TornadoVM profiler.
TOTAL_TASK_GRAPH_TIME = "TOTAL_TASK_GRAPH_TIME"
TOTAL_KERNEL_TIME = "TOTAL_KERNEL_TIME"
TOTAL_DISPATCH_KERNEL_TIME = "TOTAL_DISPATCH_KERNEL_TIME"
TOTAL_DISPATCH_DATA_TRANSFERS_TIME = "TOTAL_DISPATCH_DATA_TRANSFERS_TIME"
COPY_IN_TIME = "COPY_IN_TIME"
COPY_OUT_TIME = "COPY_OUT_TIME"
TOTAL_COPY_IN_SIZE_BYTES = "TOTAL_COPY_IN_SIZE_BYTES"
TASK_KERNEL_TIME = "TASK_KERNEL_TIME"
DISPATCH_KERNEL_TIME = "DISPATCH_KERNEL_TIME"
POWER_USAGE_MW = "POWER_USAGE_mW"
COMPILE_METRICS = ("TOTAL_GRAAL_COMPILE_TIME", "TOTAL_DRIVER_COMPILE_TIME", "TOTAL_BYTE_CODE_GENERATION")

TASK_META_KEYS = ("BACKEND", "METHOD", "DEVICE_ID", "DEVICE")


def convert_time(values, unit: str):
    """Convert nanoseconds (scalar or Series) to ``unit`` (ns, us, ms, sec)."""
    return values * TIME_FACTORS[unit]


@dataclass
class ProfileData:
    """Statistics per (task graph, task, metric) plus per-task device metadata."""

    stats: pd.DataFrame  # columns: CSV_COLUMNS
    tasks: pd.DataFrame = field(default_factory=lambda: pd.DataFrame(columns=["Task Graph", "Task", *TASK_META_KEYS]))
    instances: int = 0  # number of profiler records (task-graph executions) in the input
    # One row per task-graph execution, in log order: Task Graph, iteration, and numeric
    # top-level metrics. Empty when loaded from CSV (the CSV only keeps statistics).
    records: pd.DataFrame = field(default_factory=pd.DataFrame)

    # -- loading -----------------------------------------------------------------------------

    @classmethod
    def from_text(cls, text: str) -> "ProfileData":
        """Parse a raw profiler dump, or a TornadoVMPulse CSV if the text looks like one."""
        if text.lstrip().startswith("Task Graph,"):
            return cls.from_csv(text)
        objects = parse_json_text(text)
        if not objects:
            raise ValueError("No TornadoVM profiler records found in the input")
        results = analyze_metrics(extract_metrics(objects))
        stats = pd.DataFrame(list(result_rows(results)), columns=CSV_COLUMNS)
        meta = []
        for obj in objects:
            for graph, metrics in obj.items():
                for task, values in metrics.items():
                    if isinstance(values, dict):
                        meta.append({"Task Graph": graph, "Task": task,
                                     **{k: values.get(k, "") for k in TASK_META_KEYS}})
        tasks = pd.DataFrame(meta, columns=["Task Graph", "Task", *TASK_META_KEYS]).drop_duplicates(
            subset=["Task Graph", "Task"]).reset_index(drop=True)
        iterations: dict[str, int] = {}
        records = []
        for obj in objects:
            for graph, metrics in obj.items():
                row = {"Task Graph": graph, "iteration": iterations.get(graph, 0)}
                iterations[graph] = row["iteration"] + 1
                for key, value in metrics.items():
                    if not isinstance(value, dict):
                        try:
                            row[key] = float(value)
                        except (TypeError, ValueError):
                            pass
                records.append(row)
        return cls(stats=stats, tasks=tasks, instances=sum(len(o) for o in objects),
                   records=pd.DataFrame(records))

    @classmethod
    def from_csv(cls, text: str) -> "ProfileData":
        stats = pd.read_csv(io.StringIO(text))
        missing = {"Task Graph", "Task", "Metric", "Count", "Mean"} - set(stats.columns)
        if missing:
            raise ValueError(f"CSV is missing columns: {', '.join(sorted(missing))}")
        return cls(stats=stats)

    @classmethod
    def from_file(cls, path: str | Path) -> "ProfileData":
        return cls.from_text(Path(path).read_text(encoding="utf-8", errors="replace"))

    def to_csv(self) -> str:
        return self.stats.to_csv(index=False)

    # -- helpers -----------------------------------------------------------------------------

    def _total(self, metric: str, overall: bool = True, graph: str | None = None) -> float:
        df = self.stats[self.stats["Metric"] == metric]
        if overall:
            df = df[df["Task"] == "OVERALL"]
        if graph is not None:
            df = df[df["Task Graph"] == graph]
        return float((df["Mean"] * df["Count"]).sum())

    @property
    def task_graphs(self) -> list[str]:
        return list(dict.fromkeys(self.stats["Task Graph"]))

    @property
    def devices(self) -> list[str]:
        return sorted({d for d in self.tasks.get("DEVICE", []) if d})

    @property
    def backends(self) -> list[str]:
        return sorted({b for b in self.tasks.get("BACKEND", []) if b})

    # -- analyses (all times in ns) -----------------------------------------------------------

    def totals(self) -> dict[str, float]:
        """Whole-application totals, the basis for device comparison."""
        compile_time = sum(self._total(m) for m in COMPILE_METRICS)
        return {
            "task_graph_time": self._total(TOTAL_TASK_GRAPH_TIME),
            "kernel_time": self._total(TOTAL_KERNEL_TIME),
            "dispatch_time": self._total(TOTAL_DISPATCH_KERNEL_TIME),
            "copy_in_time": self._total(COPY_IN_TIME),
            "copy_out_time": self._total(COPY_OUT_TIME),
            "compile_time": compile_time,
            "copy_in_bytes": self._total(TOTAL_COPY_IN_SIZE_BYTES),
        }

    def summary(self) -> pd.DataFrame:
        """One row per task graph (same shape as the original TornadoVMPulse summary)."""
        rows = []
        for graph in self.task_graphs:
            power = self.stats[(self.stats["Task Graph"] == graph) & (self.stats["Metric"] == POWER_USAGE_MW)]
            rows.append({
                "task_graph": graph,
                "total_task_graph_time": self._total(TOTAL_TASK_GRAPH_TIME, graph=graph),
                "total_kernel_time": self._total(TOTAL_KERNEL_TIME, graph=graph),
                "total_dispatch_time": self._total(TOTAL_DISPATCH_KERNEL_TIME, graph=graph),
                "copy_in_bytes": self._total(TOTAL_COPY_IN_SIZE_BYTES, graph=graph),
                "power_usage": float(power["Mean"].mean()) if not power.empty else 0.0,
            })
        return pd.DataFrame(rows)

    def per_task_kernel_time(self) -> pd.DataFrame:
        """Total kernel time per task across all executions: Task Graph, Task, total_kernel_time."""
        df = self.stats[self.stats["Metric"] == TASK_KERNEL_TIME].copy()
        df["total_kernel_time"] = df["Mean"] * df["Count"]
        return df.groupby(["Task Graph", "Task"], sort=False)["total_kernel_time"].sum().reset_index()

    def copy_analysis(self) -> pd.DataFrame:
        """Copy-in / copy-out time, operation count and share of total execution time."""
        total = self._total(TOTAL_TASK_GRAPH_TIME)
        rows = []
        for label, metric in (("Copy-In", COPY_IN_TIME), ("Copy-Out", COPY_OUT_TIME)):
            df = self.stats[self.stats["Metric"] == metric]
            time_ns = float((df["Mean"] * df["Count"]).sum())
            rows.append({"Type": label, "Total Time (ns)": time_ns, "Num Operations": int(df["Count"].sum()),
                         "% of Total Exec Time": round(time_ns / total * 100, 2) if total > 0 else 0.0})
        return pd.DataFrame(rows)

    def execution_breakdown(self) -> pd.DataFrame:
        """Per task graph: total time and kernel / dispatch / copy-in / copy-out time and share."""
        rows = []
        for graph in self.task_graphs:
            total = self._total(TOTAL_TASK_GRAPH_TIME, graph=graph)
            parts = {
                "Kernel": self._total(TOTAL_KERNEL_TIME, graph=graph),
                "Dispatch": self._total(TOTAL_DISPATCH_KERNEL_TIME, graph=graph),
                "Copy-In": self._total(COPY_IN_TIME, graph=graph),
                "Copy-Out": self._total(COPY_OUT_TIME, graph=graph),
                "Compilation": sum(self._total(m, graph=graph) for m in COMPILE_METRICS),
            }
            # the rest of the task graph's time: TornadoVM's own work (bytecode interpreter, waiting, ...)
            parts["Other"] = max(0.0, total - sum(parts.values()))
            denominator = total if total > 0 else sum(parts.values())
            row = {"Task Graph": graph, "Total Time": total}
            for name, value in parts.items():
                row[f"{name} Time"] = value
                row[f"{name} %"] = round(value / denominator * 100, 2) if denominator > 0 else 0.0
            rows.append(row)
        return pd.DataFrame(rows)

    def task_graph_breakdown(self, graph: str) -> pd.DataFrame:
        """Per task of one task graph: kernel, copy-in, copy-out and dispatch time (ns)."""
        metrics = [TASK_KERNEL_TIME, COPY_IN_TIME, COPY_OUT_TIME, DISPATCH_KERNEL_TIME]
        df = self.stats[(self.stats["Task Graph"] == graph) & (self.stats["Task"] != "OVERALL")
                        & (self.stats["Metric"].isin(metrics))].copy()
        if df.empty:
            return pd.DataFrame(columns=["Task", *metrics, "Total"])
        df["TotalTime"] = df["Mean"] * df["Count"]
        pivot = df.pivot_table(index="Task", columns="Metric", values="TotalTime", aggfunc="sum",
                               fill_value=0).reset_index()
        pivot.columns.name = None
        pivot["Total"] = pivot[[m for m in metrics if m in pivot.columns]].sum(axis=1)
        return pivot

    def first_vs_warm(self, metric: str = TOTAL_TASK_GRAPH_TIME) -> pd.DataFrame:
        """Per task graph: first execution vs. mean of later executions (ns).

        The first execution includes JIT compilation of the kernels and first-time data
        transfers; the warm mean is the steady state. Needs raw profiler input (not CSV).
        """
        columns = ["Task Graph", "executions", "first", "warm_mean", "first_to_warm"]
        if self.records.empty or metric not in self.records.columns:
            return pd.DataFrame(columns=columns)
        rows = []
        for graph, df in self.records.groupby("Task Graph", sort=False):
            values = df.sort_values("iteration")[metric].fillna(0).tolist()
            warm = values[1:]
            warm_mean = float(np.mean(warm)) if warm else float("nan")
            rows.append({"Task Graph": graph, "executions": len(values), "first": values[0], "warm_mean": warm_mean,
                         "first_to_warm": values[0] / warm_mean if warm and warm_mean > 0 else float("nan")})
        return pd.DataFrame(rows, columns=columns)

    def kernels(self) -> pd.DataFrame:
        """Per task: Java method, device, backend and total kernel time — used for correlation."""
        kernel = self.per_task_kernel_time()
        if self.tasks.empty:
            kernel["METHOD"] = ""
            return kernel
        return kernel.merge(self.tasks, on=["Task Graph", "Task"], how="left").replace({np.nan: ""})
