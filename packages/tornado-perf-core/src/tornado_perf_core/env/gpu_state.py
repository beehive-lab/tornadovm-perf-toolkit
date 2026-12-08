# SPDX-License-Identifier: Apache-2.0
"""The state of NVIDIA GPUs around a measurement: performance state, SM clock, power, temperature
and the throttle counters, from ``nvidia-smi -q``. Laptop GPUs in particular run at a fraction of
their clock when they are on battery, in a quiet power mode, or hot; kernel times then change by
tens of percent with nothing changed in the program. A session records the state just before and
after its launches, and samples the GPU while they run (``GpuSampler``): how long a throttle reason was
active while the GPU was busy. ``diff`` says so. The driver's throttle counters are recorded too, but
not used: on laptops they also count while the GPU is idle at a low clock (both SW counters grew by
10 s in 10 s idle on an RTX 5080 Laptop GPU), so they say nothing about the measured kernels."""
from __future__ import annotations

import re
import subprocess
import threading

from .command import run, which

# Throttle ("clocks event") reasons whose counters say the GPU was held back
THROTTLE_COUNTERS = {"SW Power Capping": "sw_power_cap", "SW Thermal Slowdown": "sw_thermal",
                     "HW Thermal Slowdown": "hw_thermal", "HW Power Braking": "hw_power_brake"}
THROTTLE_NAMES = {"sw_power_cap": "power cap", "sw_thermal": "thermal slowdown",
                  "hw_thermal": "hardware thermal slowdown", "hw_power_brake": "power brake"}
THROTTLED_S = 0.5  # seconds of a throttle reason in a run that diff mentions
SAMPLE_MS = 500  # GpuSampler: one sample every this many milliseconds
BUSY_PERCENT = 30  # a sample with at least this GPU utilisation counts as busy
# GpuSampler's query: the reasons as fields (newer drivers' names first, then the older ones)
_REASON_FIELDS = (("sw_power_cap", "sw_power_cap"), ("sw_thermal", "sw_thermal_slowdown"),
                  ("hw_thermal", "hw_thermal_slowdown"), ("hw_power_brake", "hw_power_brake_slowdown"))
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


def sample_query(prefix: str = "clocks_event_reasons") -> str:
    return ",".join(["pci.bus_id", "utilization.gpu", "clocks.sm", "clocks.max.sm",
                     *(f"{prefix}.{field}" for _, field in _REASON_FIELDS)])


def parse_sample(line: str) -> dict | None:
    """One line of GpuSampler's CSV query, or None for a line that is not a sample (an error, N/A)."""
    parts = [p.strip() for p in line.split(",")]
    if len(parts) != 4 + len(_REASON_FIELDS):
        return None
    try:
        util, sm, sm_max = float(parts[1]), float(parts[2]), float(parts[3])
    except ValueError:
        return None
    held = [reason for (reason, _), value in zip(_REASON_FIELDS, parts[4:]) if value.lower() == "active"]
    return {"bus_id": parts[0], "utilization": util, "sm_clock_mhz": sm, "sm_clock_max_mhz": sm_max, "held": held}


