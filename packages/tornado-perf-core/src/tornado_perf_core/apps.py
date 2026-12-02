# SPDX-License-Identifier: Apache-2.0
"""App recipes: how to profile a specific TornadoVM application (jitLLM, jitNN, ...).

A recipe says how the app starts, how it switches TornadoVM's profiler and bytecode log on (some
launchers override ``JAVA_TOOL_OPTIONS``), where it writes its own metrics, and how to name the
steps of its run (e.g. prefill and decode for an LLM). Recording an app is a trace of that
command, so sessions, findings, baselines and before/after work as for any trace.

Recipes are TOML files: the ones shipped in ``tornado_perf_core/recipes`` and the user's own in
``<data folder>/recipes`` (a file with the same id replaces the shipped one).
"""
from __future__ import annotations

import glob as globlib
import os
import shlex
try:
    import tomllib
except ModuleNotFoundError:  # Python 3.10
    import tomli as tomllib
from dataclasses import dataclass, field
from pathlib import Path

from .discovery import Environment

SHIPPED = Path(__file__).parent / "recipes"
KEEP_FROM_SHELL = {"TORNADOVM_HOME", "JAVA_HOME", "TORNADO_SDK"}


@dataclass
class Setting:
    id: str
    label: str
    kind: str = "text"  # text | int | file | folder
    default: str = ""
    help: str = ""
    candidates: list[str] = field(default_factory=list)  # folder: first existing one is the default
    contains: str = ""  # folder: must contain this file
    glob: list[str] = field(default_factory=list)  # file: choices
    pick: str = "first"  # file: first | smallest | largest


@dataclass
class Depth:
    id: str
    name: str
    description: str = ""
    sources: list[str] = field(default_factory=list)
    app_managed: list[str] = field(default_factory=list)  # switched on by the app's own arguments
    args: list[str] = field(default_factory=list)
    set: dict[str, str] = field(default_factory=dict)  # setting values forced at this depth


@dataclass
class Recipe:
    id: str
    name: str
    description: str = ""
    repository: str = ""
    command: list[str] = field(default_factory=list)
    working_dir: str = ""
    env: dict[str, str] = field(default_factory=dict)
    jvm_options: list[str] = field(default_factory=list)
    metrics: str = ""
    settings: list[Setting] = field(default_factory=list)
    depths: dict[str, Depth] = field(default_factory=dict)
    steps: list[dict] = field(default_factory=list)
    steps_default: dict = field(default_factory=dict)
    source: str = ""  # file it was read from

    @classmethod
    def from_toml(cls, path: Path) -> "Recipe":
        data = tomllib.loads(path.read_text(encoding="utf-8"))
        depths = {k: Depth(id=k, **{f: v for f, v in d.items() if f in Depth.__dataclass_fields__})
                  for k, d in data.get("depths", {}).items()}
        settings = [Setting(**{f: (str(v) if f == "default" else v) for f, v in s.items()
                               if f in Setting.__dataclass_fields__}) for s in data.get("settings", [])]
        known = {f for f in cls.__dataclass_fields__} - {"depths", "settings", "source"}
        return cls(**{k: v for k, v in data.items() if k in known}, settings=settings, depths=depths,
                   source=str(path))

    def to_dict(self, values: dict | None = None) -> dict:
        return {"id": self.id, "name": self.name, "description": self.description, "repository": self.repository,
                "settings": [vars(s) for s in self.settings],
                "depths": [vars(d) for d in self.depths.values()], "source": self.source,
                **({"values": values} if values is not None else {})}


def user_dir(sessions_root: Path) -> Path:
    return sessions_root.parent / "recipes"


def load_recipes(sessions_root: Path | None = None) -> dict[str, Recipe]:
    files = sorted(SHIPPED.glob("*.toml"))
    if sessions_root is not None and user_dir(sessions_root).is_dir():
        files += sorted(user_dir(sessions_root).glob("*.toml"))
    recipes: dict[str, Recipe] = {}
    for path in files:
        recipe = Recipe.from_toml(path)
        recipes[recipe.id] = recipe  # the user's file replaces the shipped one
    return recipes


# -- settings ------------------------------------------------------------------------------------

def _expand(path: str) -> Path:
    return Path(os.path.expanduser(path))


