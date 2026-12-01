# SPDX-License-Identifier: Apache-2.0
import os
import sys

import pytest

from tornadovm_perf_toolkit.main import load_shell_environment


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX login shell")
def test_shell_environment_is_read_when_not_in_a_terminal(tmp_path, monkeypatch):
    shell = tmp_path / "fakeshell"
    shell.write_text("#!/bin/sh\necho 'profile noise'\nexport TORNADOVM_HOME=/opt/tornadovm\n"
                     "export SECRET_TOKEN=x\neval \"$2\"\n")  # $2: the command after -ilc
    shell.chmod(0o755)
    monkeypatch.setenv("SHELL", str(shell))
    monkeypatch.delenv("TERM", raising=False)
    monkeypatch.delenv("TORNADOVM_HOME", raising=False)
    monkeypatch.delenv("TORNADO_PERF_NO_SHELL_ENV", raising=False)
    changed = load_shell_environment()
    assert "TORNADOVM_HOME" in changed and os.environ["TORNADOVM_HOME"] == "/opt/tornadovm"
    assert "SECRET_TOKEN" not in os.environ  # only the listed variables


def test_terminal_start_keeps_the_environment(monkeypatch):
    monkeypatch.setenv("TERM", "xterm")
    assert load_shell_environment() == []
