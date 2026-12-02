# SPDX-License-Identifier: Apache-2.0
"""Self-contained HTML report (Plotly.js inlined, no server, works offline)."""
from __future__ import annotations

import html

from .visualizer import TornadoVisualizer


def figures(viz: TornadoVisualizer) -> dict:
    return {
        "dependencies": viz.dependency_graph_figure(),
        "memory_timeline": viz.visualize_memory_timeline_interactive(),
        "object_flow": viz.visualize_object_flow(),
        "memory_usage": viz.get_memory_usage_chart(),
        "object_persistence": viz.get_object_persistence_chart(),
        "bytecode_distribution": viz.get_bytecode_distribution_chart(),
    }


def render_html(viz: TornadoVisualizer, title: str = "TornadoViz report") -> str:
    parts = [fig.to_html(full_html=False, include_plotlyjs=(i == 0)) for i, fig in enumerate(figures(viz).values())]
    rows = "".join(f"<tr><th>{html.escape(k)}</th><td>{v:,}</td></tr>" for k, v in viz.summary_metrics().items())
    tasks = viz.generate_task_summary().to_html(index=False, border=0)
    return (f"<!doctype html><html><head><meta charset='utf-8'><title>{html.escape(title)}</title>"
            "<style>body{font-family:system-ui,sans-serif;margin:24px}table{border-collapse:collapse}"
            "th,td{padding:4px 10px;border-bottom:1px solid #ddd;text-align:left}</style></head><body>"
            f"<h1>{html.escape(title)}</h1><table>{rows}</table>" + "".join(parts)
            + f"<h2>Tasks</h2>{tasks}</body></html>")
