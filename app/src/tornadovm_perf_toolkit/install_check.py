# SPDX-License-Identifier: Apache-2.0
"""Started from a source checkout, all four packages must come from that checkout.

A package installed once without ``pip install -e`` keeps an old copy in the environment's
site-packages: after a ``git pull`` the app then mixes new and old code and fails later with an
import error (e.g. "cannot import name 'fit_bars' from 'tornadovm_pulse.charts'"). This finds
that case at start and says how to fix it. Installed builds (.app, .exe, Linux bundle) are not
checked: they are built from one checkout.
"""
from __future__ import annotations

import importlib.util
import shlex
import sys
from pathlib import Path

# import name -> folder of the package in the checkout
PACKAGES = {"tornado_perf_core": "packages/tornado-perf-core", "tornadovm_pulse": "packages/tornadovm-pulse",
            "tornadoviz": "packages/tornadoviz"}


def _location(module: str) -> Path | None:
    spec = importlib.util.find_spec(module)
    return Path(spec.origin).resolve().parent if spec and spec.origin else None


def checkout_of(app_dir: Path) -> Path | None:
    """The repository the app runs from, or None for an installed copy (.../app/src/<package>)."""
    if app_dir.parent.name == "src" and app_dir.parent.parent.name == "app":
        root = app_dir.parent.parent.parent
        return root if (root / "packages").is_dir() else None
    return None


def problems(app_dir: Path | None = None) -> list[str]:
    """Packages that are not loaded from the checkout the app runs from (empty: all fine)."""
    if getattr(sys, "frozen", False):
        return []
    app_dir = app_dir or Path(__file__).resolve().parent
    root = checkout_of(app_dir)
    if root is None:
        return []
    out = []
    for module, folder in PACKAGES.items():
        expected = (root / folder / "src" / module).resolve()
        found = _location(module)
        if found != expected:
            out.append(f"{module} is loaded from {found or '(not installed)'}, not from {expected}")
    return out


def fix_command(root: Path) -> str:
    python = shlex.quote(sys.executable)
    folders = " ".join(f"-e {shlex.quote(str(root / f))}" for f in [*PACKAGES.values(), "app"])
    return f"{python} -m pip install {folders}"


def report(app_dir: Path | None = None) -> dict:
    app_dir = app_dir or Path(__file__).resolve().parent
    found = problems(app_dir)
    if not found:
        return {"ok": True, "problems": []}
    root = checkout_of(app_dir)
    return {"ok": False, "problems": found, "fix": fix_command(root) if root else "",
            "message": "This environment mixes code from your checkout with an older installed copy, so some "
                       "pages can fail. Install all four packages from the checkout (editable), then restart:"}
