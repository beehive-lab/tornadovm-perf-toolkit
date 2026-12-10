# SPDX-License-Identifier: Apache-2.0
"""Shared data model: hardware, TornadoVM devices (execution targets) and tool status."""
from __future__ import annotations

import re
from dataclasses import asdict, dataclass, field

# Normalized identifiers used throughout the compatibility matrix.
VENDORS = ("nvidia", "intel", "amd", "apple", "arm", "other")
DEVICE_TYPES = ("gpu", "cpu", "fpga", "accelerator", "jvm")
BACKENDS = ("opencl", "ptx", "cuda", "hip", "spirv", "metal", "java")

_VENDOR_PATTERNS = [
    ("nvidia", r"nvidia|geforce|quadro|tesla|rtx|cuda"),
    ("amd", r"\bamd\b|radeon|ryzen|epyc|threadripper|advanced micro devices|gfx\d"),
    ("intel", r"intel|xeon|core\(tm\)|\barc\b|iris|uhd graphics|level ?zero"),
    ("apple", r"apple|\bm[1-9]\b"),
    ("arm", r"\barm\b|mali|neoverse|ampere|graviton"),
]
_CPU_PATTERNS = r"\bcpu\b|core\(tm\)|xeon|ryzen|epyc|threadripper|pthread|graviton|neoverse|@ ?\d+(\.\d+)? ?ghz"
_FPGA_PATTERNS = r"fpga|stratix|arria|agilex|alveo|xilinx|emulation device"


def normalize_vendor(text: str) -> str:
    low = text.lower()
    for vendor, pattern in _VENDOR_PATTERNS:
        if re.search(pattern, low):
            return vendor
    return "other"


def guess_device_type(text: str) -> str:
    low = text.lower()
    if re.search(_FPGA_PATTERNS, low):
        return "fpga"
    if re.search(_CPU_PATTERNS, low):
        return "cpu"
    return "gpu"


def normalize_backend(text: str) -> str:
    low = text.lower().replace("-", "").replace(" ", "")
    if "spirv" in low:
        return "spirv"
    if "ptx" in low:
        return "ptx"
    if "cuda" in low:  # TornadoVM's CUDA backend (Driver: CUDADriver)
        return "cuda"
    if re.search(r"(?<![a-z])hip", text.lower()):  # TornadoVM's HIP backend (Driver: HIPDriver; not "chip")
        return "hip"
    if "opencl" in low:
        return "opencl"
    if "metal" in low:
        return "metal"
    return low or "unknown"


@dataclass
class GPUInfo:
    name: str
    vendor: str
    source: str = ""  # which probe reported it


@dataclass
class Hardware:
    os: str  # linux, windows, macos
    os_release: str
    arch: str
    cpu_model: str
    cpu_vendor: str
    cores_logical: int
    cores_physical: int | None = None
    gpus: list[GPUInfo] = field(default_factory=list)
    numa_nodes: int | None = None


@dataclass
class Target:
    """An execution target: one TornadoVM device, or the plain-JVM baseline."""

    backend: str  # opencl, ptx, cuda, hip, spirv, metal, java
    vendor: str
    device_type: str  # gpu, cpu, fpga, accelerator, jvm
    name: str
    device_id: str = ""  # TornadoVM "driver:device", e.g. "1:0"
    runtime: str = ""  # e.g. "LevelZero", "NVIDIA CUDA", "Intel(R) OpenCL", "Portable Computing Language"
    is_default: bool = False

    @property
    def key(self) -> str:
        return f"{self.backend}:{self.device_id}" if self.device_id else self.backend

    @property
    def label(self) -> str:
        if self.backend == "java":
            return "Plain Java (baseline)"
        device = f" {self.device_id}" if self.device_id else ""
        return f"{self.backend.upper()}{device} · {self.name}"

    def to_dict(self) -> dict:
        return {**asdict(self), "key": self.key, "label": self.label}

    @classmethod
    def from_dict(cls, data: dict) -> "Target":
        names = {f for f in cls.__dataclass_fields__}
        return cls(**{k: v for k, v in data.items() if k in names})


JAVA_BASELINE = Target(backend="java", vendor="other", device_type="jvm", name="JVM (no acceleration)")


@dataclass
class ToolStatus:
    id: str
    name: str
    installed: bool
    version: str = ""
    path: str = ""
    notes: list[str] = field(default_factory=list)

    def to_dict(self) -> dict:
        return asdict(self)
