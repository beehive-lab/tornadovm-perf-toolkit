# SPDX-License-Identifier: Apache-2.0
import json
from datetime import datetime, timedelta, timezone

import pytest

from tornado_perf_core import baselines
from tornado_perf_core.cleanup import apply, plan
from tornado_perf_core.cli import main
from tornado_perf_core.sessions import CANCELLED, COMPLETED, FAILED, RUNNING, SessionStore


@pytest.fixture
def store(tmp_path):
    return SessionStore(tmp_path / "sessions")


def make(store, name, status=COMPLETED, days_old=0, kind="run", **fields):
    s = store.create(name, kind=kind, status=status, **fields)
    s.created = (datetime.now(timezone.utc) - timedelta(days=days_old)).isoformat()
    (store.path(s.id) / "pass-1").mkdir()
    (store.path(s.id) / "pass-1" / "stdout.log").write_text("x" * 1000)
    store.save(s)
    return s


def ids(p):
    return {d["id"] for d in p.delete}


def test_failed_and_cancelled_are_picked(store):
    ok, bad, stopped = make(store, "ok"), make(store, "bad", FAILED), make(store, "stopped", CANCELLED)
    p = plan(store, failed=True)
    assert ids(p) == {bad.id, stopped.id} and p.bytes >= 2000
    apply(store, p)
    assert [s.id for s in store.list()] == [ok.id]


def test_older_than_keeps_baselines_and_running(store):
    old, new = make(store, "old", days_old=40), make(store, "new", days_old=2)
    pinned = make(store, "pinned", days_old=40, target={"key": "cuda:0:0"})
    baselines.set_baseline(store, pinned.id)
    busy = make(store, "busy", RUNNING, days_old=40)
    p = plan(store, older_than_days=30)
    assert ids(p) == {old.id}
    assert {k["id"]: k["reason"] for k in p.keep} == {pinned.id: "pinned as a baseline", busy.id: "still running"}
    assert new.id not in ids(p)


def test_chosen_baseline_is_deleted_and_cleared(store):
    pinned = make(store, "pinned", target={"key": "cuda:0:0"})
    baselines.set_baseline(store, pinned.id)
    later = make(store, "pinned", target={"key": "cuda:0:0"})
    apply(store, plan(store, [pinned.id]))
    assert baselines.baseline_for(store, later) is None and not store.path(pinned.id).exists()


def test_a_group_goes_with_its_runs_and_a_kept_group_keeps_its_runs(store):
    parent = make(store, "cmp", kind="comparison")
    a, b = make(store, "a", FAILED, parent=parent.id), make(store, "b", parent=parent.id)
    parent.children = [a.id, b.id]
    store.save(parent)
    p = plan(store, failed=True)  # a failed run inside a comparison that stays: kept
    assert not p.delete and p.keep[0]["reason"].startswith("part of cmp")
    p = plan(store, [parent.id])
    assert ids(p) == {parent.id, a.id, b.id}
    apply(store, p)
    assert store.list() == []


def test_a_chosen_run_leaves_its_group(store):
    parent = make(store, "cmp", kind="comparison")
    a, b = make(store, "a", parent=parent.id), make(store, "b", parent=parent.id)
    parent.children = [a.id, b.id]
    store.save(parent)
    apply(store, plan(store, [a.id]))
    assert store.get(parent.id).children == [b.id]


def test_running_or_unknown_sessions_cannot_be_chosen(store):
    busy = make(store, "busy", RUNNING)
    with pytest.raises(ValueError, match="Still running"):
        plan(store, [busy.id])
    with pytest.raises(ValueError, match="No such session"):
        plan(store, ["20990101-000000-nope-0000"])


def test_cli_dry_run_then_delete(store, tmp_path, capsys):
    bad, ok = make(store, "bad", FAILED), make(store, "ok", days_old=10)
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(store.root)}))
    base = ["--json", "--settings", str(settings), "sessions", "delete"]
    assert main([*base, "--failed", "--dry-run"]) == 0
    out = json.loads(capsys.readouterr().out)
    assert out["dry_run"] and [d["id"] for d in out["delete"]] == [bad.id]
    assert store.path(bad.id).exists()
    assert main([*base, "--failed"]) == 1  # --json without --yes: refuses
    assert "--yes" in capsys.readouterr().out
    assert main([*base, "--older-than", "1w", "--failed", "--yes"]) == 0
    assert sorted(json.loads(capsys.readouterr().out)["deleted"]) == sorted([bad.id, ok.id])
    assert store.list() == []
