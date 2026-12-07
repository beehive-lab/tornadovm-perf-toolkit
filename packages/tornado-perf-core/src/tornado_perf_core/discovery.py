# SPDX-License-Identifier: Apache-2.0
"""Whole-system discovery and the tool availability view (the "System" page)."""
from __future__ import annotations

from dataclasses import asdict, dataclass, field

from .compat import evaluate, install_help
from .env.jdk_probe import JDKInfo, detect_jdk
from .env.os_info import detect_hardware
from .env.tool_probe import BUILTIN, TOOLS
from .env.tool_probe import detect_tools
from .env.tornado_probe import TornadoInstall, detect_tornado
from .models import JAVA_BASELINE, Hardware, Target, ToolStatus
from .settings import Settings

# Card states shown in the UI.
READY, PARTIAL, INCOMPATIBLE, NOT_INSTALLED = "ready", "partial", "incompatible", "not_installed"

TOOL_ORDER = ["tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr", "async-profiler", "nsight-systems", "vtune",
              "uprof", "rgp", "rocprofv3", "perf"]
TOOL_LAYER = {"tornado-profiler": "tornadovm", "tornado-bytecodes": "tornadovm", "tornado-kernels": "tornadovm",
              "jfr": "jvm",
              "async-profiler": "jvm", "nsight-systems": "device", "vtune": "device", "uprof": "device",
              "rgp": "device", "rocprofv3": "device", "perf": "device"}


@dataclass
class Environment:
    hardware: Hardware
    tornado: TornadoInstall
    jdk: JDKInfo
    tools: dict[str, ToolStatus]

    @property
    def targets(self) -> list[Target]:
        """TornadoVM devices plus the plain-Java baseline."""
        return [*self.tornado.targets, JAVA_BASELINE]

    def target(self, key: str) -> Target | None:
        return next((t for t in self.targets if t.key == key), None)

    def to_dict(self) -> dict:
        return {"hardware": asdict(self.hardware), "tornado": self.tornado.to_dict(), "jdk": self.jdk.to_dict(),
                "tools": {k: v.to_dict() for k, v in self.tools.items()},
                "targets": [t.to_dict() for t in self.targets]}


def discover(settings: Settings | None = None) -> Environment:
    settings = settings or Settings()
    hardware = detect_hardware()
    jdk = detect_jdk(settings.java_home or None)
    tornado = detect_tornado(settings.tornado_sdk or None, java_home=jdk.home)  # with the JDK it reports
    tools = detect_tools(hardware.os, jdk, tornado.found, settings.tool_paths)
    return Environment(hardware=hardware, tornado=tornado, jdk=jdk, tools=tools)


@dataclass
class ToolCard:
    id: str
    name: str
    layer: str
    state: str
    status: ToolStatus
    targets: list[dict] = field(default_factory=list)  # per target: key, label, support
    install: dict = field(default_factory=dict)
    summary: str = ""

    def to_dict(self) -> dict:
        return {"id": self.id, "name": self.name, "layer": self.layer, "state": self.state,
                "status": self.status.to_dict(), "targets": self.targets, "install": self.install,
                "summary": self.summary}


def availability(env: Environment) -> list[ToolCard]:
    """One card per tool: ready / partial / incompatible / not installed, with per-target reasons."""
    names = {t.id: t.name for t in TOOLS} | BUILTIN
    cards = []
    for tool_id in TOOL_ORDER:
        status = env.tools.get(tool_id) or ToolStatus(id=tool_id, name=names.get(tool_id, tool_id), installed=False)
        per_target = []
        for target in env.targets:
            support = evaluate(tool_id, target, env.hardware.os, env.hardware.cpu_vendor)
            per_target.append({"key": target.key, "label": target.label, "support": support.to_dict()})
        statuses = {t["support"]["status"] for t in per_target if t["key"] != JAVA_BASELINE.key} or \
            {t["support"]["status"] for t in per_target}
        if not status.installed:
            state = NOT_INSTALLED
        elif "supported" in statuses:
            state = READY
        elif "partial" in statuses:
            state = PARTIAL
        else:
            state = INCOMPATIBLE
        if state == NOT_INSTALLED:
            summary = "Not installed. " + " ".join(status.notes)
        elif state == INCOMPATIBLE:
            reasons = sorted({t["support"]["reason"] for t in per_target if t["support"]["reason"]})
            summary = reasons[0] if reasons else "Not compatible with any detected device."
        else:
            good = [t["label"] for t in per_target if t["support"]["status"] == "supported"]
            part = [t["label"] for t in per_target if t["support"]["status"] == "partial"]
            if state == PARTIAL:  # say what is partial; the fully supported ones may only be the Java baseline
                summary = ("Partial support: " + ", ".join(part)) if part else "Partial support only."
                summary += ("; full support: " + ", ".join(good)) if good else ""
            else:
                summary = ("Full support: " + ", ".join(good)) if good else "Partial support only."
        cards.append(ToolCard(id=tool_id, name=status.name, layer=TOOL_LAYER[tool_id], state=state, status=status,
                              targets=per_target, install=install_help(tool_id, env.hardware.os), summary=summary))
    return cards
