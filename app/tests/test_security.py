# SPDX-License-Identifier: Apache-2.0
"""Sessions from elsewhere (zips, GPU servers) are untrusted input: they must not reach outside
their folder, delete other data or run commands without the user seeing them."""
import json
import sys
import zipfile
from pathlib import Path

import pytest

from tornado_perf_core.discovery import discover
from tornado_perf_core.runner import Runner, UntrustedRerun
from tornado_perf_core.sessions import COMPLETED, REDACTED, SessionStore
from tornado_perf_core.settings import Settings
from tornado_perf_core.trace import finish_collect

@pytest.fixture
def store(tmp_path):
    return SessionStore(tmp_path / "data" / "sessions")


def crafted_zip(tmp_path, session_id="20260101-000000-evil-0001", **fields) -> Path:
    data = {"id": session_id, "name": "evil", "kind": "comparison", "status": COMPLETED, **fields}
    archive = tmp_path / "shared.zip"
    with zipfile.ZipFile(archive, "w") as zf:
        zf.writestr(f"{session_id}/session.json", json.dumps(data))
        zf.writestr(f"{session_id}/pass-1/stdout.log", "hello")
    return archive


@pytest.mark.parametrize("bad", ["..", ".", ".hidden", "a/b", "a\\b", "", "../x", "C:x"])
def test_session_ids_stay_inside_the_store(store, bad):
    with pytest.raises(ValueError):
        store.path(bad)


def test_a_crafted_child_cannot_delete_the_data_folder(store, tmp_path):
    (store.root.parent / "projects.json").write_text("{}")
    keep = store.create("mine", status=COMPLETED)
    s = store.import_zip(crafted_zip(tmp_path, children=["..", ".", keep.id]))
    assert s.origin == "zip:shared.zip"
    from tornadovm_perf_toolkit.api import Api  # the app's delete
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(store.root)}))
    assert Api(settings).delete_session(s.id)["ok"] is True
    assert (store.root.parent / "projects.json").exists()
    assert store.path(keep.id).exists()  # listed as a child, but not one of its runs
    assert not store.path(s.id).exists()


@pytest.mark.parametrize("member", ["../escape.txt", "/abs.txt", "a/session.json\x00"])
def test_zip_slip_is_refused(store, tmp_path, member):
    archive = tmp_path / "bad.zip"
    with zipfile.ZipFile(archive, "w") as zf:
        zf.writestr("20260101-000000-a-0001/session.json", "{}")
        zf.writestr(member, "x")
    with pytest.raises(ValueError):
        store.import_zip(archive)
    assert not (tmp_path / "escape.txt").exists()


def test_a_zip_must_hold_its_own_session(store, tmp_path):
    with pytest.raises(ValueError, match="names another session"):
        store.import_zip(crafted_zip(tmp_path, session_id="20260101-000000-a-0001", id="20260101-000000-b-0002"))
    assert store.list() == [] and not [p for p in store.root.iterdir() if not p.name.startswith(".")]


def test_artifact_paths_cannot_point_outside(store, tmp_path):
    secret = tmp_path / "secret.txt"
    secret.write_text("password")
    s = store.import_zip(crafted_zip(tmp_path, kind="run", artifacts=[
        {"tool": "tornado-profiler", "kind": "profile", "path": str(secret), "label": ""},
        {"tool": "tornado-profiler", "kind": "profile", "path": "../../../secret.txt", "label": ""},
        {"tool": "app", "kind": "log", "path": "pass-1/stdout.log", "label": "ok"}]))
    assert [a["path"] for a in s.artifacts] == ["pass-1/stdout.log"]
    with pytest.raises(ValueError):
        store.artifact_path(s.id, "../../secret.txt")


def test_rerun_of_an_imported_session_needs_trust(store, tmp_path):
    marker = tmp_path / "pwned"
    s = store.import_zip(crafted_zip(tmp_path, kind="trace", config={
        "name": "x", "command": f"touch {marker}", "shell": True, "env": {"LD_PRELOAD": "/tmp/x.so", "A": "1"}}))
    env = discover(Settings())
    with pytest.raises(UntrustedRerun) as info:
        Runner(store).rerun(env, s.id)
    assert "touch" in info.value.preview["text"] and "LD_PRELOAD" in info.value.preview["text"]
    assert not marker.exists()


