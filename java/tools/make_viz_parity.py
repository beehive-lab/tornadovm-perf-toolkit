# SPDX-License-Identifier: Apache-2.0
"""Write the TornadoViz parity fixtures: for each example bytecode log, what the Python TornadoViz
computes (counts, task summary, bytecodes, repeated transfers, chart contents). The Java edition's
VizParityTest reads them and must give the same results.

    .venv/bin/python java/tools/make_viz_parity.py
"""
import json
from pathlib import Path

from tornado_perf_core.adapters.tornado_native import repeated_transfers
from tornadoviz import load_log
from tornadoviz.report import figures

ROOT = Path(__file__).resolve().parents[2]
LOGS = ROOT / "packages/tornadoviz/tornadovm_bytecode_examples"
OUT = ROOT / "java/viz/src/test/resources/parity/viz.json"


def plain(node):
    """Plotly 6 writes number arrays as {"dtype", "bdata"} (base64): back to plain lists."""
    import base64

    import numpy as np
    if isinstance(node, dict):
        if set(node) >= {"dtype", "bdata"}:
            arr = np.frombuffer(base64.b64decode(node["bdata"]), dtype=node["dtype"])
            if "shape" in node:
                arr = arr.reshape([int(x) for x in str(node["shape"]).split(",")])
            return arr.tolist()
        return {k: plain(v) for k, v in node.items()}
    if isinstance(node, list):
        return [plain(v) for v in node]
    return node


def points(trace) -> list:
    """(x, y) of a trace, sorted: the order of points with equal keys is not defined (pandas' sort)."""
    return sorted([list(p) for p in zip(trace["x"], trace["y"])], key=lambda p: (str(p[0]), str(p[1])))


def main() -> None:
    out = {}
    logs = [(p.name, p.read_text(encoding="utf-8")) for p in sorted(LOGS.glob("*.txt"))]
    # two executions of the same task graphs (as the stand-in launcher prints): repeated transfers
    logs.append(("tvm_bytecodes.txt x2", (LOGS / "tvm_bytecodes.txt").read_text(encoding="utf-8") * 2))
    for name, text in logs:
        viz = load_log(text)
        figs = {k: plain(json.loads(f.to_json())) for k, f in figures(viz).items()}
        timeline = figs["memory_timeline"]
        usage = figs["memory_usage"]
        out[name] = {
            "metrics": viz.summary_metrics(),
            "tasks": viz.generate_task_summary().to_dict("records"),
            "bytecodes": viz.get_detailed_bytecode_view().head(200).to_dict("records"),
            "repeated": repeated_transfers(viz),
            "devices": sorted({g.device for g in viz.task_graphs}),
            "objects": len(viz.memory_objects),
            "timeline": {"title": timeline["layout"].get("title", {}).get("text", ""),
                         "traces": {t["name"]: points(t) for t in timeline["data"]},
                         "ticktext": timeline["layout"].get("xaxis", {}).get("ticktext", [])},
            "usage": {"title": usage["layout"].get("title", {}).get("text", "") if isinstance(usage["layout"].get("title"), dict) else "",
                      "traces": {t.get("name", ""): {"x": t["x"], "y": t["y"]} for t in usage["data"]}},
            "flow": [t.get("name", "") for t in figs["object_flow"]["data"]][1:],
            "flow_title": figs["object_flow"]["layout"].get("title", {}).get("text", ""),
            "persistence": dict(zip(figs["object_persistence"]["data"][0]["labels"], figs["object_persistence"]["data"][0]["values"]))
            if figs["object_persistence"]["data"] else {},
            "distribution": dict(zip(figs["bytecode_distribution"]["data"][0]["labels"], figs["bytecode_distribution"]["data"][0]["values"]))
            if figs["bytecode_distribution"]["data"] else {},
            "edges": sorted(figs["dependencies"]["data"][1]["hovertext"]) if len(figs["dependencies"]["data"]) > 1 else [],
            "nodes": sorted(figs["dependencies"]["data"][2]["text"]) if len(figs["dependencies"]["data"]) > 2 else [],
        }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, indent=1, ensure_ascii=False), encoding="utf-8")
    print(f"{len(out)} logs -> {OUT}")


if __name__ == "__main__":
    main()
