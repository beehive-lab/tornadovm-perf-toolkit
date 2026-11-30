# SPDX-License-Identifier: Apache-2.0
"""Self-contained HTML report (Plotly.js inlined, no server, works offline)."""
from __future__ import annotations

import html

from . import charts
from .analysis import ProfileData, convert_time


def render_html(profile: ProfileData, title: str = "TornadoVMPulse report", unit: str = "ms") -> str:
    figures = charts.all_figures(profile, unit)
    for graph in profile.task_graphs:
        figures[f"graph:{graph}"] = charts.task_graph_breakdown(profile, graph, unit)
    parts = []
    for i, fig in enumerate(figures.values()):
        parts.append(fig.to_html(full_html=False, include_plotlyjs=(i == 0)))
    totals = {k: (convert_time(v, unit) if k.endswith("_time") else v) for k, v in profile.totals().items()}
    rows = "".join(f"<tr><th>{html.escape(k)}</th><td>{v:,.3f}</td></tr>" for k, v in totals.items())
    return (f"<!doctype html><html><head><meta charset='utf-8'><title>{html.escape(title)}</title>"
            "<style>body{font-family:system-ui,sans-serif;margin:24px}table{border-collapse:collapse}"
            "th,td{padding:4px 10px;border-bottom:1px solid #ddd;text-align:left}</style></head><body>"
            f"<h1>{html.escape(title)}</h1><h2>Totals (times in {unit})</h2><table>{rows}</table>"
            + "".join(parts) + "</body></html>")
