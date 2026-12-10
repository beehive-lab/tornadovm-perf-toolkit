# SPDX-License-Identifier: Apache-2.0
"""Keep the tests independent of the TornadoVM installed on the machine that runs them."""
import os
from pathlib import Path

import pytest


@pytest.fixture(autouse=True)
def _hide_host_tornadovm(monkeypatch):
    """The tests bring their own (fake) TornadoVM SDK: drop the host's TORNADOVM_HOME / TORNADO_SDK
    and every PATH entry with a ``tornado`` launcher (e.g. SDKMAN's), so it cannot be picked up."""
    monkeypatch.delenv("TORNADOVM_HOME", raising=False)
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    keep = [d for d in os.environ.get("PATH", "").split(os.pathsep)
            if d and not any((Path(d) / name).exists() for name in ("tornado", "tornado.py", "tornado.cmd"))]
    monkeypatch.setenv("PATH", os.pathsep.join(keep))


@pytest.fixture(autouse=True)
def _own_machine_lock(tmp_path, monkeypatch):
    """Each test has its own machine-wide measurement lock (not the real one in /tmp): tests running at
    the same time on one machine do not wait for each other, nor for a real measurement."""
    monkeypatch.setenv("TORNADO_PERF_MACHINE_LOCK", str(tmp_path / "machine-measure.lock"))
