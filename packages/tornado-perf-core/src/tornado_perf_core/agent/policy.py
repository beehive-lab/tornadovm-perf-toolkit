# SPDX-License-Identifier: Apache-2.0
"""What an agent may run through the agent API.

The agent chooses *what to measure* (goal, devices, sizes, repetitions), not *what to execute*: by
default it can run registered projects (``tornado-perf project create``, a human step) and re-run
sessions recorded on this machine. Programs given by path (``app``) are refused unless the
person who started the server named folders they may come from (``--allow-root``). Every launch
has a time limit, a profile has a launch budget, and only a few run at the same time.
"""
from __future__ import annotations

import json
import os
from dataclasses import asdict, dataclass, field
from pathlib import Path

from .errors import AgentError

# JVM options that load or run other code (agents, native libraries, commands on error, argument files).
DENIED_JVM_PREFIXES = ("-javaagent", "-agentpath", "-agentlib", "-xrun", "-xx:onerror", "-xx:onoutofmemoryerror",
                       "-xbootclasspath", "-djava.system.class.loader", "-djava.security.manager",
                       "--patch-module", "@")


@dataclass
class Policy:
    allow_projects: bool = True  # registered projects
    allow_rerun: bool = True  # sessions recorded on this machine (never ones imported or fetched)
    allowed_roots: list[str] = field(default_factory=list)  # app paths allowed under these folders
    max_run_seconds: float = 900.0  # per launch of the program
    max_launches: int = 60  # per profile: (warm-up + repeat) x devices x values
    max_concurrent: int = 1  # profiles running at the same time (measurements disturb each other)
    max_wait_s: float = 60.0  # longest a single call blocks
    max_output_chars: int = 12_000  # results are trimmed to this size

    @classmethod
    def load(cls, path: str | Path | None = None, **overrides) -> "Policy":
        data: dict = {}
        if path:
            text = Path(path).read_text(encoding="utf-8")
            if str(path).endswith(".toml"):
                try:
                    import tomllib
                except ModuleNotFoundError:  # Python 3.10
                    import tomli as tomllib
                data = tomllib.loads(text)
            else:
                data = json.loads(text)
            data = data.get("agent", data)
        unknown = sorted(set(data) - set(cls.__dataclass_fields__))
        if unknown:
            raise ValueError(f"Unknown policy settings: {', '.join(unknown)}")
        policy = cls(**data)
        for key, value in overrides.items():
            if value is None:
                continue
            if key == "allowed_roots":
                policy.allowed_roots = [*policy.allowed_roots, *value]
            else:
                setattr(policy, key, value)
        policy.allowed_roots = [str(Path(r).expanduser().resolve()) for r in policy.allowed_roots]
        return policy

    def describe(self) -> dict:
        data = asdict(self)
        data["adhoc_programs"] = bool(self.allowed_roots)
        return data

    # --- checks ---------------------------------------------------------------------------------

    def check_app(self, app: dict) -> None:
        """An ad-hoc program (paths given by the agent): every path must be under an allowed root."""
        if not self.allowed_roots:
            raise AgentError("policy-denied", "This server does not run programs given by path.",
                             hint="Use a registered project (tool: projects) or from_session. A person can register "
                                  "the program with `tornado-perf project create PATH`, or start the server with "
                                  "--allow-root FOLDER.")
        cwd = Path(app.get("cwd") or os.getcwd())
        if not cwd.is_absolute():
            cwd = Path(os.getcwd()) / cwd
        paths = [str(cwd)] if app.get("cwd") else []  # relative paths resolve against it
        if app.get("classpath"):
            paths += [p for p in app["classpath"].split(os.pathsep) if p]
        for key in ("jar", "java_file"):
            if app.get(key):
                paths.append(app[key])
        if not (app.get("classpath") or app.get("jar") or app.get("java_file")):
            raise AgentError("invalid-argument", "app needs classpath + main_class, jar, or java_file.")
        for p in paths:
            full = Path(p).expanduser()
            full = (full if full.is_absolute() else cwd / full).resolve()
            if not any(full == Path(r) or Path(r) in full.parents for r in self.allowed_roots):
                raise AgentError("policy-denied", f"{p} is outside the folders this server may run programs from.",
                                 hint="Allowed: " + ", ".join(self.allowed_roots), valid=self.allowed_roots)

    def check_jvm_options(self, options: list[str]) -> None:
        for option in options:
            if option.strip().lower().startswith(DENIED_JVM_PREFIXES):
                raise AgentError("policy-denied", f"The JVM option {option!r} is not allowed through the agent API "
                                                  "(it loads or runs other code).",
                                 hint="Profilers are chosen with goal or tools, not with JVM options.")

    def check_launches(self, launches: int) -> None:
        if launches > self.max_launches:
            raise AgentError("limit-exceeded", f"This profile needs {launches} launches; the limit is "
                                               f"{self.max_launches}.",
                             hint="Use fewer devices, sweep values or repetitions.")