def choices(setting: Setting) -> list[str]:
    """Files a ``file`` setting can choose from (e.g. the models in ~/models), smallest first."""
    found: list[Path] = []
    for pattern in setting.glob:
        found += [Path(p) for p in globlib.glob(os.path.expanduser(pattern))]
    unique = sorted({p.resolve() for p in found if p.is_file()}, key=lambda p: (p.stat().st_size, str(p)))
    return [str(p) for p in unique]


def default_value(setting: Setting) -> str:
    if setting.kind == "folder":
        for cand in setting.candidates:
            path = _expand(cand)
            if path.is_dir() and (not setting.contains or (path / setting.contains).exists()):
                return str(path)
        return ""
    if setting.kind == "file" and setting.glob:
        options = choices(setting)
        if not options:
            return ""
        return options[-1] if setting.pick == "largest" else options[0]
    return setting.default


def resolve(recipe: Recipe, values: dict | None = None) -> dict[str, str]:
    """Setting values: the given ones, else the recipe's defaults (found folders and files)."""
    values = values or {}
    return {s.id: str(values.get(s.id) or default_value(s)) for s in recipe.settings}


def check(recipe: Recipe, values: dict[str, str]) -> list[str]:
    """Problems that stop the app from starting, in words for the user."""
    problems = []
    for s in recipe.settings:
        value = values.get(s.id, "")
        if s.kind in ("folder", "file") and not value:
            where = ", ".join(s.candidates or s.glob)
            problems.append(f"{s.label}: not found{f' (looked in {where})' if where else ''}; choose it.")
        elif s.kind == "folder" and not Path(value).is_dir():
            problems.append(f"{s.label}: {value} is not a folder.")
        elif s.kind == "folder" and s.contains and not (Path(value) / s.contains).exists():
            problems.append(f"{s.label}: {value} has no {s.contains}.")
        elif s.kind == "file" and not Path(value).is_file():
            problems.append(f"{s.label}: {value} does not exist.")
        elif s.kind == "int" and not str(value).isdigit():
            problems.append(f"{s.label}: {value!r} is not a whole number.")
    return problems


# -- the trace to run --------------------------------------------------------------------------

def _fill(template: str, values: dict[str, str]) -> str:
    out = template
    for key, value in values.items():
        out = out.replace("{" + key + "}", value)
    return out


def trace_config(recipe: Recipe, depth_id: str, values: dict | None, env: Environment, name: str = "") -> dict:
    """The trace (see :mod:`trace`) that records the app at this depth. ``{out}`` stays a
    placeholder: the trace replaces it with its output folder."""
    if depth_id not in recipe.depths:
        raise ValueError(f"{recipe.name} has no depth {depth_id!r}; choose one of {', '.join(recipe.depths)}")
    depth = recipe.depths[depth_id]
    resolved = resolve(recipe, values)
    resolved.update({k: str(v) for k, v in depth.set.items()})
    problems = check(recipe, resolved)
    if problems:
        raise ValueError(" ".join(problems))
    subst = {**resolved, "tornado_sdk": env.tornado.sdk or os.environ.get("TORNADOVM_HOME", ""),
             "java_home": env.jdk.home or os.environ.get("JAVA_HOME", "")}
    argv = [_fill(a, subst) for a in recipe.command] + [_fill(a, subst) for a in depth.args]
    # The user's own TORNADOVM_HOME / JAVA_HOME (from their shell) win over what the toolkit
    # detected; everything else in the recipe's env is set as given.
    proc_env = {k: _fill(v, subst) for k, v in recipe.env.items()
                if not (k in KEEP_FROM_SHELL and os.environ.get(k))}
    return {
        "name": name or recipe.name,
        "command": " ".join(shlex.quote(a) for a in argv),
        "argv": argv,
        "working_dir": _fill(recipe.working_dir, subst),
        "env": {k: v for k, v in proc_env.items() if v},
        "sources": list(depth.sources),
        "app_managed": list(depth.app_managed),
        "extra_jvm_options": [_fill(o, subst) for o in recipe.jvm_options],
        "app": recipe.id,
        "app_depth": depth_id,
        "app_values": resolved,
        "project": f"app:{recipe.id}",
        "stop": "exit",
    }
