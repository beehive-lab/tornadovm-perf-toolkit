# SPDX-License-Identifier: Apache-2.0
"""TornadoViz: analysis of TornadoVM bytecode execution logs (``--printBytecodes``).

Typical use::

    from tornadoviz import load_log
    viz = load_log(open("bytecodes.log", encoding="utf-8").read())
    viz.summary_metrics()                         # graphs, dependencies, operations, ...
    viz.visualize_memory_timeline_interactive()   # Plotly figure
"""
from .visualizer import MEMORY_TIMELINE_HELP, TornadoVisualizer, load_log

__all__ = ["TornadoVisualizer", "load_log", "MEMORY_TIMELINE_HELP"]
__version__ = "0.2.0"
