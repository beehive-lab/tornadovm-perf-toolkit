# SPDX-License-Identifier: Apache-2.0
"""Vendor profilers that launch the application: Nsight Systems, VTune, uProf, perf, rocprofv3,
and the guided (manual) capture flow of the Radeon GPU Profiler.

Command lines follow the vendors' documented CLIs; exact report names differ between tool
versions, so exports try the current names first and fall back to older ones.
"""
from __future__ import annotations

import re
from pathlib import Path

from .base import Artifact, ProfilerAdapter, RunContext, pick, read_csv_rows, run_export, to_float


def _kernels_from_rows(rows: list[dict], name_cols, time_cols, calls_cols) -> list[dict]:
    """Kernels with name, total time and calls, plus every other numeric column as ``metrics``
    (occupancy, idle/stall percentages, memory bandwidth, ... depending on the tool and version)."""
    kernels = []
    for row in rows:
        name = pick(row, *name_cols)
        if not name:
            continue
        metrics = {}
        for key, value in row.items():
            if not key or value in (None, ""):
                continue
            number = to_float(value, default=float("nan"))
            if number == number:  # not NaN
                metrics[key.strip()] = number
        kernels.append({"name": name, "time_ns": to_float(pick(row, *time_cols)),
                        "calls": int(to_float(pick(row, *calls_cols))), "metrics": metrics})
    return sorted(kernels, key=lambda k: -k["time_ns"])


class NsightSystemsAdapter(ProfilerAdapter):
    id = "nsight-systems"
    name = "NVIDIA Nsight Systems"
    wraps = True
    gui = "nsys-ui"

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        # CUDA kernels and copies are what the toolkit reads (cuda_gpu_kern_sum, cuda_gpu_mem_time_sum). OS
        # runtime tracing (osrt) records every call of every JVM thread: on an RTX 5080 it made nsys take
        # 44 s instead of 7 s for one launch, and minutes more to export. Ask for it with the trace option.
        trace = "cuda,nvtx" if ctx.target.backend in ("ptx", "cuda") else "osrt"
        # --wait=primary: stop when the JVM exits. The default (all) also waits for every process it
        # started; a helper the JVM or the GPU runtime leaves behind then keeps nsys waiting forever.
        return [ctx.tool_path(self.id) or "nsys", "profile", "--force-overwrite=true", "--wait=primary", "-t",
                ctx.opt(self.id, "trace", trace), "-o", str(ctx.run_dir / "nsys"), *command]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        reps = sorted(ctx.run_dir.glob("nsys*.nsys-rep")) or sorted(ctx.run_dir.glob("nsys*.qdrep"))
        if not reps:
            return []
        rep = reps[0]
        artifacts = [Artifact(self.id, "report", ctx.rel(rep), "Nsight Systems report")]
        nsys = ctx.tool_path(self.id) or "nsys"
        prefix = ctx.run_dir / "nsys-stats"
        names = (("cuda_gpu_kern_sum", "gpukernsum"), ("cuda_gpu_mem_time_sum", "gpumemtimesum"))
        # One call for both reports: converting the report to SQLite is the slow part (minutes for a long
        # run), so it is done once; older Nsight versions name the reports differently: a second call
        # with those names reuses the SQLite file.
        for force, column in (("true", 0), ("false", 1)):
            missing = [pair for pair in names if not any(a.label == pair[0] for a in artifacts)]
            if not missing:
                break
            run_export([nsys, "stats", f"--force-export={force}", *[x for pair in missing for x in ("--report", pair[column])],
                        "--format", "csv", "--output", str(prefix), str(rep)])
            for pair in missing:
                found = sorted(ctx.run_dir.glob(f"nsys-stats*{pair[column]}*.csv"))
                if found:
                    artifacts.append(Artifact(self.id, "export", ctx.rel(found[0]), pair[0]))
        return artifacts

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        result: dict = {"kernels": [], "metrics": {}}
        for art in artifacts:
            if art.kind != "export":
                continue
            rows = read_csv_rows((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))
            if art.label == "cuda_gpu_kern_sum":
                result["kernels"] = _kernels_from_rows(rows, ("name",), ("total time",), ("instances", "count"))
            else:
                for row in rows:
                    op = pick(row, "operation", "name")
                    result["metrics"][f"{op} (ns)"] = to_float(pick(row, "total time"))
        if not result["kernels"]:
            result["notes"] = ["No CUDA kernels in the report (OpenCL/CPU targets are not kernel-traced)."]
        return result

    def native_command(self, path: Path, tool_path: str = "") -> list[str]:
        return [str(Path(tool_path).with_name("nsys-ui")) if tool_path else "nsys-ui", str(path)]


