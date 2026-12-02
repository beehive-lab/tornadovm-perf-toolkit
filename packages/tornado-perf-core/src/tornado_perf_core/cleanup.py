# SPDX-License-Identifier: Apache-2.0
"""Delete sessions in bulk: chosen ones, failed and cancelled ones, or old ones.

``plan`` says what would go and what stays (and why); ``apply`` deletes. Sessions picked by
name are deleted as asked. Sessions picked by a rule (failed, older than) are kept when they are
a pinned baseline, still running, or part of a comparison or sweep that stays. Deleting a
comparison or sweep deletes its runs too.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

from . import baselines
from .sessions import CANCELLED, FAILED, PENDING, RUNNING, Session, SessionStore

ENDED_BADLY = (FAILED, CANCELLED)


@dataclass
class Plan:
    delete: list[dict] = field(default_factory=list)  # id, name, status, created, bytes, reason
    keep: list[dict] = field(default_factory=list)  # id, name, reason (only sessions a rule picked)

    @property
    def bytes(self) -> int:
        return sum(d["bytes"] for d in self.delete)

    def to_dict(self) -> dict:
        return {"delete": self.delete, "keep": self.keep, "count": len(self.delete), "bytes": self.bytes}


def _size(store: SessionStore, session_id: str) -> int:
    try:
        return sum(p.stat().st_size for p in store.path(session_id).rglob("*") if p.is_file())
    except OSError:
        return 0


def _created(session: Session) -> datetime:
    try:
        stamp = datetime.fromisoformat(session.created)
    except ValueError:
        return datetime.now(timezone.utc)
    return stamp if stamp.tzinfo else stamp.replace(tzinfo=timezone.utc)


def plan(store: SessionStore, ids: list[str] | tuple = (), failed: bool = False,
         older_than_days: float | None = None, running: set[str] | frozenset = frozenset(),
         now: datetime | None = None) -> Plan:
    """What deleting would do. ``running``: ids of sessions in progress (in this process)."""
    now = now or datetime.now(timezone.utc)
    sessions = {s.id: s for s in store.list()}
    unknown = [i for i in ids if i not in sessions]
    if unknown:
        raise ValueError(f"No such session: {', '.join(unknown)}")
    busy = set(running) | {s.id for s in sessions.values() if s.status in (RUNNING, PENDING)}

    reasons: dict[str, str] = {}
    for sid in ids:
        reasons[sid] = "chosen"
    picked_by_rule: dict[str, str] = {}
    for s in sessions.values():
        if failed and s.status in ENDED_BADLY:
            picked_by_rule.setdefault(s.id, s.status)
        if older_than_days is not None and now - _created(s) > timedelta(days=older_than_days):
            picked_by_rule.setdefault(s.id, f"older than {older_than_days:g} days")

    out = Plan()
    for sid, why in picked_by_rule.items():
        if sid in reasons:
            continue
        s = sessions[sid]
        if sid in busy:
            out.keep.append({"id": sid, "name": s.name, "reason": "still running"})
        elif baselines.is_baseline(store, s):
            out.keep.append({"id": sid, "name": s.name, "reason": "pinned as a baseline"})
        elif s.parent and s.parent in sessions and s.parent not in reasons and s.parent not in picked_by_rule:
            out.keep.append({"id": sid, "name": s.name, "reason": f"part of {sessions[s.parent].name}, which stays"})
        else:
            reasons[sid] = why

    running_chosen = [sid for sid in reasons if sid in busy]
    if running_chosen and any(reasons[sid] == "chosen" for sid in running_chosen):
        raise ValueError("Still running: " + ", ".join(sid for sid in running_chosen if reasons[sid] == "chosen")
                         + ". Stop it first.")

    # a comparison or sweep takes its runs with it
    for sid in list(reasons):
        for child in sessions[sid].children:  # only its real runs: session.json can be crafted
            if child in sessions and child not in reasons and sessions[child].parent == sid:
                reasons[child] = f"part of {sessions[sid].name}"

    for sid, why in reasons.items():
        s = sessions[sid]
        out.delete.append({"id": sid, "name": s.name, "kind": s.kind, "status": s.status, "created": s.created,
                           "bytes": _size(store, sid), "reason": why,
                           "baseline": baselines.is_baseline(store, s)})
    out.delete.sort(key=lambda d: d["created"], reverse=True)
    return out


def apply(store: SessionStore, the_plan: Plan) -> dict:
    """Delete what the plan says; clears their baselines and removes them from groups that stay."""
    gone = {d["id"] for d in the_plan.delete}
    for d in the_plan.delete:
        if d.get("baseline"):
            try:
                baselines.clear_baseline(store, d["id"])
            except (OSError, ValueError):
                pass
    for s in store.list():  # groups that stay forget the runs that go
        if s.id not in gone and any(c in gone for c in s.children):
            s.children = [c for c in s.children if c not in gone]
            store.save(s)
    for sid in gone:
        store.delete(sid)
    return {"deleted": sorted(gone), "count": len(gone), "bytes": the_plan.bytes}


def human_bytes(n: float) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024
    return f"{n:.1f} GB"
