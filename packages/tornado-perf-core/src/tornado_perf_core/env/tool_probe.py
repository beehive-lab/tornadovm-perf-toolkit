# SPDX-License-Identifier: Apache-2.0
"""Detection of external profiling tools. Tools are run as separate programs, never bundled."""
from __future__ import annotations

import glob
import os
import re
from dataclasses import dataclass, field
from pathlib import Path

from ..models import ToolStatus
from .command import run, which
from .jdk_probe import JDKInfo


@dataclass(frozen=True)
class ToolSpec:
    id: str
    name: str
    executables: tuple[str, ...]  # first one found wins
    search_dirs: dict = field(default_factory=dict)  # os -> glob patterns of directories
    version_args: tuple[str, ...] = ("--version",)
    os_support: tuple[str, ...] = ("linux", "windows", "macos")


HOME = str(Path.home())
PF = os.environ.get("ProgramFiles", r"C:\Program Files")
PF86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")

TOOLS: tuple[ToolSpec, ...] = (
    ToolSpec("nsight-systems", "NVIDIA Nsight Systems", ("nsys",), {
        "linux": ["/opt/nvidia/nsight-systems/*/bin", "/usr/local/cuda/bin", "/usr/local/cuda/nsight-systems-*/bin",
                  "/opt/nvidia/nsight-systems-cli/*/bin"],
        "windows": [PF + r"\NVIDIA Corporation\Nsight Systems *\target-windows-x64"],
        "macos": ["/Applications/NVIDIA Nsight Systems.app/Contents/MacOS"],
    }),
    ToolSpec("vtune", "Intel VTune Profiler", ("vtune",), {
        "linux": ["/opt/intel/oneapi/vtune/latest/bin64", HOME + "/intel/oneapi/vtune/latest/bin64",
                  "/opt/intel/oneapi/vtune/*/bin64"],
        "windows": [PF86 + r"\Intel\oneAPI\vtune\latest\bin64", PF + r"\Intel\oneAPI\vtune\latest\bin64"],
    }, os_support=("linux", "windows")),
    ToolSpec("rgp", "AMD Radeon GPU Profiler", ("RadeonGPUProfiler", "rgp"), {
        "linux": [HOME + "/RadeonDeveloperToolSuite*", "/opt/RadeonDeveloperToolSuite*"],
        "windows": [PF + r"\RadeonDeveloperToolSuite*", HOME + r"\RadeonDeveloperToolSuite*"],
    }, version_args=(), os_support=("linux", "windows")),
    ToolSpec("rocprofv3", "AMD rocprofv3 (ROCm)", ("rocprofv3",), {
        "linux": ["/opt/rocm/bin", "/opt/rocm-*/bin"],
    }, os_support=("linux",)),
    ToolSpec("uprof", "AMD uProf", ("AMDuProfCLI",), {
        "linux": ["/opt/AMDuProf_*/bin", HOME + "/AMDuProf_*/bin"],
        "windows": [PF + r"\AMD\AMDuProf\bin"],
    }, os_support=("linux", "windows")),
    ToolSpec("async-profiler", "async-profiler", ("asprof",), {
        "linux": ["/opt/async-profiler*/bin", HOME + "/async-profiler*/bin", "/usr/local/async-profiler*/bin"],
        "macos": ["/opt/async-profiler*/bin", HOME + "/async-profiler*/bin", "/opt/homebrew/bin"],
    }, os_support=("linux", "macos")),
    ToolSpec("perf", "Linux perf", ("perf",), {}, os_support=("linux",)),
)
TOOLS_BY_ID = {t.id: t for t in TOOLS}

# Built-in data sources that only need TornadoVM / a JDK.
BUILTIN = {
    "tornado-profiler": "TornadoVM profiler (TornadoPulse)",
    "tornado-bytecodes": "TornadoVM bytecode log (TornadoViz)",
    "tornado-kernels": "TornadoVM generated kernels",
    "jfr": "JDK Flight Recorder",
    "jmh": "JMH results",
}


def _dirs(spec: ToolSpec, os_name: str, override: str | None) -> list[Path]:
    dirs: list[Path] = []
    if override:
        p = Path(override)
        dirs += [p.parent] if p.is_file() else [p, p / "bin", p / "bin64"]
    for pattern in spec.search_dirs.get(os_name, []):
        dirs += [Path(d) for d in sorted(glob.glob(pattern), reverse=True)]  # newest version first
    return dirs


def _version(text: str) -> str:
    match = re.search(r"(\d+\.\d+(?:\.\d+){0,2})", text)
    return match.group(1) if match else ""


def detect_tool(spec: ToolSpec, os_name: str, override: str | None = None) -> ToolStatus:
    status = ToolStatus(id=spec.id, name=spec.name, installed=False)
    if os_name not in spec.os_support:
        status.notes.append(f"{spec.name} does not run on {os_name}.")
        return status
    dirs = _dirs(spec, os_name, override)
    path = None
    for exe in spec.executables:
        path = which(exe, dirs)
        if path:
            break
    if not path:
        return status
    status.installed, status.path = True, str(path)
    if spec.version_args:
        status.version = _version(run([str(path), *spec.version_args], timeout=30).output)
    else:
        status.version = _version(str(path.parent.name))
    if spec.id == "async-profiler":
        lib = _async_profiler_lib(path)
        if lib:
            status.notes.append(f"agent: {lib}")
        else:
            status.notes.append("libasyncProfiler not found next to asprof; JVM agent mode unavailable.")
    if spec.id == "perf" and os_name == "linux":
        paranoid = _read_int("/proc/sys/kernel/perf_event_paranoid")
        if paranoid is not None and paranoid > 1:
            status.notes.append(f"kernel.perf_event_paranoid={paranoid}: sampling may need "
                                "`sudo sysctl kernel.perf_event_paranoid=1`.")
    if spec.id == "rgp":
        panel = which("RadeonDeveloperPanel", [path.parent])
        status.notes.append(f"Radeon Developer Panel: {panel}" if panel else
                            "Radeon Developer Panel not found next to RGP; captures need the panel.")
    return status


def _async_profiler_lib(asprof: Path) -> str:
    for name in ("libasyncProfiler.so", "libasyncProfiler.dylib"):
        candidate = asprof.parent.parent / "lib" / name
        if candidate.is_file():
            return str(candidate)
    return ""


def _read_int(path: str) -> int | None:
    try:
        return int(Path(path).read_text(encoding="utf-8").strip())
    except (OSError, ValueError):
        return None


def detect_tools(os_name: str, jdk: JDKInfo, tornado_found: bool,
                 overrides: dict[str, str] | None = None) -> dict[str, ToolStatus]:
    overrides = overrides or {}
    result = {spec.id: detect_tool(spec, os_name, overrides.get(spec.id)) for spec in TOOLS}
    for tool_id in ("tornado-profiler", "tornado-bytecodes", "tornado-kernels"):
        result[tool_id] = ToolStatus(id=tool_id, name=BUILTIN[tool_id], installed=tornado_found,
                                     notes=[] if tornado_found else ["Needs a TornadoVM installation."])
    result["jmh"] = ToolStatus(id="jmh", name=BUILTIN["jmh"], installed=jdk.found, version=jdk.version)
    result["jfr"] = ToolStatus(id="jfr", name=BUILTIN["jfr"], installed=jdk.found and jdk.supports_jfr,
                               version=jdk.version, path=jdk.jfr,
                               notes=[] if jdk.found else ["No JDK found (set JAVA_HOME)."])
    return result
