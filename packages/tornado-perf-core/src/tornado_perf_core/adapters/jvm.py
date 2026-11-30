# SPDX-License-Identifier: Apache-2.0
"""JVM-level adapters: JDK Flight Recorder and async-profiler (both run as JVM options)."""
from __future__ import annotations

import json
import re
from collections import Counter
from pathlib import Path

from .base import Artifact, ProfilerAdapter, RunContext, run_export

_ISO_DURATION = re.compile(r"PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?")


def iso_duration_ms(value) -> float:
    """JFR prints durations as ISO-8601 (``PT0.0123S``) or as numbers of nanoseconds."""
    if isinstance(value, (int, float)):
        return float(value) / 1e6
    match = _ISO_DURATION.fullmatch(str(value).strip())
    if not match:
        return 0.0
    hours, minutes, seconds = (float(g) if g else 0.0 for g in match.groups())
    return (hours * 3600 + minutes * 60 + seconds) * 1000


def frame_name(frame: dict) -> str:
    method = frame.get("method", {})
    owner = method.get("type", {}).get("name", "")
    return f"{owner}.{method.get('name', '?')}" if owner else method.get("name", "?")


def summarize_jfr_json(data: dict, top: int = 25) -> dict:
    events = data.get("recording", {}).get("events", [])
    samples: Counter = Counter()
    gc_ms = jit_ms = 0.0
    gc_count = jit_count = 0
    for event in events:
        kind, values = event.get("type", ""), event.get("values", {})
        if kind in ("jdk.ExecutionSample", "jdk.NativeMethodSample"):
            frames = (values.get("stackTrace") or {}).get("frames") or []
            if frames:
                samples[frame_name(frames[0])] += 1
        elif kind == "jdk.GarbageCollection":
            gc_ms += iso_duration_ms(values.get("duration", 0))
            gc_count += 1
        elif kind == "jdk.Compilation":
            jit_ms += iso_duration_ms(values.get("duration", 0))
            jit_count += 1
    total = sum(samples.values()) or 1
    return {
        "hot_methods": [{"method": m, "samples": n, "share": n / total} for m, n in samples.most_common(top)],
        "metrics": {"execution_samples": sum(samples.values()), "gc_time_ms": gc_ms, "gc_count": gc_count,
                    "jit_time_ms": jit_ms, "jit_compilations": jit_count},
    }


class JFRAdapter(ProfilerAdapter):
    id = "jfr"
    name = "JDK Flight Recorder"
    gui = "jmc"

    def jvm_options(self, ctx: RunContext) -> list[str]:
        settings = ctx.opt(self.id, "settings", "profile")
        path = ctx.run_dir / "recording.jfr"
        return [f"-XX:StartFlightRecording=filename={path},settings={settings},dumponexit=true"]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        rec = ctx.run_dir / "recording.jfr"
        if not rec.is_file():
            return []
        artifacts = [Artifact(self.id, "jfr", ctx.rel(rec), "JFR recording")]
        if ctx.jfr_tool:
            out = run_export([ctx.jfr_tool, "print", "--json", "--stack-depth", "1", "--events",
                              "jdk.ExecutionSample,jdk.NativeMethodSample,jdk.GarbageCollection,jdk.Compilation",
                              str(rec)])
            if out.ok:
                summary = ctx.run_dir / "jfr-summary.json"
                try:
                    summary.write_text(json.dumps(summarize_jfr_json(json.loads(out.stdout))), encoding="utf-8")
                    artifacts.append(Artifact(self.id, "export", ctx.rel(summary), "JFR summary"))
                except json.JSONDecodeError:
                    pass
        return artifacts

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        export = next((a for a in artifacts if a.kind == "export"), None)
        if not export:
            return {"notes": ["JFR recording saved; the `jfr` tool was not found to summarize it."]}
        return json.loads((session_dir / export.path).read_text(encoding="utf-8"))

    def native_command(self, path: Path, tool_path: str = "") -> list[str]:
        return ["jmc", str(path)]


def summarize_collapsed(text: str, top: int = 25) -> dict:
    """async-profiler collapsed stacks (``frame;frame;leaf count``): leaf (self) time per method."""
    leaves: Counter = Counter()
    for line in text.splitlines():
        stack, _, count = line.rpartition(" ")
        if stack and count.isdigit():
            leaves[stack.rsplit(";", 1)[-1]] += int(count)
    total = sum(leaves.values()) or 1
    return {"hot_methods": [{"method": m, "samples": n, "share": n / total} for m, n in leaves.most_common(top)],
            "metrics": {"samples": sum(leaves.values())}}


class AsyncProfilerAdapter(ProfilerAdapter):
    id = "async-profiler"
    name = "async-profiler"

    def _lib(self, ctx: RunContext) -> str:
        status = ctx.tools.get(self.id)
        for note in status.notes if status else []:
            if note.startswith("agent: "):
                return note[len("agent: "):]
        return ""

    def jvm_options(self, ctx: RunContext) -> list[str]:
        lib = self._lib(ctx)
        if not lib:
            return []
        event = ctx.opt(self.id, "event", "cpu")
        out = ctx.run_dir / "async-profiler.collapsed"
        return [f"-agentpath:{lib}=start,event={event},collapsed,file={out}", "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+DebugNonSafepoints"]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        out = ctx.run_dir / "async-profiler.collapsed"
        return [Artifact(self.id, "flamegraph", ctx.rel(out), "Collapsed stacks")] if out.is_file() else []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "flamegraph"), None)
        if not art:
            return {"notes": ["async-profiler wrote no output (check that the agent library loaded)."]}
        return summarize_collapsed((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))


class JMHAdapter(ProfilerAdapter):
    """Results of a JMH benchmark run (mode "jmh"): score, error and unit per benchmark."""

    id = "jmh"
    name = "JMH results"

    def collect(self, ctx: RunContext) -> list[Artifact]:
        path = ctx.run_dir / "jmh.json"
        return [Artifact(self.id, "report", ctx.rel(path), "JMH results")] if path.is_file() else []

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "report"), None)
        if not art:
            return {"notes": ["JMH wrote no results (check the benchmark pattern and the output log)."]}
        return summarize_jmh(json.loads((session_dir / art.path).read_text(encoding="utf-8")))


def summarize_jmh(data: list) -> dict:
    benchmarks = []
    for b in data:
        metric = b.get("primaryMetric", {})
        benchmarks.append({"benchmark": b.get("benchmark", ""), "mode": b.get("mode", ""),
                           "params": b.get("params", {}), "score": metric.get("score"),
                           "error": metric.get("scoreError"), "unit": metric.get("scoreUnit", ""),
                           "forks": b.get("forks"), "threads": b.get("threads")})
    return {"benchmarks": benchmarks, "metrics": {"benchmarks": len(benchmarks)}}
