# SPDX-License-Identifier: Apache-2.0
"""Names on disk: slugs for ids and the rule for ids read back from files.

Ids end up as file and folder names, and some come from files others can send (session zips,
GPU servers), so one rule decides what is accepted: a letter or digit first (never '.', '..' or
a hidden name), then letters, digits, '.', '_' and '-'.
"""
from __future__ import annotations

import re

SAFE_ID = re.compile(r"\w[\w.-]{0,199}")


def slug(text: str, default: str, limit: int | None = 40) -> str:
    """'My MatMul (GPU)' -> 'my-matmul-gpu'."""
    out = re.sub(r"[^a-z0-9]+", "-", (text or "").lower()).strip("-")
    return (out[:limit] if limit else out).strip("-") or default


def check_id(value: str, what: str = "id") -> str:
    if not isinstance(value, str) or not SAFE_ID.fullmatch(value):
        raise ValueError(f"invalid {what}: {value!r}")
    return value
