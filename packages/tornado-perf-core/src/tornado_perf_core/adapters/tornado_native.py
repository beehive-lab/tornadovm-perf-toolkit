# SPDX-License-Identifier: Apache-2.0
"""TornadoVM's own data sources: the profiler (TornadoPulse) and bytecode log (TornadoViz)."""
from __future__ import annotations

import re
from pathlib import Path

from tornadoviz import load_log
from tornadovm_pulse import ProfileData

from .base import Artifact, ProfilerAdapter, RunContext


class TornadoProfilerAdapter(ProfilerAdapter):
    id = "tornado-profiler"
    name = "TornadoVM profiler"

    def tornado_flags(self, ctx: RunContext) -> list[str]:
        return ["--enableProfiler", "silent", "--dumpProfiler", str(ctx.run_dir / "profile.json")]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        path = ctx.run_dir / "profile.json"
        return [Artifact(self.id, "profile", ctx.rel(path), "TornadoVM profiler output")] if path.is_file() else []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        profile_art = next((a for a in artifacts if a.kind == "profile"), None)
        if not profile_art:
            return {"notes": ["No profiler output was written."]}
        profile = ProfileData.from_file(session_dir / profile_art.path)
        kernels = profile.kernels()
        compile_cols = [c for c in ("TOTAL_GRAAL_COMPILE_TIME", "TOTAL_DRIVER_COMPILE_TIME",
                                    "TOTAL_BYTE_CODE_GENERATION") if c in profile.records.columns]
        compile_execs = int((profile.records[compile_cols].fillna(0).sum(axis=1) > 0).sum()) if compile_cols else 0
        metrics = profile.totals()
        power = profile.stats[profile.stats["Metric"] == "POWER_USAGE_mW"]
        if not power.empty:
            # Mean power reported by NVML / Level Zero while tasks ran; energy is an estimate over the time the
            # device works (kernels, transfers, dispatch). Not the whole task-graph time: its first execution
            # includes the one-time JIT compilation on the CPU, which would dominate short runs.
            metrics["power_mw"] = float(power["Mean"].mean())
            metrics["device_time"] = sum(metrics.get(k, 0.0) for k in ("kernel_time", "copy_in_time",
                                                                       "copy_out_time", "dispatch_time"))
            metrics["energy_j"] = metrics["power_mw"] / 1000 * metrics["device_time"] / 1e9
        return {
            "metrics": metrics,
            "executions": int(len(profile.records)),
            "compile_executions": compile_execs,
            "task_graphs": profile.task_graphs,
            "kernels": [{"name": r["Task"], "method": r.get("METHOD", ""), "time_ns": float(r["total_kernel_time"]),
                         "device": r.get("DEVICE", "")} for _, r in kernels.iterrows()],
            "first_vs_warm": profile.first_vs_warm().fillna(0).to_dict("records"),
            "devices": profile.devices,
            "backends": profile.backends,
        }


class TornadoBytecodesAdapter(ProfilerAdapter):
    id = "tornado-bytecodes"
    name = "TornadoVM bytecode log"

    def tornado_flags(self, ctx: RunContext) -> list[str]:
        return ["--printBytecodes"]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        # Trace writes them to bytecodes.log; the tornado launcher prints them (saved as stdout.log).
        for name in ("bytecodes.log", "stdout.log"):
            path = ctx.run_dir / name
            if path.is_file() and has_bytecodes(path.read_text(encoding="utf-8", errors="replace")):
                return [Artifact(self.id, "bytecodes", ctx.rel(path), "TornadoVM bytecode log")]
        return []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "bytecodes"), None)
        if not art:
            return {"notes": ["No bytecode log found in the application output."]}
        viz = load_log((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))
        return {"metrics": viz.summary_metrics(),
                "tasks": sorted({t for g in viz.task_graphs for t in g.tasks}),
                "repeated_transfers": repeated_transfers(viz)}


def repeated_transfers(viz, top: int = 10) -> list[dict]:
    """Objects copied host-to-device in more than one execution of the same task graph.

    Only ``TRANSFER_HOST_TO_DEVICE_ALWAYS`` counts: ``..._ONCE`` transfers are listed in every
    execution's bytecodes but only copy data the first time.
    """
    counts: dict = {}
    for graph in viz.task_graphs:
        for op in graph.operations:
            if op.operation == "TRANSFER_HOST_TO_DEVICE_ALWAYS":
                for obj in op.objects:
                    key = (graph.graph_id, obj)
                    entry = counts.setdefault(key, {"graph": graph.graph_id, "object": obj, "transfers": 0,
                                                    "bytes": 0, "mode": op.operation})
                    entry["transfers"] += 1
                    entry["bytes"] += op.size or 0
    repeated = [e for e in counts.values() if e["transfers"] > 1]
    return sorted(repeated, key=lambda e: (-e["bytes"], -e["transfers"]))[:top]


# OpenCL C, PTX, SPIR-V, CUDA and HIP C (extern "C" __global__ [__launch_bounds__(...)] void ...) and
# Metal Shading Language (kernel void ..., not the OpenCL __kernel)
_KERNEL_MARKERS = re.compile(r"__kernel\s+void|__global__\s+(__launch_bounds__\s*\([^)]*\)\s+)?void|\.entry\s+\w+|"
                             r"OpEntryPoint|#pragma OPENCL|(?<!\w)kernel\s+void", re.I)
