#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail if any installed third-party distribution is not permissively licensed.

The toolkit is distributed under Apache-2.0, and so are its Python packages (TornadoPulse,
TornadoViz): only permissive licenses are accepted for their dependencies (no GPL, LGPL, AGPL,
MPL, EPL, SSPL). Run inside an environment with only them installed:  python tools/check_licenses.py
"""
from __future__ import annotations

import re
import sys
from importlib import metadata

ALLOWED = [
    r"\bMIT\b", r"\bBSD\b", r"BSD-[23]-Clause", r"\bApache\b", r"Apache-2\.0", r"\bISC\b",
    r"Python Software Foundation", r"\bPSF\b", r"PSF-2\.0", r"Unlicense", r"\bZlib\b", r"0BSD",
    r"Historical Permission Notice", r"\bHPND\b", r"CC0", r"Public Domain",
]
FORBIDDEN = [r"\bA?GPL", r"\bLGPL", r"General Public License", r"GPL family", r"\bMPL\b", r"Mozilla", r"\bEPL\b",
             r"Eclipse Public", r"\bSSPL\b", r"\bCDDL\b"]
# Our own packages and build tooling that is never shipped inside the installers.
IGNORED = {"tornadovm-pulse", "tornadoviz",
           "pip", "setuptools", "wheel", "pip-licenses", "prettytable", "wcwidth", "pytest", "pluggy",
           "iniconfig", "packaging", "pygments", "pyinstaller", "pyinstaller-hooks-contrib",
           "altgraph", "macholib", "pefile", "tomli"}
# Reviewed exceptions: name -> reason. Keep this list short and justified.
REVIEWED = {
    # certifi is MPL-2.0 and is only pulled in by optional tooling, never by the app.
}


# Recognised from the license file itself, for packages whose metadata names no license.
LICENSE_FILE_TEXTS = [
    (r"MIT License|Permission is hereby granted, free of charge", "MIT (license file)"),
    (r"Apache License,?\s+Version 2\.0", "Apache-2.0 (license file)"),
    (r"Redistribution and use in source and binary forms", "BSD (license file)"),
    (r"GNU (LESSER |AFFERO )?GENERAL PUBLIC LICENSE", "GPL family (license file)"),
    (r"Mozilla Public License", "MPL (license file)"),
]


def recognised(text: str) -> str:
    """The licence a licence text starts with (its first 3000 characters: bundled parts are listed after it)."""
    return next((label for pattern, label in LICENSE_FILE_TEXTS if re.search(pattern, text[:3000], re.I)), "")


def license_file_text(dist: metadata.Distribution) -> str:
    for f in dist.files or []:
        name = f.name.upper()
        if name.startswith(("LICENSE", "LICENCE", "COPYING")):
            try:
                label = recognised(f.locate().read_text(encoding="utf-8", errors="replace"))
            except (OSError, ValueError):
                continue
            if label:
                return label
    return ""


def license_text(dist: metadata.Distribution) -> str:
    meta = dist.metadata
    named = meta.get("License") or ""
    if len(named) > 160:  # the whole licence text instead of a name (NumPy 2.2, the last one for Python 3.10)
        named = recognised(" ".join(named.split())) or named
    fields = [meta.get("License-Expression") or "", named]
    fields += [c for c in meta.get_all("Classifier") or [] if c.startswith("License ::")]
    text = " ".join(" | ".join(f for f in fields if f).split())[:160]
    return text or license_file_text(dist)


def main() -> int:
    problems = []
    for dist in sorted(metadata.distributions(), key=lambda d: (d.metadata["Name"] or "").lower()):
        name = (dist.metadata["Name"] or "").lower().replace("_", "-")
        if not name or name in IGNORED or name in REVIEWED:
            continue
        text = license_text(dist)
        forbidden = any(re.search(p, text, re.I) for p in FORBIDDEN)
        allowed = any(re.search(p, text, re.I) for p in ALLOWED)
        status = "FORBIDDEN" if forbidden and not re.search(r"\bOR\b", text) else ("ok" if allowed else "UNKNOWN")
        print(f"{status:<10} {name:<28} {text}")
        if status != "ok":
            problems.append(name)
    if problems:
        print(f"\nLicense check failed for: {', '.join(problems)}", file=sys.stderr)
        return 1
    print("\nAll dependencies are permissively licensed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