class VTuneAdapter(ProfilerAdapter):
    id = "vtune"
    name = "Intel VTune Profiler"
    wraps = True
    gui = "vtune-gui"

    def analysis(self, ctx: RunContext) -> str:
        default = "gpu-hotspots" if ctx.target.device_type == "gpu" and ctx.target.vendor == "intel" else "hotspots"
        return ctx.opt(self.id, "analysis", default)

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        return [ctx.tool_path(self.id) or "vtune", "-collect", self.analysis(ctx), "-r", str(ctx.run_dir / "vtune"),
                "--", *command]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        result_dir = ctx.run_dir / "vtune"
        if not result_dir.is_dir():
            return []
        artifacts = [Artifact(self.id, "report", ctx.rel(result_dir), "VTune result")]
        vtune = ctx.tool_path(self.id) or "vtune"
        exports = {"hotspots": ["-report", "hotspots"]}
        if self.analysis(ctx) == "gpu-hotspots":
            exports["gpu"] = ["-report", "hotspots", "-group-by", "computing-task"]
        for label, args in exports.items():
            out = ctx.run_dir / f"vtune-{label}.csv"
            run_export([vtune, *args, "-r", str(result_dir), "-format", "csv", "-csv-delimiter", "comma",
                        "-report-output", str(out)])
            if out.is_file():
                artifacts.append(Artifact(self.id, "export", ctx.rel(out), label))
        return artifacts

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        result: dict = {"kernels": [], "hot_methods": []}
        for art in artifacts:
            if art.kind != "export":
                continue
            rows = read_csv_rows((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))
            if art.label == "gpu":
                result["kernels"] = [{**k, "time_ns": k["time_ns"] * 1e9} for k in _kernels_from_rows(
                    rows, ("computing task",), ("computing task:total time", "total time", "gpu time"),
                    ("computing task:instance count", "instance count"))]
            else:
                total = sum(to_float(pick(r, "cpu time")) for r in rows) or 1
                result["hot_methods"] = [{"method": pick(r, "function"), "seconds": to_float(pick(r, "cpu time")),
                                          "share": to_float(pick(r, "cpu time")) / total} for r in rows[:25]]
        return result

    def native_command(self, path: Path, tool_path: str = "") -> list[str]:
        return [str(Path(tool_path).with_name("vtune-gui")) if tool_path else "vtune-gui", str(path)]


class UProfAdapter(ProfilerAdapter):
    id = "uprof"
    name = "AMD uProf"
    wraps = True
    gui = "AMDuProf"

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        return [ctx.tool_path(self.id) or "AMDuProfCLI", "collect", "--config", ctx.opt(self.id, "config", "tbp"),
                "-o", str(ctx.run_dir / "uprof"), *command]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        base = ctx.run_dir / "uprof"
        sessions = sorted(p for p in base.glob("*") if p.is_dir()) if base.is_dir() else []
        if not sessions:
            return []
        session = sessions[-1]
        artifacts = [Artifact(self.id, "report", ctx.rel(session), "uProf session")]
        run_export([ctx.tool_path(self.id) or "AMDuProfCLI", "report", "-i", str(session)])
        reports = sorted(session.rglob("report.csv"))
        if reports:
            artifacts.append(Artifact(self.id, "export", ctx.rel(reports[0]), "report"))
        return artifacts

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "export"), None)
        if not art:
            return {"notes": ["uProf report not generated."]}
        text = (session_dir / art.path).read_text(encoding="utf-8", errors="replace")
        lines = text.splitlines()
        start = next((i for i, line in enumerate(lines) if line.upper().startswith("FUNCTION")), None)
        if start is None:
            return {"notes": ["No hot-function table in the uProf report."]}
        block = []
        for line in lines[start:]:
            if not line.strip():
                break
            block.append(line)
        rows = read_csv_rows("\n".join(block))
        hot = [{"method": pick(r, "function"), "samples": to_float(list(r.values())[1] if len(r) > 1 else 0)}
               for r in rows[:25]]
        total = sum(h["samples"] for h in hot) or 1
        return {"hot_methods": [{**h, "share": h["samples"] / total} for h in hot]}


