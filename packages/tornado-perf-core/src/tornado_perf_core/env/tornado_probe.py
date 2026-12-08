# SPDX-License-Identifier: Apache-2.0
"""Locate a TornadoVM installation and list its backends and devices.

Sources, in order of preference:
1. ``tornado --devices`` — authoritative list of drivers (backends) and devices.
2. ``$TORNADO_SDK/etc/tornado.backend`` — backends the SDK was built with (no devices).
"""
from __future__ import annotations

import os
import re
from dataclasses import dataclass, field
from pathlib import Path

from ..models import Target, guess_device_type, normalize_backend, normalize_vendor
from .command import IS_WINDOWS, run, which

LAUNCHER_NAMES = ("tornado", "tornado.py")


@dataclass
class TornadoInstall:
    found: bool
    sdk: str = ""
    launcher: list[str] = field(default_factory=list)  # command prefix to start TornadoVM
    version: str = ""
    backends: list[str] = field(default_factory=list)  # normalized: opencl, ptx, cuda, hip, spirv, metal
    targets: list[Target] = field(default_factory=list)
    errors: list[str] = field(default_factory=list)
    raw_devices: str = ""

    def to_dict(self) -> dict:
        return {"found": self.found, "sdk": self.sdk, "launcher": self.launcher, "version": self.version,
                "backends": self.backends, "targets": [t.to_dict() for t in self.targets], "errors": self.errors}


def find_launcher(sdk: str | None = None) -> tuple[str, list[str]]:
    """Return (sdk_dir, launcher command prefix); empty when not found."""
    candidates = []
    for root in (sdk, os.environ.get("TORNADO_SDK")):
        if root:
            candidates.append(Path(root))
    for root in candidates:
        for name in LAUNCHER_NAMES:
            path = which(name, [root / "bin"], search_path=False)  # the chosen SDK, not the one on PATH
            if path:
                return str(root), _command_for(path)
    path = which("tornado")
    if path:
        resolved = path.resolve()
        sdk_dir = resolved.parent.parent if resolved.parent.name == "bin" else resolved.parent
        return str(sdk_dir), _command_for(path)
    return "", []


def _python() -> Path | None:
    """A Python interpreter for running ``tornado.py`` (not the toolkit's own, which may be frozen)."""
    names = ("python", "py", "python3") if IS_WINDOWS else ("python3", "python")
    for name in names:
        found = which(name)
        # Skip the Microsoft Store "App Execution Alias" stubs, which only open the Store.
        if found and "windowsapps" not in str(found).lower():
            return found
    return None


def _command_for(path: Path) -> list[str]:
    if path.suffix == ".py":
        python = _python()
        return [str(python), str(path)] if python else [str(path)]
    if IS_WINDOWS and path.suffix.lower() in (".cmd", ".bat"):
        return ["cmd", "/c", str(path)]
    return [str(path)]


_DRIVER_RE = re.compile(r"^\s*Driver:\s*(.+?)\s*$")
_DEVICE_RE = re.compile(r"Tornado device=(\d+:\d+)(.*)$")


ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b[@-Z\\-_]")


def strip_ansi(text: str) -> str:
    """Remove terminal colour codes (TornadoVM's Metal backend prints its runtime name in colour)."""
    return ANSI.sub("", text)


def parse_devices(output: str) -> list[Target]:
    output = strip_ansi(output)
    """Parse ``tornado --devices``.

    Expected shape (whitespace and extra properties vary between versions)::

        Driver: OpenCL
          Total number of OpenCL devices  : 2
          Tornado device=0:0  (DEFAULT)
            OPENCL --  [NVIDIA CUDA] -- NVIDIA GeForce RTX 3070
                Global Memory Size: 7.8 GB
                ...
          Tornado device=0:1
            OPENCL --  [Intel(R) OpenCL] -- 11th Gen Intel(R) Core(TM) i7-11800H @ 2.30GHz
                Device Type: CPU
    """
    targets: list[Target] = []
    driver = ""
    current: Target | None = None
    expect_description = False
    for line in output.splitlines():
        if not line.strip():
            continue
        match = _DRIVER_RE.match(line)
        if match:
            driver = match.group(1)
            current, expect_description = None, False
            continue
        match = _DEVICE_RE.search(line)
        if match:
            current = Target(backend=normalize_backend(driver), vendor="other", device_type="gpu", name="",
                             device_id=match.group(1), is_default="DEFAULT" in match.group(2).upper())
            targets.append(current)
            expect_description = True
            continue
        if current is None:
            continue
        stripped = line.strip()
        if expect_description:
            expect_description = False
            parts = [p.strip() for p in stripped.split("--")]
            if parts and parts[0]:
                current.backend = normalize_backend(parts[0]) if normalize_backend(parts[0]) != "unknown" \
                    else current.backend
            name = parts[-1] if parts else stripped
            runtime = ""
            bracket = re.search(r"\[([^\]]+)\]", stripped)
            if bracket:
                runtime = bracket.group(1)
            elif len(parts) >= 3:
                runtime = parts[1]
            elif "levelzero" in stripped.lower().replace(" ", ""):
                runtime = "LevelZero"
            name = re.sub(r"^SPIRV\s+(LevelZero|OpenCL)\s*-\s*", "", name, flags=re.I).strip()
            current.name, current.runtime = name, runtime
            current.vendor = normalize_vendor(f"{name} {runtime}")
            current.device_type = guess_device_type(name)
            if current.vendor == "other":
                current.vendor = normalize_vendor(runtime)
            continue
        typ = re.match(r"Device Type:\s*(\w+)", stripped, re.I)
        if typ:
            value = typ.group(1).lower()
            current.device_type = {"cpu": "cpu", "gpu": "gpu", "accelerator": "accelerator",
                                   "fpga": "fpga"}.get(value, current.device_type)
    return targets


