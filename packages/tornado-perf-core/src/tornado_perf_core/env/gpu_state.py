# SPDX-License-Identifier: Apache-2.0
"""The state of NVIDIA GPUs around a measurement: performance state, SM clock, power, temperature
and the throttle counters, from ``nvidia-smi -q``. Laptop GPUs in particular run at a fraction of
their clock when they are on battery, in a quiet power mode, or hot; kernel times then change by
tens of percent with nothing changed in the program. A session records the state just before and
after its launches, and how long each throttle reason was active in between; ``diff`` says so."""
from __future__ import annotations

import re

from .command import run, which

# Throttle ("clocks event") reasons whose counters say the GPU was held back
THROTTLE_COUNTERS = {"SW Power Capping": "sw_power_cap", "SW Thermal Slowdown": "sw_thermal",
                     "HW Thermal Slowdown": "hw_thermal", "HW Power Braking": "hw_power_brake"}
THROTTLE_NAMES = {"sw_power_cap": "power cap", "sw_thermal": "thermal slowdown",
                  "hw_thermal": "hardware thermal slowdown", "hw_power_brake": "power brake"}
THROTTLED_S = 0.5  # seconds of a throttle reason in a run that diff mentions
_LINE = re.compile(r"^(\s*)(.+?)\s*:\s*(.*?)\s*$")
_GPU = re.compile(r"^GPU [0-9A-Fa-f]+:[0-9A-Fa-f:.]+\s*$")
_NUMBER = re.compile(r"^(-?\d+(?:\.\d+)?)")


def parse_nvidia_smi(text: str) -> list[dict]:
    """One entry per GPU of ``nvidia-smi -q -d PERFORMANCE,CLOCK,POWER,TEMPERATURE`` (the names of
    older drivers too: Clocks Throttle Reasons, Power Draw, Power Limit)."""
    gpus: list[dict] = []
    gpu: dict | None = None
    section = ""
    for raw in text.splitlines():
        if _GPU.match(raw):
            gpu = {"bus_id": raw[4:].strip(), "throttle_counters_s": {}}
            gpus.append(gpu)
            section = ""
            continue
        if gpu is None or not raw.strip():
            continue
        m = _LINE.match(raw)
        if not m:  # a section header
            if len(raw) - len(raw.lstrip()) <= 4:
                section = raw.strip()
            continue
        key, value = m.group(2), m.group(3)
        number = _NUMBER.match(value)
        num = float(number.group(1)) if number else None
        if key == "Product Name":
            gpu["name"] = value
        elif key == "Performance State":
            gpu["pstate"] = value
        elif key == "SM" and section == "Clocks" and num is not None:
            gpu["sm_clock_mhz"] = num
        elif key == "SM" and section == "Max Clocks" and num is not None:
            gpu["sm_clock_max_mhz"] = num
        elif key in ("Instantaneous Power Draw", "Power Draw") and num is not None and "power_w" not in gpu:
            gpu["power_w"] = num
        elif key in ("Current Power Limit", "Power Limit", "Enforced Power Limit") and num is not None \
                and "power_limit_w" not in gpu:
            gpu["power_limit_w"] = num
        elif key == "GPU Current Temp" and num is not None:
            gpu["temperature_c"] = num
        elif section.startswith("Clocks") and "Counters" in section and key in THROTTLE_COUNTERS and num is not None:
            gpu["throttle_counters_s"][THROTTLE_COUNTERS[key]] = round(num / 1e6, 3)
        elif section in ("Clocks Event Reasons", "Clocks Throttle Reasons") and value == "Active" \
                and key not in ("Idle",):
            gpu.setdefault("active_reasons", []).append(key)
    return gpus


def nvidia_state(timeout: float = 10.0) -> list[dict] | None:
    """The NVIDIA GPUs' state now, or None without nvidia-smi."""
    smi = which("nvidia-smi")
    if not smi:
        return None
    res = run([str(smi), "-q", "-d", "PERFORMANCE,CLOCK,POWER,TEMPERATURE"], timeout=timeout)
    return parse_nvidia_smi(res.output) if res.ok else None


def throttled(before: list[dict], after: list[dict]) -> dict:
    """Seconds each throttle reason was active between two states ({reason: s}, positive only),
    summed over the GPUs seen both times."""
    out: dict[str, float] = {}
    for b in before or []:
        a = next((x for x in after or [] if x.get("bus_id") == b.get("bus_id")), None)
        if not a:
            continue
        for reason, value in (a.get("throttle_counters_s") or {}).items():
            delta = value - (b.get("throttle_counters_s") or {}).get(reason, value)
            if delta > 0:
                out[reason] = round(out.get(reason, 0.0) + delta, 3)
    return out


def is_nvidia(target: dict) -> bool:
    return target.get("backend") in ("ptx", "cuda") or target.get("vendor") == "nvidia"
