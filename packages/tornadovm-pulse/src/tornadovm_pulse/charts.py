# SPDX-License-Identifier: Apache-2.0
"""Plotly figures for TornadoVMPulse views (ported from the original Streamlit dashboard)."""
from __future__ import annotations

import numpy as np
import pandas as pd
import plotly.express as px
import plotly.graph_objects as go

from .analysis import (COPY_IN_TIME, COPY_OUT_TIME, DISPATCH_KERNEL_TIME, TASK_KERNEL_TIME, ProfileData,
                       convert_time)
from .metrics_visualizer import MetricsVisualizer

# Validated categorical palette (colour-vision-deficiency safe on light and dark surfaces),
# anchored on the TornadoVM purple. Kernel, Copy-In, Copy-Out, Dispatch in fixed order.
COMPONENT_COLORS = {"Kernel": "#7A5CC0", "Copy-In": "#1F9E8F", "Copy-Out": "#B87A0A", "Dispatch": "#D0506A"}

# Short explanations shown next to each chart in the UI.
HELP = {
    "task_time": "Sum of kernel execution times per task over all executions and task-graph instances.",
    "memory": "Total and average copy-in bytes per task graph.",
    "power": "Average and maximum power usage reported by NVML (OpenCL/PTX) or Level Zero SYSMAN (SPIR-V).",
    "copy": "Time and number of host-to-device / device-to-host transfers and their share of total time.",
    "breakdown": "Total execution time per task graph split into kernel, dispatch, copy-in and copy-out.",
    "task_graph": "Per-task time breakdown of one task graph.",
}


TOP_TASKS = 25  # an LLM has hundreds of tasks: the rest are summed as "other"


def _top_tasks(profile: ProfileData, unit: str, top: int = TOP_TASKS):
    per_task = profile.per_task_kernel_time().sort_values("total_kernel_time", ascending=False)
    per_task["time"] = convert_time(per_task["total_kernel_time"], unit)
    if len(per_task) <= top:
        return per_task, 0
    head, rest = per_task.head(top).copy(), per_task.iloc[top:]
    other = {"Task Graph": "(other)", "Task": f"{len(rest)} other tasks",
             "total_kernel_time": rest["total_kernel_time"].sum(), "time": rest["time"].sum()}
    return pd.concat([head, pd.DataFrame([other])], ignore_index=True), len(rest)


def task_time_bar(profile: ProfileData, unit: str = "ms") -> go.Figure:
    per_task, rest = _top_tasks(profile, unit)
    title = "Task Time Distribution" + (f" (top {TOP_TASKS}; {rest} more as 'other')" if rest else "")
    fig = px.bar(per_task, x="Task", y="time", color="Task Graph",
                 labels={"time": f"Kernel time ({unit})"}, title=title)
    fig.update_xaxes(categoryorder="total descending")
    if len(per_task["Task Graph"].unique()) > 12:
        fig.update_layout(showlegend=False)  # the task names on the axis say enough
    return fig


def task_time_pie(profile: ProfileData, unit: str = "ms") -> go.Figure:
    per_task, rest = _top_tasks(profile, unit, top=12)
    fig = px.pie(per_task, names="Task", values="time", title=f"Task Time Distribution ({unit})")
    fig.update_traces(textposition="inside", textinfo="percent")
    return fig


def memory_usage(profile: ProfileData) -> go.Figure:
    return MetricsVisualizer({}).create_memory_usage_chart(profile.summary())


def power_usage(profile: ProfileData) -> go.Figure:
    fig = MetricsVisualizer({}).create_power_usage_chart(profile.summary())
    fig.update_layout(yaxis_title="Power (mW)")  # the profiler reports POWER_USAGE_mW
    return fig


