# SPDX-License-Identifier: Apache-2.0
"""Options of the profiling tools (``RunConfig.tool_options``: {tool: {key: value}}), as the command
line (``--tool-option TOOL.KEY=VALUE``) and the agent API (``tool_options``) set them. Each value
goes into a tool's command line or a JVM option string (``settings=...``, ``event=...``), so only
known keys and plain values are accepted: no commas inside JVM options, no paths, no spaces."""
from __future__ import annotations

import re

# tool -> key -> (pattern of the value, what it is)
KNOWN: dict[str, dict[str, tuple[str, str]]] = {
    "nsight-systems": {"trace": (r"[a-z0-9_-]+(,[a-z0-9_-]+)*", "nsys -t, e.g. cuda,nvtx or cuda,nvtx,osrt")},
    "vtune": {"analysis": (r"[a-z0-9-]+", "VTune analysis type, e.g. hotspots, gpu-hotspots, memory-access")},
    "uprof": {"config": (r"[a-z0-9_-]+", "AMD uProf collect config, e.g. tbp, assess")},
    "jfr": {"settings": (r"[A-Za-z0-9_-]+", "JFR settings name: default or profile")},
    "async-profiler": {"event": (r"[A-Za-z0-9_.:-]+", "async-profiler event, e.g. cpu, wall, alloc, lock")},
}


def valid_options() -> list[str]:
    return [f"{tool}.{key}" for tool, keys in KNOWN.items() for key in keys]


def check_tool_options(options: dict) -> dict:
    """``options`` as {tool: {key: value}} with every key known and every value plain; ValueError
    naming the valid keys otherwise."""
    out: dict[str, dict[str, str]] = {}
    for tool, keys in (options or {}).items():
        if not isinstance(keys, dict):
            raise ValueError(f"Tool options of {tool} must be key/value pairs.")
        for key, value in keys.items():
            known = KNOWN.get(tool, {}).get(key)
            if not known:
                raise ValueError(f"Unknown tool option {tool}.{key}; the options are {', '.join(valid_options())}.")
            text = str(value)
            if not re.fullmatch(known[0], text):
                raise ValueError(f"Tool option {tool}.{key}={text}: expected {known[1]}.")
            out.setdefault(tool, {})[key] = text
    return out


def parse_tool_option(text: str) -> tuple[str, str, str]:
    """``TOOL.KEY=VALUE`` (the command line's --tool-option) -> (tool, key, value)."""
    m = re.fullmatch(r"([a-z0-9-]+)\.([a-z_]+)=(.*)", text.strip())
    if not m:
        raise ValueError(f"--tool-option {text}: write TOOL.KEY=VALUE, e.g. nsight-systems.trace=cuda,nvtx,osrt; "
                         f"the options are {', '.join(valid_options())}.")
    return m.group(1), m.group(2), m.group(3)


def to_arguments(options: dict) -> list[str]:
    """The --tool-option arguments for ``options`` (sorted, as the command line takes them)."""
    return [f"--tool-option={tool}.{key}={value}" for tool in sorted(options or {})
            for key, value in sorted((options or {})[tool].items())]