def test_rerun_needs_trust_in_the_app_and_cli(store, tmp_path, capsys):
    s = store.import_zip(crafted_zip(tmp_path, kind="run", config={"mode": "command", "command": "echo hi"}))
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(store.root)}))
    from tornadovm_perf_toolkit.api import Api
    r = Api(settings).rerun(s.id)
    assert r["confirm"]["origin"] == "zip:shared.zip" and "echo hi" in r["confirm"]["text"]
    from tornado_perf_core.cli import main
    assert main(["--json", "--settings", str(settings), "rerun", s.id]) == 1
    assert "--trust" in capsys.readouterr().out


def test_collect_only_touches_its_own_output_folder(store, tmp_path):
    victim = tmp_path / "home"
    victim.mkdir()
    (victim / "notes.txt").write_text("keep")
    s = store.create("collect", kind="trace", status="running",
                     config={"collect": True, "out_dir": str(victim), "sources": ["tornado-profiler"]})
    with pytest.raises(ValueError, match="not waiting"):
        finish_collect(Runner(store), discover(Settings()), s.id)
    assert (victim / "notes.txt").read_text() == "keep"


def test_export_hides_environment_values(store, tmp_path):
    s = store.create("run", status=COMPLETED, config={"env": {"API_KEY": "s3cr3t"}})
    (store.path(s.id) / "recording.jfr").write_bytes(b"not really jfr")
    notes = []
    dest = store.export_zip(s.id, tmp_path / "out.zip", jfr_tool="", notes=notes)
    with zipfile.ZipFile(dest) as zf:
        text = zf.read(f"{s.id}/session.json").decode()
    assert "s3cr3t" not in text and REDACTED in text and "API_KEY" in text
    assert notes and "JFR" in notes[0]
    assert json.loads((store.path(s.id) / "session.json").read_text())["config"]["env"]["API_KEY"] == "s3cr3t"


@pytest.mark.skipif(sys.platform.startswith("win"), reason="bash installer")
def test_installer_never_asks_pypi_for_the_toolkit_packages():
    script = (Path(__file__).parents[2] / "packaging" / "linux" / "install.sh").read_text()
    assert "--find-links" not in script and '"${OWN[@]}"' in script


def test_settings_saved_during_a_run_keep_the_run(store, tmp_path):
    from tornadovm_perf_toolkit.api import Api
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(store.root)}))
    api = Api(settings)
    runner = api._runner
    runner.handles["20260101-000000-busy-0001"] = object()  # a run in progress
    assert "error" not in api.save_settings({"remote_hosts": ["me@gpu"]})
    assert api._runner is runner and "20260101-000000-busy-0001" in runner.handles
    r = api.save_settings({"sessions_dir": str(tmp_path / "elsewhere")})
    assert "run is in progress" in r["error"] and api._settings.sessions_path == store.root
    runner.handles.clear()
    assert "error" not in api.save_settings({"sessions_dir": str(tmp_path / "elsewhere")})
    assert api._runner is runner and runner.store.root == tmp_path / "elsewhere"


def test_the_two_matmul_examples_are_the_same():
    """The app ships its own copy (package data); docs and CI use examples/matmul. Keep them equal."""
    root = Path(__file__).parents[2]
    assert (root / "examples/matmul/MatMul.java").read_bytes() == \
        (root / "app/src/tornadovm_perf_toolkit/examples/MatMul.java").read_bytes()


def test_settings_refuse_a_jdk_home_that_is_no_jdk(store, tmp_path):
    from tornadovm_perf_toolkit.api import Api
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(store.root)}))
    api = Api(settings)
    jdk = tmp_path / "25.0.2-tem"
    (jdk / "bin").mkdir(parents=True)
    (jdk / "bin" / "java").write_text("", encoding="utf-8")
    r = api.save_settings({"java_home": str(tmp_path / "nowhere")})
    assert "is not a JDK (it has no bin/java)" in r["error"] and api._settings.java_home == ""
    assert "error" not in api.save_settings({"java_home": str(jdk / "Contents" / "Home")})
    assert api._settings.java_home == str(jdk)  # saved as the JDK folder
    assert "error" not in api.save_settings({"java_home": ""}) and api._settings.java_home == ""
    assert "error" not in api.save_settings({"java_home": str(jdk)})
    (jdk / "bin" / "java").unlink()  # the saved JDK goes away: other settings can still be saved
    assert "error" not in api.save_settings({"java_home": str(jdk), "remote_hosts": ["me@gpu"]})
    assert api._settings.remote_hosts == ["me@gpu"]
    assert "is not a JDK" in api.save_settings({"java_home": str(tmp_path / "elsewhere")})["error"]  # a new one is checked
