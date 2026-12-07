# SPDX-License-Identifier: Apache-2.0
"""Structured code hints for findings that map onto TornadoVM API calls: where in the program's
Java sources the change goes (file, line, the line as it is) and what to write instead. The agent
still makes the edit and verifies it with a re-run; the hints only save it the search and pin the
API names. Sources are searched under the project's folder (or the program's working folder)."""
from __future__ import annotations

import os
import re
from pathlib import Path

SKIP_DIRS = {".git", "target", "build", "out", ".gradle", ".idea", "node_modules", ".mvn"}
MAX_FILES, MAX_BYTES = 3000, 2_000_000

TRANSFER_IN = re.compile(r"transferToDevice\s*\(\s*DataTransferMode\.EVERY_EXECUTION")
TRANSFER_OUT = re.compile(r"transferToHost\s*\(\s*DataTransferMode\.EVERY_EXECUTION")
NEW_PLAN = re.compile(r"new\s+TornadoExecutionPlan\s*\(")
NEW_GRAPH = re.compile(r"new\s+TaskGraph\s*\(")
LOOP = re.compile(r"^\s*(for|while)\s*\(|\.forEach\s*\(")
DOUBLE = re.compile(r"\bDoubleArray\b|\bdouble\b")
WORKER_GRID = re.compile(r"new\s+WorkerGrid[123]D\s*\(")
LOCAL_WORK = re.compile(r"\.setLocalWork\s*\(")


def java_files(roots: list[Path]):
    count = 0
    for root in roots:
        for folder, dirs, files in os.walk(root):
            dirs[:] = [d for d in dirs if d not in SKIP_DIRS and not d.startswith(".")]
            for name in files:
                if name.endswith(".java"):
                    path = Path(folder) / name
                    try:
                        if path.stat().st_size > MAX_BYTES:
                            continue
                    except OSError:
                        continue
                    count += 1
                    if count > MAX_FILES:
                        return
                    yield path


def _lines(path: Path) -> list[str]:
    try:
        return path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return []


def _edit(path: Path, root: Path, number: int, line: str, suggested: str, when: str) -> dict:
    try:
        shown = str(path.relative_to(root))
    except ValueError:
        shown = str(path)
    return {"file": shown, "path": str(path), "line": number, "current": line.strip(), "suggested": suggested.strip(),
            "when": when}


def _method_location(files: dict[Path, list[str]], method: str) -> dict | None:
    """Where ``pkg.Class.method`` is declared."""
    if "." not in method:
        return None
    cls, name = method.rsplit(".", 1)
    simple = cls.rsplit(".", 1)[-1].split("$")[0]
    decl = re.compile(r"\b(static\s+)?[\w<>\[\], ]+\s+" + re.escape(name) + r"\s*\(")
    for path, lines in files.items():
        if path.stem != simple:
            continue
        for i, line in enumerate(lines, 1):
            if decl.search(line) and not line.strip().startswith(("//", "*", "return ")) and ";" not in line.split(
                    "(")[0]:
                return {"method": method, "path": str(path), "line": i}
    return None