def copy_in_out(profile: ProfileData, unit: str = "ms") -> go.Figure:
    table = profile.copy_analysis()
    times = convert_time(table["Total Time (ns)"], unit)
    fig = go.Figure(data=[
        go.Bar(name="Total Time", x=table["Type"], y=times),
        go.Bar(name="Num Operations", x=table["Type"], y=table["Num Operations"], yaxis="y2"),
    ])
    fig.update_layout(title="Copy-In/Copy-Out Time and Operations", yaxis=dict(title=f"Time ({unit})"),
                      yaxis2=dict(title="Num Operations", overlaying="y", side="right"), barmode="group")
    return fig


def execution_breakdown_stacked(profile: ProfileData, unit: str = "ms") -> go.Figure:
    df = profile.execution_breakdown()
    fig = go.Figure()
    for name, color in COMPONENT_COLORS.items():
        fig.add_trace(go.Bar(name=name, x=df["Task Graph"], y=convert_time(df[f"{name} Time"], unit),
                             marker_color=color))
    fig.update_layout(barmode="stack", title=f"Task Graph Execution Time Breakdown ({unit})",
                      yaxis_title=f"Time ({unit})", xaxis_title="Task Graph")
    return fig


def execution_breakdown_sunburst(profile: ProfileData, unit: str = "ms") -> go.Figure:
    df = profile.execution_breakdown()
    rows = [{"Task Graph": r["Task Graph"], "Component": name, "Time": convert_time(r[f"{name} Time"], unit)}
            for _, r in df.iterrows() for name in COMPONENT_COLORS if r[f"{name} Time"] > 0]
    if not rows:
        return go.Figure().update_layout(title="No execution-time components found")
    fig = px.sunburst(rows, path=["Task Graph", "Component"], values="Time", color="Component",
                      color_discrete_map=COMPONENT_COLORS,
                      title="Total Execution Time Breakdown by Task Graph and Component")
    fig.update_traces(hovertemplate="<b>%{label}</b><br>Time: %{value:,.2f} " + unit +
                      "<br>% of Total: %{percentRoot:.1%}<extra></extra>", textinfo="label+percent entry")
    fig.update_layout(margin=dict(t=60, l=0, r=0, b=0))
    return fig


def task_graph_breakdown(profile: ProfileData, graph: str, unit: str = "ms") -> go.Figure:
    pivot = profile.task_graph_breakdown(graph)
    fig = go.Figure()
    for metric, color, label in ((TASK_KERNEL_TIME, COMPONENT_COLORS["Kernel"], "Kernel Time"),
                                 (COPY_IN_TIME, COMPONENT_COLORS["Copy-In"], "Copy-In Time"),
                                 (COPY_OUT_TIME, COMPONENT_COLORS["Copy-Out"], "Copy-Out Time"),
                                 (DISPATCH_KERNEL_TIME, COMPONENT_COLORS["Dispatch"], "Dispatch Time")):
        if metric in pivot.columns:
            total = pivot["Total"].replace(0, np.nan)
            percent = (100 * pivot[metric] / total).fillna(0)
            fig.add_bar(name=label, x=pivot["Task"], y=convert_time(pivot[metric], unit), marker_color=color,
                        customdata=np.stack([percent], axis=-1),
                        hovertemplate=f"<b>%{{x}}</b><br>{label}: %{{y:,.2f}} {unit}<br>"
                                      f"% of Task: %{{customdata[0]:.1f}}%<extra></extra>")
    fig.update_layout(barmode="stack", title=f"{graph}: time per task ({unit})", yaxis_title=f"Time ({unit})",
                      xaxis_title="Task")
    return fig


def all_figures(profile: ProfileData, unit: str = "ms") -> dict[str, go.Figure]:
    """Every whole-profile figure, keyed by view id."""
    return {
        "task_time_bar": task_time_bar(profile, unit),
        "task_time_pie": task_time_pie(profile, unit),
        "memory": memory_usage(profile),
        "power": power_usage(profile),
        "copy": copy_in_out(profile, unit),
        "breakdown_stacked": execution_breakdown_stacked(profile, unit),
        "breakdown_sunburst": execution_breakdown_sunburst(profile, unit),
    }
