# SPDX-License-Identifier: Apache-2.0
"""App recipes, with a stand-in for jitLLM's launcher."""
import shutil
import stat
import sys
from pathlib import Path

import pytest

from tornado_perf_core.appmetrics import read_metrics_json, steps_analysis
from tornado_perf_core.apps import load_recipes, resolve, trace_config
from tornado_perf_core.discovery import discover
from tornado_perf_core.runner import Runner
from tornado_perf_core.sessions import COMPLETED, SessionStore
from tornado_perf_core.settings import Settings
from tornado_perf_core.trace import TraceConfig, start_trace

DATA = Path(__file__).parent / "data"
pytestmark = pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX launcher script")


@pytest.fixture
def jitllm_home(tmp_path):
    home = tmp_path / "repositories" / "jitLLM"
    home.mkdir(parents=True)
    launcher = home / "jitllm"
    launcher.write_text(f"#!/bin/sh\nexec {sys.executable} {DATA / 'fake_jitllm.py'} \"$@\"\n")
    launcher.chmod(launcher.stat().st_mode | stat.S_IEXEC)
    models = tmp_path / "models"
    models.mkdir()
    (models / "big.gguf").write_bytes(b"x" * 2000)
    (models / "small.gguf").write_bytes(b"x" * 10)
    return home, models


@pytest.fixture
def env(monkeypatch):
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    return discover(Settings())


def test_recipe_defaults_find_folder_and_smallest_model(jitllm_home, monkeypatch, tmp_path):
    monkeypatch.setenv("HOME", str(tmp_path))
    recipe = load_recipes()["jitllm"]
    values = resolve(recipe)
    assert values["home"] == str(jitllm_home[0])
    assert values["model"].endswith("small.gguf")  # smallest first: quick runs
    assert values["max_new_tokens"] == "128"


def test_missing_model_is_explained(env, monkeypatch, tmp_path):
    monkeypatch.setenv("HOME", str(tmp_path))
    with pytest.raises(ValueError, match="Model: not found"):
        trace_config(load_recipes()["jitllm"], "overview", {"home": str(tmp_path)}, env)


def _record(env, store, home, models, depth, tokens="5"):
    cfg = trace_config(load_recipes()["jitllm"], depth, {"home": str(home), "model": str(models / "small.gguf"),
                                                          "max_new_tokens": tokens, "prompt": "one two three"}, env)
    return start_trace(Runner(store), env, TraceConfig.from_dict(cfg), wait=True)


def test_overview_uses_jitllm_switches_and_reads_its_metrics(env, jitllm_home, tmp_path):
    store = SessionStore(tmp_path / "Application Support" / "sessions")
    session = _record(env, store, *jitllm_home, "overview")
    assert session.status == COMPLETED, session.message
    argv = session.passes[0]["command"]
    assert "--profiler" in argv and "{out}" not in " ".join(argv)
    assert "tornado.profiler" not in session.config["jvm_options"][0]  # not injected: the app does it
    assert any(a["tool"] == "tornado-profiler" for a in session.artifacts)
    app = session.summaries["app"]
    rows = {r["metric"]: r for r in app["metrics"]["rows"]}
    assert rows["Decode"]["value"] == 5.0 and rows["Prefill"]["value"] == 120.5
    phases = {p["phase"]: p for p in app["steps"]["phases"]}
    assert phases["prefill"]["steps"] == 1 and phases["decode"]["steps"] == 5
    assert phases["decode"]["first_ns"] == 160_000_000 and phases["decode"]["median_ns"] == 4_000_000
    assert session.project == "app:jitllm"


def test_detailed_collects_coloured_bytecodes_with_few_tokens(env, jitllm_home, tmp_path):
    store = SessionStore(tmp_path / "sessions")
    session = _record(env, store, *jitllm_home, "detailed", tokens="500")
    assert session.status == COMPLETED, session.message
    argv = session.passes[0]["command"]
    assert argv[argv.index("--max-new-tokens") + 1] == "8" and "--print-bytecodes" in argv
    assert any(a["kind"] == "bytecodes" for a in session.artifacts)
    assert session.summaries["app"]["steps"]["phases"][1]["steps"] == 8


def test_steps_split_on_repeated_graphs():
    import pandas as pd
    names = ["a", "b", "c", "a", "b", "c", "a", "b"]
    records = pd.DataFrame({"Task Graph": names, "TOTAL_TASK_GRAPH_TIME": [1.0] * len(names)})
    result = steps_analysis(records, [], {})
    assert [s["graphs"] for s in result["steps"]] == [3, 3, 2]
    assert result["steps"][2]["start_ns"] == 6.0


def test_metrics_with_decimal_commas():
    assert read_metrics_json('noise\n{\n "eval_rate": 12,5000,\n "eval_count": 3\n}')["eval_rate"] == 12.5


def test_cli_app_record(jitllm_home, tmp_path, capsys, monkeypatch):
    import json
    from tornado_perf_core.cli import main
    monkeypatch.setenv("HOME", str(tmp_path))
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}))
    assert main(["--json", "--settings", str(settings), "app", "list"]) == 0
    apps = json.loads(capsys.readouterr().out)["apps"]
    assert apps[0]["id"] == "jitllm" and not apps[0]["problems"]
    assert main(["--json", "--settings", str(settings), "app", "record", "jitllm", "--set", "max_new_tokens=3"]) == 0
    data = json.loads(capsys.readouterr().out)
    assert data["session"]["summaries"]["app"]["steps"]["phases"][1]["steps"] == 3
