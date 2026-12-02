# SPDX-License-Identifier: Apache-2.0
"""Evaluate the compatibility matrix for (tool, target, OS)."""
from __future__ import annotations

try:
    import tomllib
except ModuleNotFoundError:  # Python 3.10
    import tomli as tomllib
from dataclasses import asdict, dataclass
from functools import lru_cache
from importlib import resources
from pathlib import Path

from ..models import Target

STATUSES = ("supported", "partial", "unsupported")
_FILTERS = {"os": "os", "backends": "backend", "vendors": "vendor", "device_types": "device_type",
            "host_vendors": "host_vendor"}


@dataclass
class Support:
    status: str
    captures: str = ""
    reason: str = ""
    verified: bool = False

    def to_dict(self) -> dict:
        return asdict(self)


def _read(name: str, path: str | Path | None) -> dict:
    if path:
        return tomllib.loads(Path(path).read_text(encoding="utf-8"))
    return tomllib.loads(resources.files(__package__).joinpath(name).read_text(encoding="utf-8"))


@lru_cache(maxsize=4)
def load_rules(path: str | None = None) -> tuple[dict, ...]:
    rules = tuple(_read("matrix.toml", path).get("rule", []))
    for i, rule in enumerate(rules):
        if rule.get("status") not in STATUSES or "tool" not in rule:
            raise ValueError(f"matrix rule {i} is invalid: {rule}")
    return rules


@lru_cache(maxsize=4)
def _help(path: str | None = None) -> dict:
    return _read("install_help.toml", path)


def install_help(tool_id: str, os_name: str | None = None) -> dict:
    entry = dict(_help().get(tool_id, {}))
    entry.setdefault("url", "")
    entry.setdefault("steps", [])
    return entry


def _matches(rule: dict, values: dict) -> bool:
    for key, attr in _FILTERS.items():
        allowed = rule.get(key)
        if allowed in (None, "*") or "*" in allowed:
            continue
        if values[attr] not in allowed:
            return False
    return True


def evaluate(tool_id: str, target: Target, os_name: str, host_vendor: str = "other",
             rules_path: str | None = None) -> Support:
    values = {"os": os_name, "backend": target.backend, "vendor": target.vendor,
              "device_type": target.device_type, "host_vendor": host_vendor}
    for rule in load_rules(rules_path):
        if rule["tool"] == tool_id and _matches(rule, values):
            return Support(status=rule["status"], captures=rule.get("captures", ""), reason=rule.get("reason", ""),
                           verified=bool(rule.get("verified", False)))
    return Support(status="unsupported", reason="No compatibility rule for this combination.")
