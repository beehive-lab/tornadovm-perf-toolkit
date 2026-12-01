# SPDX-License-Identifier: Apache-2.0
"""Self-contained HTML report of a session (Plotly.js inlined; opens offline, e.g. as a CI artifact)."""
from __future__ import annotations

import html
from datetime import datetime, timezone

import plotly.graph_objects as go

from .advisor import advise_session
from .comparison import compare, diff
from .projects import previous_run
from .sessions import Session, SessionStore
from .sweeps import sweep_result

PALETTE = ["#7A5CC0", "#1F9E8F", "#B87A0A", "#D0506A", "#3B7DD8", "#5E9C2E"]
CSS = """
body{font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;margin:0;background:#F4F3F5;color:#17151A}
header{background:#514066;color:#fff;padding:20px 32px}header h1{margin:0;font-size:22px}
header p{margin:4px 0 0;color:#D9CEDE}main{padding:20px 32px;max-width:1200px}
section{background:#fff;border:1px solid #D9CEDE;border-radius:10px;padding:16px 20px;margin:0 0 16px}
h2{font-size:17px;margin:0 0 10px;color:#514066}table{border-collapse:collapse;width:100%;font-size:13px}
th,td{text-align:left;padding:5px 8px;border-bottom:1px solid #E6E5E7}th{color:#5E5866}
.f{border-left:4px solid #8A7CA8;padding:6px 12px;margin:8px 0;background:#FAF8FB}.f.high{border-color:#B3261E}
.f.medium{border-color:#8A5A00}pre{background:#F1ECF3;padding:8px;border-radius:6px;overflow:auto}
.ok{color:#1E7A45;font-weight:600}.bad{color:#B3261E;font-weight:600}.muted{color:#5E5866}
"""


def _e(v) -> str:
    return html.escape(str(v))


def _table(rows: list[dict], cols: list[tuple[str, str]]) -> str:
    head = "".join(f"<th>{_e(label)}</th>" for _, label in cols)
    body = "".join("<tr>" + "".join(f"<td>{_e(r.get(k, '') if r.get(k) is not None else '–')}</td>" for k, _ in cols)
                   + "</tr>" for r in rows)
    return f"<table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>"


def _ms(ns) -> str:
    return "–" if not ns else f"{ns / 1e6:,.3f} ms"


def _findings(advice: dict) -> str:
    out = []
    for run in advice.get("runs", []):
        items = [f for f in run["findings"] if f["severity"] != "info"]
        if not items:
            continue
        if len(advice["runs"]) > 1:
            out.append(f"<h3>{_e(run['target'])}</h3>")
        for f in items:
            impact = f" — {f['impact_share']:.0%} of time" if f.get("impact_share") else ""
            out.append(f"<div class='f {f['severity']}'><strong>{_e(f['title'])}</strong>"
                       f"<span class='muted'> [{_e(f['severity'])}{_e(impact)}]</span>"
                       f"<p>{_e(f['explanation'])}</p><p><strong>Fix:</strong> {_e(f['fix'])}</p>"
                       + (f"<pre>{_e(f['snippet'])}</pre>" if f.get("snippet") else "") + "</div>")
    return "".join(out) or "<p class='ok'>No bottleneck found by the advisor rules.</p>"


def _diff_html(d: dict) -> str:
    rows = []
    for r in d["rows"]:
        fmt = _ms if r["unit"] == "ns" else (lambda v, u=r["unit"]: "–" if v is None else f"{v:,.3f} {u}")
        change = "–" if r["change"] is None else f"{r['change']:+.1%}"
        rows.append({"metric": r["metric"], "before": fmt(r["before"]), "after": fmt(r["after"]), "change": change,
                     "verdict": r["verdict"] or ""})
    return (f"<p><strong>{_e(d['summary'])}</strong></p>"
            + _table(rows, [("metric", "Metric"), ("before", "Before"), ("after", "After"), ("change", "Change"),
                            ("verdict", "")]))


