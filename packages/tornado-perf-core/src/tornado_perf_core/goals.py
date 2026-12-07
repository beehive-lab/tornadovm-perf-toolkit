# SPDX-License-Identifier: Apache-2.0
"""Goals: what the user wants to find out. A goal decides what is recorded, so users pick a
question rather than a list of tools (like the analysis types of VTune or the templates of
Instruments). The same goals are used by the desktop app, ``tornado-perf --goal`` and IDE plugins.

Target kinds:
* ``code`` — Java code the toolkit launches (project, classpath + main class, JAR, JMH): Run.
* ``app``  — the user's own start command, or an app started elsewhere (IDE/container): Trace.
* ``jvm``  — a JVM that is already running: Attach.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass

from .compat import evaluate
from .discovery import Environment
from .models import Target

DEVICE_TOOLS = ("nsight-systems", "vtune", "uprof", "rocprofv3", "perf")  # wrap the application


@dataclass(frozen=True)
class Goal:
    id: str
    name: str
    question: str
    description: str
    targets: tuple[str, ...]  # target kinds that support the goal
    mode: str = "run"  # run | compare | sweep (code only)
    code: tuple[str, ...] = ()  # recorded for Java code
    app: tuple[str, ...] = ()  # recorded for applications (trace)
    jvm: tuple[str, ...] = ()  # recorded for running JVMs (attach)

    def to_dict(self) -> dict:
        return asdict(self)


GOALS: tuple[Goal, ...] = (
    Goal("quick", "Quick check", "Is it running on the accelerator, and what should I look at?",
         "TornadoVM profiler and JFR. The findings recommend the next goal.",
         ("code", "app", "jvm"), code=("tornado-profiler", "jfr"), app=("tornado-profiler", "jfr"), jvm=("jfr",)),
    Goal("breakdown", "Where does the time go?",
         "Kernels, data transfers, dispatch or compilation?",
         "TornadoVM profiler and bytecode log: time per task, transfers and allocations over time.",
         ("code", "app"), code=("tornado-profiler", "tornado-bytecodes"), app=("tornado-profiler", "tornado-bytecodes")),
    Goal("devices", "Which device?", "Plain Java, the multi-core CPU or a GPU: where should it run?",
         "Runs on every selected device and compares speedups and time breakdowns.",
         ("code",), mode="compare", code=("tornado-profiler",)),
    Goal("size", "From which input size?", "When does the GPU start to pay off?",
         "Sweeps input sizes on the selected devices and finds the crossover points.",
         ("code",), mode="sweep", code=("tornado-profiler",)),
    Goal("kernels", "Why is this kernel slow?", "Occupancy, stalls, memory bandwidth, precision.",
         "Generated kernels plus the vendor profiler for the device (Nsight Systems, VTune, uProf, rocprofv3).",
         ("code", "app"), code=("tornado-profiler", "tornado-kernels", "@device"), app=("tornado-profiler", "tornado-kernels")),
    Goal("java", "Java side", "Hot methods, GC, JIT and threads waiting for the GPU.",
         "JFR and async-profiler on the host side.",
         ("code", "app", "jvm"), code=("jfr", "async-profiler"), app=("jfr",), jvm=("jfr", "async-profiler")),
    Goal("energy", "Energy", "Which device uses the least energy?",
         "Runs on every selected device; power from NVML / Level Zero, energy per run.",
         ("code",), mode="compare", code=("tornado-profiler",)),
    Goal("custom", "Custom", "Choose the data sources yourself.", "Advanced: pick every tool by hand.",
         ("code", "app", "jvm")),
)
GOALS_BY_ID = {g.id: g for g in GOALS}


def get_goal(goal_id: str) -> Goal:
    if goal_id not in GOALS_BY_ID:
        raise ValueError(f"Unknown goal {goal_id!r}; choose one of {', '.join(GOALS_BY_ID)}")
    return GOALS_BY_ID[goal_id]


def goals_for(kind: str) -> list[Goal]:
    return [g for g in GOALS if kind in g.targets]


def goal_tools(goal_id: str, kind: str, env: Environment | None = None,
               targets: list[Target] | None = None, custom: list[str] | None = None) -> list[str]:
    """Data sources a goal records for a target kind. ``@device`` expands to the vendor profilers
    that are installed and support at least one of the targets."""
    goal = get_goal(goal_id)
    if kind not in goal.targets:
        raise ValueError(f"The goal '{goal.name}' is not available for this kind of target.")
    if goal.id == "custom":
        return list(custom or [])
    wanted = list(getattr(goal, kind))
    out: list[str] = []
    for tool in wanted:
        if tool == "@device":
            if env is None or not targets:
                continue
            for vendor in DEVICE_TOOLS:
                status = env.tools.get(vendor)
                if status and status.installed and any(
                        evaluate(vendor, t, env.hardware.os, env.hardware.cpu_vendor).status == "supported"
                        for t in targets):
                    out.append(vendor)
                    break  # one wrapping profiler per launch is enough
            continue
        if env is not None:
            status = env.tools.get(tool)
            if not status or not status.installed:
                continue  # e.g. async-profiler not installed: the goal still works with the rest
        out.append(tool)
    return out


# Which goal a finding leads to next (shown as "Run next" with the same target).
NEXT_GOAL = {
    "not-accelerated": ("breakdown", "See what TornadoVM executed"),
    "problem-too-small": ("size", "Find the input size where the GPU pays off"),
    "transfers-dominate": ("breakdown", "See every transfer and allocation"),
    "repeated-transfers": ("breakdown", "See the transfers per execution"),
    # first-run-cost: no "Run next": it repeats in every run; the fix is in the program
    "plan-rebuilt": ("breakdown", "See where compilation happens"),
    "dispatch-overhead": ("kernels", "Look at the kernels"),
    "kernel-bound": ("kernels", "Look at the generated kernel"),
    "wrong-default-device": ("devices", "Compare all devices"),
    "java-faster": ("size", "Find the crossover input size"),
    "fp64-on-gpu": ("kernels", "Look at the generated kernels"),
    "low-occupancy": ("kernels", "Look at the kernels again after a change"),
    "device-idle": ("kernels", "Look at the kernels again after a change"),
    "memory-bound": ("kernels", "Look at the kernels again after a change"),
    "gc-pressure": ("java", "Look at the Java side"),
    "idle-recording": ("java", "Record again while the app is busy"),
    "energy": ("energy", "Compare energy on all devices"),
    "acceleration-candidate": ("quick", "After porting: profile the TornadoVM version"),
}


def _power_capable(target: Target) -> bool:
    """TornadoVM's profiler reports POWER_USAGE_mW through NVIDIA's NVML (PTX/CUDA, or OpenCL on an
    NVIDIA GPU) and Intel's Level Zero (SPIR-V); not on Apple Metal, AMD or CPUs."""
    return target.backend in ("ptx", "cuda", "spirv") or (target.backend == "opencl" and target.vendor == "nvidia")


