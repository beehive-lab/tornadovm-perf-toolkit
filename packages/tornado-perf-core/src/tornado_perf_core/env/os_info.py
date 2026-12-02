# SPDX-License-Identifier: Apache-2.0
"""Operating system, CPU and GPU discovery that does not depend on TornadoVM."""
from __future__ import annotations

import json
import os
import platform
import re
import sys
from pathlib import Path

from ..models import GPUInfo, Hardware, normalize_vendor
from .command import run, which


def current_os() -> str:
    if sys.platform.startswith("win"):
        return "windows"
    if sys.platform == "darwin":
        return "macos"
    return "linux"


def _cpu_model(os_name: str) -> str:
    if os_name == "linux":
        try:
            for line in Path("/proc/cpuinfo").read_text(encoding="utf-8", errors="replace").splitlines():
                if line.lower().startswith(("model name", "hardware", "cpu model")):
                    return line.split(":", 1)[1].strip()
        except OSError:
            pass
    elif os_name == "macos":
        res = run(["sysctl", "-n", "machdep.cpu.brand_string"])
        if res.ok and res.stdout.strip():
            return res.stdout.strip()
    elif os_name == "windows":
        res = run(["powershell", "-NoProfile", "-Command",
                   "(Get-CimInstance Win32_Processor | Select-Object -First 1).Name"])
        if res.ok and res.stdout.strip():
            return res.stdout.strip()
    return platform.processor() or platform.machine()


def _physical_cores(os_name: str) -> int | None:
    if os_name == "linux":
        try:
            pairs = set()
            phys = core = None
            for line in Path("/proc/cpuinfo").read_text(encoding="utf-8", errors="replace").splitlines():
                if line.startswith("physical id"):
                    phys = line.split(":")[1].strip()
                elif line.startswith("core id"):
                    core = line.split(":")[1].strip()
                elif not line.strip() and core is not None:
                    pairs.add((phys, core))
                    phys = core = None
            if core is not None:
                pairs.add((phys, core))
            return len(pairs) or None
        except OSError:
            return None
    if os_name == "macos":
        res = run(["sysctl", "-n", "hw.physicalcpu"])
        return int(res.stdout) if res.ok and res.stdout.strip().isdigit() else None
    if os_name == "windows":
        res = run(["powershell", "-NoProfile", "-Command",
                   "(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum"])
        return int(res.stdout) if res.ok and res.stdout.strip().isdigit() else None
    return None


def _numa_nodes(os_name: str) -> int | None:
    if os_name == "linux":
        nodes = list(Path("/sys/devices/system/node").glob("node[0-9]*"))
        return len(nodes) or None
    return None


def parse_lspci(output: str) -> list[GPUInfo]:
    gpus = []
    for line in output.splitlines():
        if re.search(r"VGA compatible controller|3D controller|Display controller", line):
            name = line.split(":", 2)[-1].strip()
            gpus.append(GPUInfo(name=name, vendor=normalize_vendor(name), source="lspci"))
    return gpus


def parse_system_profiler(output: str) -> list[GPUInfo]:
    try:
        data = json.loads(output)
    except json.JSONDecodeError:
        return []
    gpus = []
    for item in data.get("SPDisplaysDataType", []):
        name = item.get("sppci_model") or item.get("_name") or ""
        if name:
            gpus.append(GPUInfo(name=name, vendor=normalize_vendor(name + " " + item.get("spdisplays_vendor", "")),
                                source="system_profiler"))
    return gpus


def _gpus(os_name: str) -> list[GPUInfo]:
    gpus: list[GPUInfo] = []
    if os_name == "linux":
        if which("lspci"):
            gpus = parse_lspci(run(["lspci"]).stdout)
        if not gpus:  # containers often lack lspci; fall back to DRM vendor ids
            vendor_ids = {"0x10de": "nvidia", "0x1002": "amd", "0x8086": "intel"}
            for card in sorted(Path("/sys/class/drm").glob("card[0-9]")):
                try:
                    vid = (card / "device" / "vendor").read_text(encoding="utf-8").strip()
                except OSError:
                    continue
                gpus.append(GPUInfo(name=f"{card.name} ({vid})", vendor=vendor_ids.get(vid, "other"), source="drm"))
    elif os_name == "windows":
        res = run(["powershell", "-NoProfile", "-Command",
                   "Get-CimInstance Win32_VideoController | ForEach-Object { $_.Name }"])
        gpus = [GPUInfo(name=n.strip(), vendor=normalize_vendor(n), source="wmi")
                for n in res.stdout.splitlines() if n.strip()]
    elif os_name == "macos":
        gpus = parse_system_profiler(run(["system_profiler", "-json", "SPDisplaysDataType"], timeout=30).stdout)
    if which("nvidia-smi"):
        res = run(["nvidia-smi", "--query-gpu=name", "--format=csv,noheader"])
        # only when it works: with no driver loaded it prints an error message, not GPU names
        smi = [GPUInfo(name=n.strip(), vendor="nvidia", source="nvidia-smi") for n in res.stdout.splitlines()
               if n.strip()] if res.ok else []
        gpus = merge_nvidia_smi(gpus, smi)
    return gpus


def merge_nvidia_smi(gpus: list[GPUInfo], smi: list[GPUInfo]) -> list[GPUInfo]:
    """nvidia-smi lists every NVIDIA GPU under the name the driver (and TornadoVM) uses; lspci/WMI name the same
    cards differently ("GB203M [GeForce RTX 5080 Max-Q / Mobile]" vs "NVIDIA GeForce RTX 5080 Laptop GPU"),
    so their NVIDIA entries are replaced, in place, rather than matched by name."""
    if not smi:
        return gpus
    first = next((i for i, g in enumerate(gpus) if g.vendor == "nvidia"), len(gpus))
    others = [g for g in gpus if g.vendor != "nvidia"]
    return others[:first] + smi + others[first:]


def detect_hardware() -> Hardware:
    os_name = current_os()
    cpu = _cpu_model(os_name)
    release = platform.mac_ver()[0] if os_name == "macos" else platform.release()
    return Hardware(os=os_name, os_release=release, arch=platform.machine().lower(), cpu_model=cpu,
                    cpu_vendor=normalize_vendor(cpu), cores_logical=os.cpu_count() or 1,
                    cores_physical=_physical_cores(os_name), gpus=_gpus(os_name), numa_nodes=_numa_nodes(os_name))