def code_hints(finding: dict, roots: list[Path]) -> dict:
    """{"edits": [...], "kernels": [...], "searched": [...]} for one finding (a dict of the advice)."""
    roots = [Path(r) for r in roots if r and Path(r).is_dir()]
    if not roots:
        return {"edits": [], "kernels": [], "searched": [],
                "note": "No source folder known: register the program as a project (its folder is searched)."}
    files = {p: _lines(p) for p in java_files(roots)}
    root_of = {p: next((r for r in roots if r in p.parents), roots[0]) for p in files}
    edits: list[dict] = []
    fid = finding.get("id")

    def scan(pattern, make, when):
        for path, lines in files.items():
            for i, line in enumerate(lines, 1):
                if pattern.search(line):
                    edits.append(_edit(path, root_of[path], i, line, make(line), when))

    if fid in ("transfers-dominate", "repeated-transfers"):
        scan(TRANSFER_IN, lambda s: s.replace("EVERY_EXECUTION", "FIRST_EXECUTION"),
             "for inputs the program does not change between executions of the plan")
        scan(TRANSFER_OUT, lambda s: s.replace("EVERY_EXECUTION", "UNDER_DEMAND"),
             "for results the host reads only after the last execution; then call "
             "executionResult.transferToHost(...) where it needs them")
    elif fid == "first-run-cost":
        scan(NEW_PLAN, lambda s: s.rstrip() + "\n" + _indent(s) + "plan.withPreCompilation(); // compile before timing",
             "compile the kernels before the timed executions (or execute once as a warm-up)")
    elif fid == "plan-rebuilt":
        for path, lines in files.items():
            for i, line in enumerate(lines, 1):
                if NEW_PLAN.search(line) or NEW_GRAPH.search(line):
                    in_loop = any(LOOP.search(x) for x in lines[max(0, i - 15):i - 1])
                    edits.append(_edit(path, root_of[path], i, line,
                                       "// create the task graph and the execution plan once, before the loop, and "
                                       "call plan.execute() in the loop",
                                       "inside a loop" if in_loop else "if this runs more than once"))
    elif fid == "wrong-default-device":
        m = re.search(r"getDevice\((\d+),\s*(\d+)\)", finding.get("snippet") or "")
        driver, device = (m.group(1), m.group(2)) if m else ("<driver>", "<device>")
        scan(NEW_PLAN, lambda s: s.rstrip() + "\n" + _indent(s)
             + f"plan.withDevice(TornadoExecutionPlan.getDevice({driver}, {device}));",
             "to run on the fastest device of the comparison")
    elif fid in ("low-occupancy", "device-idle"):
        scan(LOCAL_WORK, lambda s: re.sub(r"setLocalWork\s*\([^)]*\)", "setLocalWork(wg, 1, 1)", s),
             "with wg from the program's arguments, to sweep it (start_profile kind sweep, sweep.param wg)")
        if not edits:
            scan(WORKER_GRID, lambda s: s.rstrip() + "\n" + _indent(s) + "grid.setLocalWork(wg, 1, 1); // wg: a program "
                                                                       "argument, swept by the toolkit",
                 "set the local work size explicitly, to sweep it")
        if not edits:
            scan(NEW_PLAN, lambda s: _indent(s) + "WorkerGrid grid = new WorkerGrid1D(n); // n: the global size\n"
                 + _indent(s) + "grid.setLocalWork(wg, 1, 1); // wg: a program argument, swept by the toolkit\n"
                 + s.rstrip() + "\n" + _indent(s) + 'plan.withGridScheduler(new GridScheduler("graph.task", grid));',
                 "TornadoVM chooses the work-group size by default; set it to tune occupancy (use the task's "
                 "graph.task name)")
    elif fid == "fp64-on-gpu":
        for t in finding.get("tasks") or []:
            loc = _method_location(files, t.get("method") or "")
            if not loc:
                continue
            lines = files[Path(loc["path"])]
            end = min(len(lines), loc["line"] + 60)
            for i in range(loc["line"], end + 1):
                line = lines[i - 1]
                if DOUBLE.search(line):
                    path = Path(loc["path"])
                    edits.append(_edit(path, root_of[path], i, line,
                                       re.sub(r"\bdouble\b", "float", line.replace("DoubleArray", "FloatArray")),
                                       "if single precision is accurate enough for the results"))
    kernels = [loc for t in finding.get("tasks") or [] if (loc := _method_location(files, t.get("method") or ""))]
    for k in kernels:
        path = Path(k["path"])
        k["file"] = str(path.relative_to(root_of[path])) if root_of[path] in path.parents else str(path)
    out = {"edits": edits[:20], "kernels": kernels, "searched": [str(r) for r in roots], "files": len(files)}
    if not edits and fid in ("transfers-dominate", "repeated-transfers", "first-run-cost", "plan-rebuilt",
                             "wrong-default-device", "fp64-on-gpu", "low-occupancy", "device-idle"):
        out["note"] = "No matching code found in the sources; use the snippet in the finding."
    return out


def _indent(line: str) -> str:
    return line[: len(line) - len(line.lstrip())]