def availability(goal_id: str, env: Environment | None) -> dict:
    """What a goal can deliver on this machine: {"available": bool, "note": str}."""
    if env is None:
        return {"available": True, "note": ""}
    devices = [t for t in env.targets if t.backend != "java"]
    if goal_id == "energy":
        if not any(_power_capable(t) for t in devices):
            return {"available": False, "note": "Needs power readings, which TornadoVM gets from NVIDIA GPUs (NVML) "
                                                "and Intel GPUs (SPIR-V, Level Zero); not on this machine "
                                                "(e.g. Apple Metal)."}
    if goal_id in ("devices", "size") and not devices:
        return {"available": False, "note": "Needs TornadoVM devices: set the TornadoVM SDK in Settings."}
    if goal_id == "kernels":
        vendor = [v for v in DEVICE_TOOLS if (s := env.tools.get(v)) and s.installed
                  and any(evaluate(v, t, env.hardware.os, env.hardware.cpu_vendor).status != "unsupported"
                          for t in devices)]
        if not vendor:
            return {"available": True, "note": "Generated kernel code only: no vendor profiler for these devices here "
                                               "(Nsight Systems on NVIDIA, VTune on Intel, rocprofv3/uProf on AMD; "
                                               "none for Apple Metal yet)."}
        return {"available": True, "note": f"Generated kernels plus {', '.join(vendor)}."}
    if goal_id == "devices" and len(devices) == 1:
        return {"available": True, "note": f"One TornadoVM device here ({devices[0].label}): compared with plain Java."}
    return {"available": True, "note": ""}
