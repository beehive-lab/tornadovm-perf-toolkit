# SPDX-License-Identifier: Apache-2.0
"""Profiler adapters: one per data source / vendor tool."""
from .base import Artifact, ProfilerAdapter, RunContext
from .jvm import AsyncProfilerAdapter, JFRAdapter, JMHAdapter
from .tornado_native import TornadoBytecodesAdapter, TornadoKernelsAdapter, TornadoProfilerAdapter
from .vendor import NsightSystemsAdapter, PerfAdapter, RGPAdapter, RocprofAdapter, UProfAdapter, VTuneAdapter

ADAPTERS: dict[str, ProfilerAdapter] = {a.id: a for a in (
    TornadoProfilerAdapter(), TornadoBytecodesAdapter(), TornadoKernelsAdapter(), JFRAdapter(), AsyncProfilerAdapter(),
    NsightSystemsAdapter(), VTuneAdapter(), UProfAdapter(), PerfAdapter(), RocprofAdapter(), RGPAdapter(),
    JMHAdapter(),
)}

__all__ = ["ADAPTERS", "Artifact", "ProfilerAdapter", "RunContext"]
