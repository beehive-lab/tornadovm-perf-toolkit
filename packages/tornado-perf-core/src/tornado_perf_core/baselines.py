# SPDX-License-Identifier: Apache-2.0
"""Baselines: a session pinned as the reference for its project (or trace name) and device.
Before/after, the HTML report and ``tornado-perf gate`` compare against the baseline when one is
set, otherwise against the previous run (like Nsight Compute baselines)."""
from __future__ import annotations

import json

from .projects import previous_run
from .sessions import Session, SessionStore

FILE = "baselines.json"


def _key(session: Session) -> str:
    return f"{session.project or session.name}|{session.target.get('key', '')}"


def _load(store: SessionStore) -> dict:
    try:
        return json.loads((store.root / FILE).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}


def _save(store: SessionStore, data: dict) -> None:
    (store.root / FILE).write_text(json.dumps(data, indent=2), encoding="utf-8")


def set_baseline(store: SessionStore, session_id: str) -> Session:
    session = store.get(session_id)
    if session.kind not in ("run", "trace") or session.status != "completed":
        raise ValueError("Only completed runs and traces can be baselines.")
    data = _load(store)
    data[_key(session)] = session.id
    _save(store, data)
    return session


def clear_baseline(store: SessionStore, session_id: str) -> None:
    session = store.get(session_id)
    data = _load(store)
    if data.get(_key(session)) == session.id:
        del data[_key(session)]
        _save(store, data)


def baseline_for(store: SessionStore, session: Session) -> Session | None:
    sid = _load(store).get(_key(session))
    if not sid or sid == session.id:
        return None
    try:
        return store.get(sid)
    except (OSError, ValueError):
        return None


def is_baseline(store: SessionStore, session: Session) -> bool:
    return _load(store).get(_key(session)) == session.id


def reference_for(store: SessionStore, session: Session) -> tuple[Session | None, str]:
    """What to compare a session with: its baseline, else the previous run. Returns (session, kind)."""
    base = baseline_for(store, session)
    if base:
        return base, "baseline"
    prev = previous_run(store, session)
    return (prev, "previous") if prev else (None, "")
