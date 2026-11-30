# SPDX-License-Identifier: Apache-2.0
"""Remote capture over (fake) SSH, the CI gate and HTML reports."""
import json
import shlex
import shutil
import sys
from pathlib import Path

import pytest

from tornado_perf_core import remote
from tornado_perf_core.cli import main

DATA = Path(__file__).parent / "data"


@pytest.fixture
def sdk(tmp_path):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", root / "bin" / "tornado.py")
    return root


def _settings(path: Path, sessions: Path, **extra) -> Path:
    path.write_text(json.dumps({"sessions_dir": str(sessions), **extra}), encoding="utf-8")
    return path


def _call(capsys, *args):
    code = main(list(args))
    return code, json.loads(capsys.readouterr().out)


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake ssh uses bash")
def test_remote_run_and_fetch(sdk, tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(remote, "SSH", str(DATA / "fake_ssh.py"))
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    server_settings = _settings(tmp_path / "server.json", tmp_path / "server-sessions")
    remote_cmd = " ".join(shlex.quote(p) for p in [sys.executable, "-m", "tornado_perf_core.cli", "--settings",
                                                   str(server_settings), "--tornado-sdk", str(sdk)])
    local = _settings(tmp_path / "local.json", tmp_path / "local-sessions", remote_command=remote_cmd)
    code, out = _call(capsys, "--settings", str(local), "--json", "remote", "me@gpu-box", "compare",
                      "--target", "ptx:2:0", "--target", "java", "--task", "compute.mxm", "--", "-cp", "a.jar", "M")
    assert code == 0, out
    sid = out["session"]["id"]
    assert out["session"]["environment"]["remote_host"] == "me@gpu-box"
    assert (tmp_path / "local-sessions" / sid / "session.json").is_file()
    assert len(out["comparison"]["rows"]) == 2  # child sessions were copied too
    assert out["advice"]["runs"]
    code, out = _call(capsys, "--settings", str(local), "--json", "remote", "me@gpu-box", "list")
    assert sid in [s["id"] for s in out["sessions"]]
    shutil.rmtree(tmp_path / "local-sessions" / sid)
    code, out = _call(capsys, "--settings", str(local), "--json", "remote", "me@gpu-box", "fetch", sid)
    assert code == 0 and out["session"]["id"] == sid


def test_remote_rejects_option_like_host():
    with pytest.raises(ValueError):
        remote._remote("-oProxyCommand=evil", "tornado-perf", ["list"])
    cmd = remote._remote("me@host", "tornado-perf", ["run", "--", "-cp", "a b.jar"])
    assert cmd[-1] == "tornado-perf run -- -cp 'a b.jar'"


def test_gate_and_report(sdk, tmp_path, capsys, monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    settings = _settings(tmp_path / "s.json", tmp_path / "sessions")
    base = ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]
    app = ["--target", "ptx:2:0", "--task", "compute.mxm", "--", "-cp", "a.jar", "demo.Main"]
    baseline = tmp_path / "baseline.zip"
    # first run: no baseline yet -> passes and saves one
    code, out = _call(capsys, *base, "gate", "--baseline", str(baseline), "--save-baseline", str(baseline),
                      "--report", str(tmp_path / "r1.html"), *app)
    assert code == 0 and out["baseline"] is None and baseline.is_file()
    assert len(out["session"]["passes"][0]["wall_times"]) == 3  # gate uses 3 repetitions by default
    # same app again: within the threshold
    code, out = _call(capsys, *base, "gate", "--baseline", str(baseline), "--threshold", "0.5",
                      "--report", str(tmp_path / "r2.html"), *app)
    assert code == 0 and out["regression"] is False and out["diff"]["rows"]
    report = (tmp_path / "r2.html").read_text(encoding="utf-8")
    assert "Against the baseline" in report and "<script" in report and "Findings" in report
    # slower app (heavy transfers + slower device): regression -> exit code 2
    slow = ["--target", "opencl:1:1", "--task", "compute.mxm", "--", "-cp", "a.jar", "demo.Main"]
    code, out = _call(capsys, *base, "gate", "--baseline", str(baseline), "--threshold", "0.05", *slow)
    assert code == 2 and out["regression"] is True


def test_report_for_sweep_and_comparison(sdk, tmp_path, capsys, monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    settings = _settings(tmp_path / "s.json", tmp_path / "sessions")
    base = ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]
    code, out = _call(capsys, *base, "sweep", "--param", "size", "--values", "64,1024", "--target", "java",
                      "--target", "ptx:2:0", "--baseline-arg=--sequential", "--", "-cp", "a.jar", "demo.Main",
                      "--size", "{size}")
    assert code == 0 and out["sweep"]["crossover"]
    code, rep = _call(capsys, *base, "report", out["session"]["id"], "--html", str(tmp_path / "sweep.html"))
    text = (tmp_path / "sweep.html").read_text(encoding="utf-8")
    assert "Sweep: size" in text and "faster than plain Java" in text
