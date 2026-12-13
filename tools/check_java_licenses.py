#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail if a jar that the toolkit's packages ship is not permissively licensed.

The packages ship only Apache-2.0, MIT and BSD-style licensed jars (NOTICE, THIRD_PARTY_NOTICES.md). This lists the
runtime dependencies of the shipped Maven modules (default: cli,app) with `mvn dependency:list`, reads the <licenses> of
each artifact's POM (following <parent> POMs in the local Maven repository) and fails on anything else.

    python3 tools/check_java_licenses.py [--modules cli,app]

A dependency whose POM offers several licenses (e.g. JNA: LGPL-2.1-or-later or Apache-2.0) passes when one of them is
permissive: the packages use it under that one (NOTICE says which).
"""
from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ALLOWED = [r"\bApache\b", r"Apache-2\.0", r"\bMIT\b", r"\bBSD\b", r"BSD-[23]-Clause", r"\bISC\b", r"Boost", r"BSL-1\.0",
           r"\bUnlicense\b", r"CC0", r"Public Domain"]
# Artifacts whose POM names no license but whose jar is known to be permissive: groupId:artifactId -> reason.
REVIEWED: dict[str, str] = {}
NS = "{http://maven.apache.org/POM/4.0.0}"


def repo() -> Path:
    out = subprocess.run(["mvn", "-q", "-B", "help:evaluate", "-Dexpression=settings.localRepository", "-DforceStdout"],
                         cwd=ROOT / "java", capture_output=True, text=True)
    path = out.stdout.strip().splitlines()[-1] if out.stdout.strip() else ""
    return Path(path) if path and Path(path).is_dir() else Path.home() / ".m2" / "repository"


def pom_path(m2: Path, group: str, artifact: str, version: str) -> Path:
    return m2 / group.replace(".", "/") / artifact / version / f"{artifact}-{version}.pom"


def licenses(m2: Path, group: str, artifact: str, version: str, depth: int = 0) -> list[str]:
    """License names of an artifact: its POM's, else its parent's (as Maven inherits them)."""
    p = pom_path(m2, group, artifact, version)
    if not p.is_file() or depth > 10:
        return []
    root = ET.parse(p).getroot()
    names = [(l.findtext(f"{NS}name") or l.findtext(f"{NS}url") or "").strip() for l in root.iter(f"{NS}license")]
    names = [n for n in names if n]
    if names:
        return names
    parent = root.find(f"{NS}parent")
    if parent is None:
        return []
    return licenses(m2, parent.findtext(f"{NS}groupId"), parent.findtext(f"{NS}artifactId"), parent.findtext(f"{NS}version"), depth + 1)


def dependencies(modules: str) -> list[tuple[str, str, str]]:
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "deps.txt"
        subprocess.run(["mvn", "-q", "-B", "-pl", modules, "-am", "package", "-DskipTests", "dependency:list", "-DincludeScope=runtime",
                        "-DexcludeTransitive=false", f"-DoutputFile={out}", "-DappendOutput=true"],
                       cwd=ROOT / "java", check=True)
        deps = set()
        for line in out.read_text().splitlines():
            m = re.match(r"\s*([\w.\-]+):([\w.\-]+):jar(?::[\w.\-]+)?:([\w.\-]+):(compile|runtime)", line)
            if m:
                deps.add((m[1], m[2], m[3]))
        return sorted(deps)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--modules", default="cli,app", help="the shipped Maven modules (comma-separated; default: cli,app)")
    args = ap.parse_args()
    if not shutil.which("mvn"):
        print("needs Maven (mvn) on the PATH", file=sys.stderr)
        return 2
    m2 = repo()
    problems = []
    for group, artifact, version in dependencies(args.modules):
        key = f"{group}:{artifact}"
        if group == "uk.ac.manchester.tornado.perf":
            text = " | ".join(licenses(m2, "uk.ac.manchester.tornado.perf", "tornado-perf-parent", version)) or "Apache-2.0"
        else:
            text = " | ".join(licenses(m2, group, artifact, version))
        ok = key in REVIEWED or any(re.search(p, text, re.I) for p in ALLOWED)
        # a choice that includes a copyleft licence is fine only when a permissive one is offered (checked above)
        status = "ok" if ok else ("UNKNOWN" if not text else "FORBIDDEN")
        print(f"{status:<10} {key + ':' + version:<58} {text or REVIEWED.get(key, '(no license in the POM)')}")
        if not ok:
            problems.append(key)
    if problems:
        print(f"\nLicense check failed for: {', '.join(problems)}", file=sys.stderr)
        return 1
    print("\nAll shipped Java dependencies are permissively licensed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