# Double-precision types/instructions. Not the cl_khr_fp64 pragma: it is often enabled in float-only kernels.
_FP64 = re.compile(r"\bdouble\d*\b|\.f64\b|OpTypeFloat 64")
# TornadoVM's own helper functions, which it puts before kernels whatever they compute: one-line
# definitions (static __device__ ... tc_isnan(double x) { ... } in its HIP and CUDA C), and the
# #ifndef TC_... guard around them. They mention double for every kernel, so fp64 skips them.
_HELPER_DEFINITION = re.compile(r"^\s*static\b[^;{(]*\btc_\w+\s*\(")
_HELPER_GUARD = re.compile(r"^\s*#\s*ifndef\s+TC_\w+")


def kernel_code_lines(text: str) -> list[str]:
    """The lines of generated code that are the program's, without TornadoVM's helper definitions."""
    out, depth = [], 0
    for line in text.splitlines():
        if depth:  # inside a TornadoVM helper guard: nested #if ... #endif kept in step
            if re.match(r"^\s*#\s*if", line):
                depth += 1
            elif re.match(r"^\s*#\s*endif", line):
                depth -= 1
            continue
        if _HELPER_GUARD.match(line):
            depth = 1
            continue
        if not _HELPER_DEFINITION.match(line):
            out.append(line)
    return out
# Local (on-chip) memory arrays, as KernelContext's allocate*LocalArray generates them, for TornadoVM's
# backends: OpenCL C (__local float v0[256];), CUDA and HIP C (__shared__ float v0[256];), PTX
# (.shared .align 4 .b8 v0[1024];) and Metal (threadgroup float v0[256];). Array declarations only:
# every TornadoVM kernel carries a local-memory region (_local_region) in its signature or as a shared
# buffer, and Metal helpers take threadgroup pointers.
_LOCAL_MEMORY = re.compile(r"\b(__local|threadgroup|__shared__)\s+(volatile\s+)?\w+\s+(?!_local_region\b)\w+\s*\[|"
                           r"\.shared\s+(\.align\s+\d+\s+)?\.\w+\s+(?!_local_region\b)[\w$%]+\s*\[")
# The device's matrix units: Metal simdgroup matrices (and TornadoVM's tc_simdgroup_* helpers), CUDA
# wmma / mma (C and PTX), HIP MFMA / WMMA (AMD).
_MATRIX_UNITS = re.compile(r"\bsimdgroup_(float|half|bfloat)\d+x\d+\b|\bsimdgroup_multiply(_accumulate)?\b|"
                           r"\btc_simdgroup_\w+\s*\(|\bwmma[.:]|\bmma\.sync\b|\bmma_sync\b|"
                           r"\b__builtin_amdgcn_(mfma|wmma)\w*|\brocwmma::")


def uses_matrix_units(text: str) -> bool:
    """Matrix operations in a kernel's body: searched from the first kernel declaration on, since
    TornadoVM may put helper functions that use them before every kernel."""
    first = next((m for m in _KERNEL_MARKERS.finditer(text) if not m.group().lower().startswith("#pragma")), None)
    return bool(_MATRIX_UNITS.search(text[first.start():] if first else text))


class TornadoKernelsAdapter(ProfilerAdapter):
    """The device code TornadoVM generates (``--printKernel``): used to spot double precision."""

    id = "tornado-kernels"
    name = "TornadoVM generated kernels"

    def tornado_flags(self, ctx: RunContext) -> list[str]:
        return ["--printKernel"]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        dumped = ctx.run_dir / "kernels.txt"
        if dumped.is_file() and _KERNEL_MARKERS.search(dumped.read_text(encoding="utf-8", errors="replace")):
            return [Artifact(self.id, "kernels", ctx.rel(dumped), "Generated kernel code")]
        stdout = ctx.run_dir / "stdout.log"
        if stdout.is_file() and _KERNEL_MARKERS.search(stdout.read_text(encoding="utf-8", errors="replace")):
            return [Artifact(self.id, "kernels", ctx.rel(stdout), "Generated kernel code")]
        return []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "kernels"), None)
        if not art:
            return {"notes": ["No generated kernel code found in the output (--printKernel)."]}
        text = (session_dir / art.path).read_text(encoding="utf-8", errors="replace")
        fp64 = [ln.strip() for ln in kernel_code_lines(text) if _FP64.search(ln) and not ln.lstrip().startswith("#pragma")]
        return {"metrics": {"kernels": len(_KERNEL_MARKERS.findall(text)), "fp64_lines": len(fp64)},
                "fp64": bool(fp64), "fp64_examples": fp64[:5], "local_memory": bool(_LOCAL_MEMORY.search(text)),
                "matrix_units": uses_matrix_units(text)}


_BYTECODE_HEADER = re.compile(r"running\s+bytecodes\s+for", re.IGNORECASE)


def has_bytecodes(text: str) -> bool:
    """A TornadoVM bytecode log, also with terminal colour codes in it (some builds print them)."""
    from ..env.tornado_probe import strip_ansi
    text = strip_ansi(text)
    return bool(_BYTECODE_HEADER.search(text)) and re.search(r"bc:\s+END", text) is not None
