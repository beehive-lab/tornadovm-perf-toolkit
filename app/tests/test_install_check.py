# SPDX-License-Identifier: Apache-2.0
"""Started from a checkout, an old installed copy of one package is found and explained."""
from pathlib import Path

from tornadovm_perf_toolkit import install_check


def test_this_checkout_is_consistent():
    # the test environment installs all four packages editable from this checkout
    assert install_check.report() == {"ok": True, "problems": []}


def test_an_old_installed_copy_is_reported(monkeypatch, tmp_path):
    root = Path(__file__).resolve().parents[2]
    stale = tmp_path / "site-packages" / "tornadovm_pulse"
    real = install_check._location
    monkeypatch.setattr(install_check, "_location", lambda m: stale if m == "tornadovm_pulse" else real(m))
    r = install_check.report(root / "app" / "src" / "tornadovm_perf_toolkit")
    assert r["ok"] is False and len(r["problems"]) == 1 and "tornadovm_pulse" in r["problems"][0]
    assert "-e" in r["fix"] and str(root / "packages" / "tornadovm-pulse") in r["fix"]


def test_installed_copies_are_not_checked(tmp_path):
    assert install_check.report(tmp_path / "site-packages" / "tornadovm_perf_toolkit")["ok"] is True
