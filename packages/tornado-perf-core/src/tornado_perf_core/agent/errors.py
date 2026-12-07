# SPDX-License-Identifier: Apache-2.0
"""Errors in words an agent can act on: a stable code, what went wrong, what to do instead, the
valid values when a value was wrong, and, where there is one, the call that fixes it."""
from __future__ import annotations

# code -> retrying the same call later can succeed
CODES = {
    "invalid-argument": False,
    "unknown-tool": False,
    "unknown-target": False,
    "unknown-goal": False,
    "unknown-session": False,
    "unknown-project": False,
    "unknown-finding": False,
    "goal-needs-kind": False,
    "app-missing": False,
    "cannot-run": False,  # e.g. a profiler is not installed or cannot profile this device
    "build-failed": False,
    "policy-denied": False,
    "untrusted-session": False,
    "limit-exceeded": False,
    "busy": True,  # another profile is running
    "not-finished": True,
    "internal": False,
}


class AgentError(Exception):
    def __init__(self, code: str, message: str, hint: str = "", valid: list | None = None,
                 fix: dict | None = None, details: dict | None = None):
        assert code in CODES, code
        super().__init__(message)
        self.code, self.message, self.hint, self.valid, self.fix = code, message, hint, valid, fix
        self.details = details

    def to_dict(self) -> dict:
        data = {"code": self.code, "message": self.message, "retryable": CODES[self.code]}
        if self.hint:
            data["hint"] = self.hint
        if self.valid is not None:
            data["valid"] = self.valid
        if self.fix is not None:
            data["fix"] = self.fix
        if self.details:
            data["details"] = self.details
        return data
