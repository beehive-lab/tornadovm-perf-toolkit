# SPDX-License-Identifier: Apache-2.0
"""What an agent may run through the agent API.

The agent chooses *what to measure* (goal, devices, sizes, repetitions), not *what to execute*: it
can run registered projects (``tornado-perf project create``, a human step), re-run sessions
recorded on this machine, and run Java programs given by path (``app``) from the folder the server
was started in (or the folders named with ``--allow-root``). ``--projects-only`` turns programs
given by path off. Every launch has a time limit and a profile has a launch budget.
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
    projects_only: bool = False  # no programs given by path at all
    allow_apps: bool = True  # app recipes (tornado-perf app): their own commands, settings checked
    remote_hosts: list[str] = field(default_factory=list)  # ssh destinations the agent may run on
    allow_attach: bool = True  # record running JVMs of this user with JFR (it loads no code into them)
    attach_agents: bool = False  # also async-profiler, which loads a native agent into the JVM
    max_run_seconds: float = 900.0  # per launch of the program
    max_launches: int = 60  # per profile: (warm-up + repeat) x devices x values
    max_wait_s: float = 60.0  # longest a single call blocks (a build is not counted)
    max_build_seconds: float = 900.0  # a project's build before a run (build: true)
    max_output_chars: int = 12_000  # results are trimmed to this size

    @classmethod
    def load(cls, path: str | Path | None = None, default_root: str | None = None, **overrides) -> "Policy":
        """Settings from ``path`` (TOML or JSON), then ``overrides``. Without any allowed folder,
        ``default_root`` (the server's working folder) is allowed, unless ``projects_only``."""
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
            if key in ("allowed_roots", "remote_hosts"):
                setattr(policy, key, [*getattr(policy, key), *value])
            else:
                setattr(policy, key, value)
        if not policy.allowed_roots and default_root:
            policy.allowed_roots = [default_root]
        if policy.projects_only:
            policy.allowed_roots = []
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
            raise AgentError("policy-denied", "This server does not run programs given by path (--projects-only).",
                             hint="Use a registered project (tool: projects) or from_session. A person can register "
                                  "the program with `tornado-perf project create PATH`.")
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
            self.check_path(p, cwd)

    def check_path(self, path: str, cwd: Path | None = None) -> None:
        """A path under one of the allowed folders."""
        full = Path(path).expanduser()
        full = (full if full.is_absolute() else (cwd or Path(os.getcwd())) / full).resolve()
        if not any(full == Path(r) or Path(r) in full.parents for r in self.allowed_roots):
            raise AgentError("policy-denied", f"{path} is outside the folders this server may run programs from.",
                             hint="Allowed: " + (", ".join(self.allowed_roots) or "none (--projects-only)"),
                             valid=self.allowed_roots)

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