class PerfAdapter(ProfilerAdapter):
    id = "perf"
    name = "Linux perf"
    wraps = True

    def jvm_options(self, ctx: RunContext) -> list[str]:
        # Frame pointers for Java stacks and a perf map so JIT-compiled methods get names.
        return ["-XX:+PreserveFramePointer", "-XX:+UnlockDiagnosticVMOptions", "-XX:+DumpPerfMapAtExit"]

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        return [ctx.tool_path(self.id) or "perf", "record", "-g", "-o", str(ctx.run_dir / "perf.data"), "--",
                *command]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        data = ctx.run_dir / "perf.data"
        if not data.is_file():
            return []
        out = run_export([ctx.tool_path(self.id) or "perf", "report", "-i", str(data), "--stdio", "--no-children",
                          "--sort", "symbol"])
        report = ctx.run_dir / "perf-report.txt"
        report.write_text(out.stdout, encoding="utf-8")
        return [Artifact(self.id, "report", ctx.rel(data), "perf.data"),
                Artifact(self.id, "export", ctx.rel(report), "perf report")]

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "export"), None)
        if not art:
            return {}
        hot = []
        for line in (session_dir / art.path).read_text(encoding="utf-8", errors="replace").splitlines():
            match = re.match(r"\s*(\d+(?:\.\d+)?)%\s+\[[.k]\]\s+(.+)$", line)
            if match:
                hot.append({"method": match.group(2).strip(), "share": float(match.group(1)) / 100})
        return {"hot_methods": hot[:25]}


class RocprofAdapter(ProfilerAdapter):
    id = "rocprofv3"
    name = "AMD rocprofv3"
    wraps = True

    def wrap(self, ctx: RunContext, command: list[str]) -> list[str]:
        return [ctx.tool_path(self.id) or "rocprofv3", "--kernel-trace", "--stats", "--output-format", "csv",
                "-d", str(ctx.run_dir / "rocprof"), "-o", "run", "--", *command]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        base = ctx.run_dir / "rocprof"
        stats = sorted(base.rglob("*kernel_stats.csv")) if base.is_dir() else []
        artifacts = [Artifact(self.id, "report", ctx.rel(base), "rocprofv3 output")] if base.is_dir() else []
        if stats:
            artifacts.append(Artifact(self.id, "export", ctx.rel(stats[0]), "kernel_stats"))
        return artifacts

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        art = next((a for a in artifacts if a.kind == "export"), None)
        if not art:
            return {"notes": ["No kernel statistics (is the OpenCL runtime ROCm-based?)."]}
        rows = read_csv_rows((session_dir / art.path).read_text(encoding="utf-8", errors="replace"))
        return {"kernels": _kernels_from_rows(rows, ("name", "kernel_name"), ("totaldurationns", "total_duration"),
                                              ("calls",))}


class RGPAdapter(ProfilerAdapter):
    """Guided capture: the user triggers the capture in the Radeon Developer Panel during the run."""

    id = "rgp"
    name = "AMD Radeon GPU Profiler"
    manual_capture = True
    gui = "RadeonGPUProfiler"

    def instructions(self, ctx: RunContext) -> list[str]:
        return [
            "Start the Radeon Developer Panel (button below) and connect to the local machine.",
            "Enable profiling for the Java process when it appears in the panel.",
            "Start the run here, then press 'Capture profile' in the panel while kernels execute.",
            "When the run ends, import the .rgp file into this session (Import artifact).",
        ]

    def collect(self, ctx: RunContext) -> list[Artifact]:
        return [Artifact(self.id, "report", ctx.rel(p), "RGP capture") for p in sorted(ctx.run_dir.glob("*.rgp"))]

    def summarize(self, session_dir: Path, artifacts: list[Artifact]) -> dict:
        captures = [a for a in artifacts if a.kind == "report"]
        return {"notes": [f"{len(captures)} RGP capture(s); open them in Radeon GPU Profiler for analysis."]}

    def native_command(self, path: Path, tool_path: str = "") -> list[str]:
        return [tool_path or "RadeonGPUProfiler", str(path)]
