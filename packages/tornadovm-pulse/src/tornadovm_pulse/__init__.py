# SPDX-License-Identifier: Apache-2.0
"""TornadoVMPulse: analysis of TornadoVM profiler output.

Typical use::

    from tornadovm_pulse import ProfileData, charts
    profile = ProfileData.from_file("prof.json")   # --dumpProfiler output or Pulse CSV
    profile.totals()                               # kernel / transfer / dispatch totals (ns)
    charts.all_figures(profile, unit="ms")         # Plotly figures
"""
from .analysis import ProfileData, convert_time

__all__ = ["ProfileData", "convert_time"]
__version__ = "0.2.0"
