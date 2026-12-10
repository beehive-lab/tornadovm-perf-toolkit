# SPDX-License-Identifier: Apache-2.0
"""Write the parity fixtures of the session view: what the Python edition's correlate() gives for the
advisor fixtures' sessions and for hand-made summaries (device kernels, host methods, edge cases), and
the flame graph (icicle) of async-profiler collapsed stacks. CorrelationParityTest reads them.

    .venv/bin/python java/tools/make_correlation_parity.py
"""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "app/src"))

from tornado_perf_core.correlation import correlate, simple_name  # noqa: E402
from tornado_perf_core.sessions import Session  # noqa: E402

OUT = ROOT / "java/core/src/test/resources/parity/correlation"
ADVISOR = ROOT / "java/core/src/test/resources/parity/advisor/sessions"
COLLAPSED = ROOT / "java/core/src/test/resources/parity/vendor/files/async-profiler.collapsed"

HAND_MADE = [
    {"tornado-profiler": {"kernels": [
        {"name": "s0.mxm", "method": "demo.MatMul.matrixMultiplication(float[],float[])", "device": "PTX 0:0", "time_ns": 2400000},
        {"name": "s0.t1", "method": "demo.Kernels::reduce", "device": "PTX 0:0", "time_ns": 12.5},
        {"name": "graph.add", "device": "PTX 0:0"},
        {"name": "s1.ab", "method": "x.ab", "time_ns": 0}]},
     "tornado-bytecodes": {"tasks": ["s0.mxm", "graph.add"]},
     "nsight-systems": {"kernels": [{"name": "matrixMultiplication", "time_ns": 2000000.0, "calls": 5},
                                    {"name": "lookUpBufferAddress", "time_ns": 100.0},
                                    {"name": "Reduce_kernel", "time_ns": 50}]},
     "rocprofv3": {"kernels": [{"name": "add(int)", "time_ns": 7}, {"name": "addition", "time_ns": 9}]},
     "vtune": {"kernels": [{"name": "mxm", "time_ns": 3}],
               "hot_methods": [{"method": "demo.MatMul.matrixMultiplication", "share": 0.25}]},
     "jfr": {"hot_methods": [{"method": "demo.MatMul::matrixMultiplication(float[])", "share": 0.5, "samples": 10},
                             {"method": "demo.Kernels.reduce", "samples": 3}]},
     "async-profiler": {"hot_methods": [{"method": f"m{i}", "share": 0.01} for i in range(35)]}},
    {},
    {"tornado-profiler": {"kernels": []}, "perf": {"hot_methods": [{"method": "a.b.", "share": 0.0}]}},
]

NAMES = ["pkg.Class.method", "Class::method(args)", "Outer$Inner.run()", "a.b.", "", "(x)", "plain", "a::b::c(int, int)"]


def icicle(text: str, max_nodes: int) -> dict:
    sys.path.insert(0, str(ROOT / "app/src"))
    from tornadovm_perf_toolkit.api import _icicle
    t = json.loads(_icicle(text, max_nodes).to_json())["data"][0]
    return {k: list(t[k]) for k in ("ids", "labels", "parents", "values")}


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    sessions = {}
    for f in sorted(ADVISOR.glob("*/session.json")):
        d = json.loads(f.read_text())
        sessions[d["id"]] = correlate(Session(**d))
    hand = [{"summaries": s, "correlation": correlate(Session(id="x", name="x", summaries=json.loads(json.dumps(s))))}
            for s in HAND_MADE]
    collapsed = COLLAPSED.read_text()
    small = "a;b;c 5\na;b 3\na;d 5\ne 1\nbad line\nx;y notanumber\n;lead 2\nf;g;h 4\n"
    expected = {"sessions": sessions, "hand_made": hand, "simple_names": {n: simple_name(n) for n in NAMES},
                "icicle": [{"collapsed": collapsed, "max_nodes": 3000, "trace": icicle(collapsed, 3000)},
                           {"collapsed": collapsed, "max_nodes": 7, "trace": icicle(collapsed, 7)},
                           {"collapsed": small, "max_nodes": 6, "trace": icicle(small, 6)}]}
    (OUT / "expected.json").write_text(json.dumps(expected, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUT / 'expected.json'} ({len(sessions)} sessions, {len(hand)} hand-made)")


if __name__ == "__main__":
    main()
