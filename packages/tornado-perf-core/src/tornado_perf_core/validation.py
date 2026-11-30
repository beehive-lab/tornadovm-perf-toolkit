# SPDX-License-Identifier: Apache-2.0
"""Phase 0 validation kit: run every (tool, target) combination the matrix allows on this
machine with a small TornadoVM application and record what actually works.

The resulting report is used to set ``verified = true`` (or fix rules) in matrix.toml.
"""
from __future__ import annotations

import json
import platform
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from .adapters import ADAPTERS
from .compat import evaluate
from .discovery import Environment
from .runner import Runner
from .sessions import COMPLETED, RunConfig, SessionStore

# TornadoVM's bundled examples (verify the class and task names for the installed version).
DEFAULT_APP = RunConfig(
    name="validation", mode="module",
    module="tornado.examples/uk.ac.manchester.tornado.examples.compute.MatrixMultiplication2D",
    app_args=["512"], device_tasks=["s0.t0"], timeout_s=900)

DEVICE_LEVEL = {"nsight-systems", "vtune", "rocprofv3"}


@dataclass
class Check:
    tool: str
    target: str
    expected: str  # matrix status
    verified_in_matrix: bool
    observed: str = "not-run"  # works | no-device-data | fails | skipped | manual
    session: str = ""
    detail: str = ""


@dataclass
class ValidationReport:
    created: str
    machine: dict
    checks: list[Check] = field(default_factory=list)

    def to_dict(self) -> dict:
        return {"created": self.created, "machine": self.machine, "checks": [asdict(c) for c in self.checks]}

    def to_markdown(self) -> str:
        lines = ["# TornadoVM Performance Toolkit — validation report", "",
                 f"Created: {self.created}", ""]
        lines += [f"- **{k}**: {v}" for k, v in self.machine.items()]
        lines += ["", "| Tool | Target | Matrix says | Observed | Matches | Detail |", "|---|---|---|---|---|---|"]
        for c in self.checks:
            match = _agrees(c.expected, c.observed)
            lines.append(f"| {c.tool} | {c.target} | {c.expected}{'' if c.verified_in_matrix else ' (unverified)'} "
                         f"| {c.observed} | {'✅' if match else ('❔' if match is None else '❌')} "
                         f"| {c.detail.replace('|', '/')[:160]} |")
        lines += ["", "Send this file (and validation-report.json) with the matrix update so rules can be marked "
                      "`verified = true` or corrected."]
        return "\n".join(lines) + "\n"


def _agrees(expected: str, observed: str):
    if observed in ("not-run", "skipped", "manual"):
        return None
    if expected == "supported":
        return observed == "works"
    if expected == "partial":
        return observed in ("works", "no-device-data")
    return observed == "fails"


def validate(env: Environment, store: SessionStore, config: RunConfig | None = None,
             tools: list[str] | None = None, include_unsupported: bool = False,
             progress=print) -> ValidationReport:
    config = config or DEFAULT_APP
    report = ValidationReport(
        created=datetime.now(timezone.utc).isoformat(timespec="seconds"),
        machine={"os": f"{env.hardware.os} {env.hardware.os_release}", "arch": env.hardware.arch,
                 "cpu": env.hardware.cpu_model, "gpus": ", ".join(g.name for g in env.hardware.gpus) or "none",
                 "tornadovm": f"{env.tornado.version} ({', '.join(env.tornado.backends)})",
                 "jdk": f"{env.jdk.vendor} {env.jdk.version}", "python": platform.python_version(),
                 "tools": ", ".join(f"{t.id} {t.version}".strip() for t in env.tools.values() if t.installed)})
    runner = Runner(store)
    tools = tools or [t for t in ADAPTERS if env.tools.get(t) and env.tools[t].installed]
    for target in env.targets:
        for tool in tools:
            support = evaluate(tool, target, env.hardware.os, env.hardware.cpu_vendor)
            check = Check(tool=tool, target=target.label, expected=support.status,
                          verified_in_matrix=support.verified)
            report.checks.append(check)
            if ADAPTERS[tool].manual_capture:
                check.observed, check.detail = "manual", "Guided capture: validate by hand (docs/VALIDATION.md)."
                continue
            if support.status == "unsupported" and not include_unsupported:
                check.observed, check.detail = "skipped", support.reason
                continue
            progress(f"[validate] {tool} on {target.label} ...")
            try:
                run_tools = [tool] if target.backend == "java" or tool == "tornado-profiler" else \
                    ["tornado-profiler", tool] if not ADAPTERS[tool].wraps else [tool]
                session = runner.start(env, config, target, run_tools, wait=True)
            except ValueError as exc:
                check.observed, check.detail = "fails", str(exc)
                continue
            check.session = session.id
            summary = session.summaries.get(tool, {})
            own_artifacts = [a for a in session.artifacts if a["tool"] == tool]
            if session.status != COMPLETED or not own_artifacts:
                check.observed = "fails"
                check.detail = session.message or "no output produced"
            elif tool in DEVICE_LEVEL and not summary.get("kernels"):
                check.observed, check.detail = "no-device-data", "; ".join(summary.get("notes", []))
            else:
                check.observed = "works"
            progress(f"[validate]   -> {check.observed}")
    return report


def write_report(report: ValidationReport, folder: Path) -> tuple[Path, Path]:
    folder.mkdir(parents=True, exist_ok=True)
    json_path, md_path = folder / "validation-report.json", folder / "validation-report.md"
    json_path.write_text(json.dumps(report.to_dict(), indent=2), encoding="utf-8")
    md_path.write_text(report.to_markdown(), encoding="utf-8")
    return json_path, md_path