def render_session(store: SessionStore, session_id: str, baseline: Session | None = None) -> str:
    s = store.get(session_id)
    figs: list[go.Figure] = []
    sections = []
    pulse = s.summaries.get("tornado-profiler", {}).get("metrics", {})
    meta = [("Kind", s.kind), ("Status", s.status), ("Target", s.target.get("label", "–")),
            ("Tools", ", ".join(s.tools) or "–"), ("TornadoVM", s.environment.get("tornado_version", "–")),
            ("JDK", s.environment.get("jdk", "–")), ("Created", s.created)]
    if s.wall_time_s:
        cv = f" (±{s.wall_time_cv:.0%} over {len(s.wall_times)} runs)" if s.wall_time_cv is not None else ""
        meta.append(("Wall time (median)", f"{s.wall_time_s:.3f} s{cv}"))
    if s.environment.get("remote_host"):
        meta.append(("Captured on", s.environment["remote_host"]))
    sections.append("<section><h2>Overview</h2><table>" + "".join(
        f"<tr><th>{_e(k)}</th><td>{_e(v)}</td></tr>" for k, v in meta) + "</table></section>")

    kind = "baseline" if baseline else ""
    before = baseline
    if before is None and s.kind in ("run", "trace"):
        from .baselines import reference_for
        before, kind = reference_for(store, s)
    if before and s.kind in ("run", "trace"):
        title = "Against the baseline" if kind == "baseline" else "Since the previous run"
        sections.append(f"<section><h2>{title}</h2>{_diff_html(diff(before, s))}</section>")

    sections.append(f"<section><h2>Findings</h2>{_findings(advise_session(store, session_id))}</section>")

    if pulse:
        parts = [("Kernel", pulse.get("kernel_time", 0)), ("Copy-In", pulse.get("copy_in_time", 0)),
                 ("Copy-Out", pulse.get("copy_out_time", 0)), ("Dispatch", pulse.get("dispatch_time", 0)),
                 ("Compilation", pulse.get("compile_time", 0))]
        fig = go.Figure(go.Bar(x=[p[0] for p in parts], y=[p[1] / 1e6 for p in parts], marker_color=PALETTE[:5]))
        fig.update_layout(title="TornadoVM time by component (ms)", template="plotly_white", height=360)
        figs.append(fig)
        kernels = s.summaries["tornado-profiler"].get("kernels", [])
        sections.append("<section><h2>TornadoVM tasks</h2>" + _table(
            [{"task": k["name"], "method": k.get("method", ""), "time": _ms(k.get("time_ns"))} for k in kernels],
            [("task", "Task"), ("method", "Java method"), ("time", "Kernel time")]) + "</section>")

    if s.kind == "comparison":
        children = [store.get(c) for c in s.children]
        cmp = compare(children)
        sections.append("<section><h2>Devices</h2>" + _table(
            [{"label": r["label"], "status": r["status"],
              "wall": f"{r['wall_time_s']:.3f} s" if r["wall_time_s"] else "–",
              "speedup": f"{r['speedup']:.2f}x" if r["speedup"] else "–", "kernel": _ms(r["kernel_time_ns"]),
              "transfers": _ms((r["copy_in_time_ns"] or 0) + (r["copy_out_time_ns"] or 0))} for r in cmp["rows"]],
            [("label", "Target"), ("status", "Status"), ("wall", "Wall time"), ("speedup", "Speedup vs Java"),
             ("kernel", "Kernel"), ("transfers", "Transfers")])
            + "".join(f"<p>{_e(h['text'])}</p>" for h in cmp["hints"]) + "</section>")
    if s.kind == "sweep":
        children = [store.get(c) for c in s.children]
        sw = sweep_result(s, children)
        fig = go.Figure()
        for i, t in enumerate(sw["targets"]):
            fig.add_scatter(x=sw["values"], y=[r["times"].get(t["key"]) for r in sw["rows"]], name=t["label"],
                            mode="lines+markers", line=dict(color=PALETTE[i % len(PALETTE)], width=2))
        fig.update_layout(title=f"Wall time by {sw['spec']['parameter']} (s)", template="plotly_white", height=400,
                          xaxis_type="category")
        figs.append(fig)
        sections.append(f"<section><h2>Sweep: {_e(sw['spec']['parameter'])}</h2>"
                        + "".join(f"<p><strong>{_e(line)}</strong></p>" for line in sw["summary"])
                        + "</section>")

    plots = []
    for i, fig in enumerate(figs):
        plots.append(fig.to_html(full_html=False, include_plotlyjs=(i == 0), div_id=f"plot{i}"))
    # Charts go in one section at the end so Plotly.js is inlined only once.
    stamp = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")
    return ("<!doctype html><html lang='en'><head><meta charset='utf-8'><meta name='viewport' "
            "content='width=device-width,initial-scale=1'>"
            f"<title>{_e(s.name)}</title><style>{CSS}</style></head><body>"
            f"<header><h1>{_e(s.name)}</h1><p>TornadoVM Performance Toolkit report · {stamp}</p></header><main>"
            + "".join(sections) + ("<section><h2>Charts</h2>" + "".join(plots) + "</section>" if plots else "")
            + "</main></body></html>")
