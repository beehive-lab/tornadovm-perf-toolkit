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
FOR_LOOP = re.compile(r"\bfor\s*\(\s*(int|long)\s+\w+\s*=")
# what TornadoVM compiles in a kernel's parameters: primitives, primitive arrays and its own types
TORNADO_TYPE = re.compile(r"^(final\s+)?((byte|short|char|int|long|float|double|boolean)(\s*\[\s*\])*|"
                          r"(Byte|Short|Char|Int|Long|Float|Double|HalfFloat)Array|Vector\w+|Matrix\w+|Tensor\w*|"
                          r"(Float|Int|Double|Half|Short|Byte)\d+|KernelContext|String)$")
PARALLEL_FINDINGS = ("low-occupancy", "device-idle", "java-faster")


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


def _method_body(lines: list[str], start: int) -> list[tuple[int, str]]:
    """The lines of the method declared at ``start`` (1-based), by counting braces."""
    out, depth, opened = [], 0, False
    for i in range(start - 1, min(len(lines), start + 400)):
        line = re.sub(r'"(\\.|[^"\\])*"|//.*$', "", lines[i])
        out.append((i + 1, lines[i]))
        depth += line.count("{") - line.count("}")
        opened = opened or "{" in line
        if opened and depth <= 0:
            break
    return out


def _parameters(body: list[tuple[int, str]]) -> list[tuple[int, str, str]]:
    """(line, type, name) of the method's parameters."""
    text, owner = "", []
    for number, line in body:
        text += line + " "
        owner += [number] * (len(line) + 1)
        if ")" in line:
            break
    start, end = text.find("("), text.find(")")
    if start < 0 or end < start:
        return []
    out, pos = [], start + 1
    for part in re.split(r",(?![^<]*>)", text[start + 1:end]):
        words = re.sub(r"@\w+(\([^)]*\))?", "", part).strip()
        if words and " " in words:
            kind, name = words.rsplit(" ", 1)
            out.append((owner[pos] if pos < len(owner) else body[0][0], kind.strip(), name.strip()))
        pos += len(part) + 1
    return out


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
        body = _method_body(files[path], k["line"])
        text = "\n".join(x for _, x in body)
        if fid in PARALLEL_FINDINGS and "@Parallel" not in text and "KernelContext" not in text:
            loop = next(((n, x) for n, x in body if FOR_LOOP.search(x)), None)
            if loop:  # no parallel loop: the kernel runs as one GPU thread
                edits.insert(0, _edit(path, root_of[path], loop[0], loop[1],
                                      re.sub(r"for\s*\(\s*(int|long)\b", r"for (@Parallel \1", loop[1], count=1),
                                      "the kernel has no @Parallel loop, so it runs as one thread; mark the loop "
                                      "whose iterations are independent (each writes its own elements)"))
        if fid == "kernel-bound" and "KernelContext" not in text:
            edits.append(_edit(path, root_of[path], k["line"], files[path][k["line"] - 1],
                               "// rewrite with KernelContext: tiles of the inputs in local memory, reused by the "
                               "work-group (see the finding's snippet); launch it with a WorkerGrid2D and setLocalWork",
                               "the kernel reads every input element from global memory each time it uses it"))
        elif fid == "kernel-bound" and "simdgroup" in text.lower():
            edits.append(_edit(path, root_of[path], k["line"], files[path][k["line"] - 1],
                               "// already tiled, with matrix operations: more accumulator tiles per thread group, a "
                               "deeper step through the shared dimension per tile; sweep the tile and work-group size",
                               "the kernel already uses KernelContext and the device's matrix units; the next gains "
                               "come from more work per loaded value"))
        elif fid == "kernel-bound":
            edits.append(_edit(path, root_of[path], k["line"], files[path][k["line"] - 1],
                               "// already tiled: compute a block of outputs per thread (registers), a deeper step "
                               "through the shared dimension per tile, or the device's matrix operations "
                               "(KernelContext simdgroup on Metal); sweep the tile and work-group size",
                               "the kernel already uses KernelContext; the next gains come from more work per "
                               "loaded value"))
        if fid == "not-accelerated":
            for number, kind, name in _parameters(body):
                if not TORNADO_TYPE.match(kind):
                    edits.append(_edit(path, root_of[path], number, files[path][number - 1],
                                       f"// {name}: a {kind} cannot go to the device: use FloatArray/IntArray/..., "
                                       "VectorFloat3/Matrix2DFloat, or one primitive array per field",
                                       "TornadoVM compiles primitive arrays and its own types, not arrays of objects "
                                       "or collections"))
    for k in kernels:
        path = Path(k["path"])
        k["file"] = str(path.relative_to(root_of[path])) if root_of[path] in path.parents else str(path)
    out = {"edits": edits[:20], "kernels": kernels, "searched": [str(r) for r in roots], "files": len(files)}
    if not edits and fid in ("transfers-dominate", "repeated-transfers", "first-run-cost", "plan-rebuilt",
                             "wrong-default-device", "fp64-on-gpu", "low-occupancy", "device-idle", "java-faster",
                             "not-accelerated", "kernel-bound"):
        out["note"] = "No matching code found in the sources; use the snippet in the finding."
    return out


def _indent(line: str) -> str:
    return line[: len(line) - len(line.lstrip())]