def parse_backend_file(text: str) -> list[str]:
    """``tornado.backends=opencl-backend,ptx-backend`` -> ["opencl", "ptx"]."""
    for line in text.splitlines():
        if "=" in line and "backend" in line.split("=", 1)[0]:
            values = line.split("=", 1)[1]
            return sorted({normalize_backend(v.replace("-backend", "")) for v in values.split(",") if v.strip()})
    return []


def _tail(text: str, n: int = 500) -> str:
    """The last ``n`` characters of a command's output, on one line."""
    text = " | ".join(x.strip() for x in text.strip().splitlines() if x.strip())
    return text if len(text) <= n else "…" + text[-n:]


def parse_version(output: str) -> str:
    match = re.search(r"version\s*[=:]?\s*v?(\d+\.\d+(?:\.\d+)?[\w.-]*)", output, re.I) or \
        re.search(r"(\d+\.\d+\.\d+[\w.-]*)", output)
    return match.group(1) if match else ""


def launcher_env(base: dict, sdk: str = "", java_home: str = "") -> dict:
    """The environment for the ``tornado`` launcher: the SDK, and the JDK the toolkit uses (it reports
    that one), first on PATH and as JAVA_HOME. Otherwise the launcher starts the shell's Java, which may
    be another version (e.g. a project folder that switches to JDK 21 for a JDK 22+ TornadoVM).
    The SDK goes in TORNADO_SDK and TORNADOVM_HOME (the 8.x launcher reads the latter), replacing the
    shell's: with TORNADOVM_HOME pointing at another install, choosing a HIP SDK ran the CUDA one."""
    env = dict(base)
    if sdk:
        env["TORNADO_SDK"] = env["TORNADOVM_HOME"] = sdk
    if java_home and (Path(java_home) / "bin").is_dir():
        env["JAVA_HOME"] = java_home
        env["PATH"] = os.pathsep.join([str(Path(java_home) / "bin"), *[p for p in [env.get("PATH", "")] if p]])
    return env


def detect_tornado(sdk: str | None = None, timeout: float = 60.0, java_home: str = "") -> TornadoInstall:
    sdk_dir, launcher = find_launcher(sdk)
    if not launcher:
        return TornadoInstall(found=False, errors=["TornadoVM launcher not found: set TORNADO_SDK or add "
                                                   "$TORNADO_SDK/bin to PATH, or choose the SDK folder in Settings."])
    install = TornadoInstall(found=True, sdk=sdk_dir, launcher=launcher)
    env = launcher_env(os.environ, sdk_dir, java_home)
    if sdk_dir:
        backend_file = Path(sdk_dir) / "etc" / "tornado.backend"
        if backend_file.is_file():
            install.backends = parse_backend_file(backend_file.read_text(encoding="utf-8", errors="replace"))
    version = run(launcher + ["--version"], timeout=timeout, env=env)
    install.version = parse_version(strip_ansi(version.output))
    devices = run(launcher + ["--devices"], timeout=timeout, env=env)
    install.raw_devices = strip_ansi(devices.output)
    if devices.ok or "Tornado device" in devices.output:
        install.targets = parse_devices(devices.output)
        if not install.targets:  # it ran, but printed no device: say what it printed instead
            install.errors.append("`tornado --devices` listed no devices. It printed: "
                                  + (_tail(install.raw_devices) or "nothing"))
    else:
        install.errors.append(f"`tornado --devices` failed: {devices.output.strip()[:500]}")
    if not install.version:
        install.errors.append("`tornado --version` printed no version. It printed: "
                              + (_tail(strip_ansi(version.output)) or "nothing"))
    install.backends = sorted(set(install.backends) | {t.backend for t in install.targets})
    return install