def summarize_samples(samples: list[dict], interval_s: float) -> dict:
    """What the samples say about the busy GPU: busy time, its median SM clock against the maximum, and
    how long each throttle reason was active while busy ({reason: s})."""
    busy = [s for s in samples if s["utilization"] >= BUSY_PERCENT]
    held: dict[str, float] = {}
    for s in busy:
        for reason in s["held"]:
            held[reason] = round(held.get(reason, 0.0) + interval_s, 3)
    out = {"interval_s": interval_s, "samples": len(samples), "busy_s": round(len(busy) * interval_s, 3),
           "held_back_s": held}
    if busy:
        clocks = sorted(s["sm_clock_mhz"] for s in busy)
        out["busy_sm_clock_mhz"] = clocks[len(clocks) // 2]
        out["sm_clock_max_mhz"] = max(s["sm_clock_max_mhz"] for s in busy)
    return out


class GpuSampler:
    """Samples the NVIDIA GPUs while a measurement runs: one ``nvidia-smi --query-gpu ... --loop-ms`` process
    (NVML stays open, so a sample costs little), read on a thread, stopped by ``stop()``."""

    def __init__(self, smi: str, interval_ms: int = SAMPLE_MS):
        self.smi, self.interval_ms = smi, interval_ms
        self.samples: list[dict] = []
        self.proc: subprocess.Popen | None = None
        self.stopped = threading.Event()
        self.first = threading.Event()  # the first sample arrived
        self.thread = threading.Thread(target=self._read, daemon=True)

    def start(self) -> "GpuSampler":
        self.thread.start()
        return self

    def _read(self) -> None:
        for prefix in ("clocks_event_reasons", "clocks_throttle_reasons"):  # older drivers: the second
            if self.stopped.is_set():
                return
            try:
                self.proc = subprocess.Popen([self.smi, f"--query-gpu={sample_query(prefix)}",
                                              "--format=csv,noheader,nounits", f"--loop-ms={self.interval_ms}"],
                                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
            except OSError:
                return
            for line in self.proc.stdout:
                sample = parse_sample(line)
                if sample:
                    self.samples.append(sample)
                    self.first.set()
            self.proc.wait()
            if self.samples:
                return
        self.first.set()  # no samples from either query

    def stop(self) -> dict:
        self.first.wait(timeout=2)  # a launch shorter than nvidia-smi's start-up still gets its sample
        self.stopped.set()
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.thread.join(timeout=5)
        return summarize_samples(list(self.samples), self.interval_ms / 1000)


def start_sampler() -> GpuSampler | None:
    smi = which("nvidia-smi")
    return GpuSampler(str(smi)).start() if smi else None


CLOCK_DIFFERS = 0.05  # busy SM clocks this far apart (fraction) are different states


def condition(environment: dict | None) -> dict | None:
    """A session's GPU state while it worked (from environment.gpu): the throttle reasons held for
    THROTTLED_S or more (``held``), the busy time and median SM clock while busy against the maximum, and
    the power limit. None without GPU data."""
    gpu = (environment or {}).get("gpu") or {}
    if not gpu.get("before"):
        return None
    sampled = gpu.get("sampled") or {}
    out: dict = {"held": {r: v for r, v in (gpu.get("throttled_s") or {}).items() if v >= THROTTLED_S}}
    for key in ("busy_s", "busy_sm_clock_mhz", "sm_clock_max_mhz"):
        if sampled.get(key) is not None:
            out[key] = sampled[key]
    limit = gpu["before"][0].get("power_limit_w")
    if limit is not None:
        out["power_limit_w"] = limit
    return out


def describe(cond: dict) -> str:
    """``power cap 3.0 s, 1995 of 3090 MHz while busy, 80 W limit`` (the parts that are known)."""
    parts = [f"{THROTTLE_NAMES.get(r, r)} {v:.1f} s" for r, v in sorted(cond["held"].items())] or ["not held back"]
    if cond.get("busy_sm_clock_mhz") is not None:
        parts.append(f"{cond['busy_sm_clock_mhz']:.0f} of {cond.get('sm_clock_max_mhz', 0):.0f} MHz while busy")
    if cond.get("power_limit_w") is not None:
        parts.append(f"{cond['power_limit_w']:.0f} W limit")
    return ", ".join(parts)


def states_differ(a: dict, b: dict) -> bool:
    """Whether two runs worked in different GPU states: different throttle reasons, busy clocks more than
    CLOCK_DIFFERS apart, or different power limits (battery against mains). A laptop GPU at its power limit
    in both runs is the same state."""
    if set(a["held"]) != set(b["held"]):
        return True
    ca, cb = a.get("busy_sm_clock_mhz"), b.get("busy_sm_clock_mhz")
    if ca and cb and abs(ca - cb) / max(ca, cb) > CLOCK_DIFFERS:
        return True
    la, lb = a.get("power_limit_w"), b.get("power_limit_w")
    return la is not None and lb is not None and abs(la - lb) >= 1
