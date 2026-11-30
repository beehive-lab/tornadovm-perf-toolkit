# SPDX-License-Identifier: Apache-2.0
"""TornadoVM's own data sources: the profiler (TornadoPulse) and bytecode log (TornadoViz)."""
from __future__ import annotations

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
        return {
            "metrics": profile.totals(),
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
        # The bytecodes are printed to stdout; the runner saves stdout as logs/stdout.log.
        stdout = ctx.run_dir / "stdout.log"
        if stdout.is_file() and "Interpreter instance running bytecodes" in stdout.read_text(encoding="utf-8", errors="replace"):
            return [Artifact(self.id, "bytecodes", ctx.rel(stdout), "TornadoVM bytecode log")]
        return []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "bytecodes"), None)
        if not art:
            return {"notes": ["No bytecode log found in the application output."]}
        viz = load_log((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))
        return {"metrics": viz.summary_metrics(),
                "tasks": sorted({t for g in viz.task_graphs for t in g.tasks})}
