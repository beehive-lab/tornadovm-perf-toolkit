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
