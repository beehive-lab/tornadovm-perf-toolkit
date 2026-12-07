# SPDX-License-Identifier: Apache-2.0
"""JDK discovery: version, vendor, and availability of JFR tooling (jcmd, jfr)."""
from __future__ import annotations

import os
import re
from dataclasses import asdict, dataclass
from pathlib import Path

from .command import run, which


@dataclass
class JDKInfo:
    found: bool
    java: str = ""
    home: str = ""
    version: str = ""
    feature: int = 0  # major version, e.g. 21
    vendor: str = ""
    jfr: str = ""  # path of the `jfr` tool (reads .jfr recordings)
    jcmd: str = ""

    @property
    def supports_jfr(self) -> bool:
        return self.feature >= 11 or bool(self.jfr)

    def to_dict(self) -> dict:
        return {**asdict(self), "supports_jfr": self.supports_jfr}


def parse_java_version(output: str) -> tuple[str, int, str]:
    match = re.search(r'version "([^"]+)"', output)
    version = match.group(1) if match else ""
    feature = 0
    if version:
        head = version.split(".")
        feature = int(head[1]) if head[0] == "1" and len(head) > 1 else int(re.match(r"\d+", head[0]).group())
    vendor = ""
    for line in output.splitlines():
        if "Runtime Environment" in line:
            vendor = line.split("Runtime Environment")[0].strip() or line.strip()
            break
    return version, feature, vendor


def jdk_home(home: str) -> str:
    """``home`` if it is a JDK folder (with bin/java); the same JDK given as its macOS bundle (".jdk", with
    Contents/Home inside) or with a "Contents/Home" it does not have; else "" (then the java on PATH)."""
    if not home:
        return ""
    path = Path(home)
    candidates = [path, path / "Contents" / "Home"]
    if path.name == "Home" and path.parent.name == "Contents":
        candidates.append(path.parent.parent)
    return next((str(c) for c in candidates if (c / "bin" / "java").exists()
                 or (c / "bin" / "java.exe").exists()), "")


def detect_jdk(java_home: str | None = None) -> JDKInfo:
    home = java_home or os.environ.get("JAVA_HOME") or ""
    home = jdk_home(home)
    java = which("java", [Path(home) / "bin"] if home else None)
    if not java:
        return JDKInfo(found=False)
    if not home:
        resolved = java.resolve()
        home = str(resolved.parent.parent) if resolved.parent.name == "bin" else ""
    version, feature, vendor = parse_java_version(run([str(java), "-version"]).output)
    bin_dirs = [Path(home) / "bin"] if home else []
    jfr = which("jfr", bin_dirs)
    jcmd = which("jcmd", bin_dirs)
    return JDKInfo(found=True, java=str(java), home=home, version=version, feature=feature, vendor=vendor,
                   jfr=str(jfr or ""), jcmd=str(jcmd or ""))
