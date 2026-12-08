# SPDX-License-Identifier: Apache-2.0
"""Optimization advisor: turn the measurements of a session into ranked, explained findings.

Every finding carries its evidence (the numbers that triggered it), the share of time at stake,
an explanation, a concrete fix with a Java snippet, and the affected tasks / Java methods. The
JSON form is the contract for TornadoInsight, including its LLM-assisted code transformation:
``prompt_context`` gives a compact, self-contained description of the problem to hand to a model,
and the toolkit verifies any transformation by re-running and comparing (before/after).

Thresholds live in ``THRESHOLDS`` and can be overridden per call.
"""
from __future__ import annotations

import re
from dataclasses import asdict, dataclass, field
from .sessions import Session, SessionStore

DOCS = "https://tornadovm.readthedocs.io/en/latest/"

THRESHOLDS = {
    "transfer_share": 0.40,  # copy-in + copy-out share of task-graph time
    "dispatch_share": 0.20,
    "tiny_kernel_ns": 20_000,  # average kernel time per execution considered "tiny"
    "small_problem_kernel_share": 0.10,  # kernel share below which the GPU mostly waits
    "kernel_bound_share": 0.80,  # kernel share above which the kernel itself is what to speed up
    "first_to_warm": 5.0,
    "compile_executions_ratio": 0.5,  # compilation seen in more than this share of executions
    "gc_share": 0.10,  # GC time share of wall time
    "candidate_share": 0.10,  # Java profiling: an app method with this share of samples is a candidate
    "noise_cv": 0.10,  # coefficient of variation of repeated runs
    "low_occupancy_pct": 50.0,  # vendor-reported occupancy below this
    "high_idle_pct": 40.0,  # vendor-reported idle / stalled share above this
    "memory_bound_pct": 70.0,  # vendor-reported memory bandwidth / memory-bound share above this
    "energy_gap": 0.15,  # most energy-efficient device saves at least this share vs. the fastest
}

# GPUs with full-rate FP64 (data-centre parts); elsewhere double precision is 1/16-1/64 rate or emulated.
STRONG_FP64 = re.compile(r"\b(A100|H100|H200|B100|B200|V100|P100|GH200|MI\d{2,3}|Tesla|Max \d{4}|Ponte Vecchio)\b", re.I)
DEVICE_KERNEL_TOOLS = ("nsight-systems", "vtune", "rocprofv3")

VENDOR_NAMES = {"nsight-systems": "Nsight Systems", "vtune": "VTune", "rocprofv3": "rocprofv3"}
KERNEL_PROFILER_NOTE = (" A profiler that measures each kernel's occupancy, stalls and memory bandwidth (Nsight Compute "
                        "on NVIDIA GPUs) says which limit the kernel hits; Nsight Systems and rocprofv3's kernel "
                        "trace record only kernel times.")


def _explains_kernel(metric: str) -> bool:
    """A vendor metric that findings 8-10 read: occupancy, idle/stall share, memory bandwidth."""
    low = metric.lower()
    return "occupancy" in low or (any(w in low for w in ("idle", "stall", "bandwidth", "memory bound"))
                                  and "%" in metric)


SEVERITY_ORDER = {"high": 0, "medium": 1, "low": 2, "info": 3}

# TornadoVM messages printed when a task cannot be compiled and runs as plain Java (verify per version).
BAILOUT_RE = re.compile(r"bail(ing)?[ -]?out|falling back to (the )?(sequential|java)|"
                        r"running (the )?sequential (implementation|code)", re.I)


@dataclass
class Finding:
    id: str
    title: str
    severity: str  # high | medium | low | info
    impact_share: float | None  # share of TornadoVM (or wall) time at stake, 0..1
    explanation: str
    fix: str
    evidence: dict = field(default_factory=dict)
    snippet: str = ""
    docs: str = DOCS
    tasks: list[dict] = field(default_factory=list)  # {"task", "method", "device"}
    try_it: dict | None = None  # a configuration change the toolkit can test automatically
    next: dict | None = None  # {"goal", "label"}: the goal to run next with the same target

    def to_dict(self) -> dict:
        data = asdict(self)
        data["prompt_context"] = self.prompt_context()
        return data

    def prompt_context(self) -> str:
        """Compact description for an LLM-assisted code transformation (TornadoInsight)."""
        lines = [f"Performance finding: {self.title}.", self.explanation]
        if self.evidence:
            lines.append("Evidence: " + "; ".join(f"{k} = {_fmt(v)}" for k, v in self.evidence.items()) + ".")
        methods = sorted({t["method"] for t in self.tasks if t.get("method")})
        if methods:
            lines.append("Affected Java methods: " + ", ".join(methods) + ".")
        lines.append("Suggested change: " + self.fix)
        if self.snippet:
            lines.append("Example (TornadoVM API):\n" + self.snippet)
        lines.append("Keep the program's results unchanged; the change will be verified by re-running "
                     "and comparing before/after.")
        return "\n".join(lines)


def _fmt(v) -> str:
    if isinstance(v, float):
        return f"{v:.3g}"
    return str(v)


def _ms(ns: float) -> str:
    return f"{ns / 1e6:,.2f} ms"


def _read_logs(store: SessionStore | None, session: Session) -> str:
    if store is None:
        return ""
    base = store.path(session.id)
    text = []
    for p in sorted(base.glob("pass-*/stdout.log")) + sorted(base.glob("imported/*.log")):
        try:
            text.append(p.read_text(encoding="utf-8", errors="replace")[-2_000_000:])
        except OSError:
            continue
    return "\n".join(text)


def advise(session: Session, store: SessionStore | None = None, siblings: list[Session] | None = None,
           thresholds: dict | None = None) -> list[Finding]:
    """Findings for one run session. ``siblings`` are runs of the same app on other targets."""
    th = {**THRESHOLDS, **(thresholds or {})}
    pulse = session.summaries.get("tornado-profiler", {})
    totals = pulse.get("metrics", {})
    kernels = pulse.get("kernels", [])
    task_refs = [{"task": k["name"], "method": k.get("method", ""), "device": k.get("device", "")} for k in kernels]
    tg_total = totals.get("task_graph_time", 0.0)
    # Shares are computed on steady-state time: the first execution's one-time excess (kernel
    # compilation, first transfers) would otherwise hide where the time goes on every later run.
    fw = pulse.get("first_vs_warm", [])
    first = sum(r.get("first", 0) for r in fw)
    warm = sum(r.get("warm_mean", 0) for r in fw if r.get("executions", 0) > 1)
    excess = max(first - warm, 0.0) if warm > 0 else 0.0
    tg = tg_total - excess if tg_total - excess > 0 else tg_total
    target = session.target or {}
    findings: list[Finding] = []

    # 1. Not running on the accelerator --------------------------------------------------------
    logs = _read_logs(store, session)
    bailouts = [line.strip() for line in logs.splitlines() if BAILOUT_RE.search(line)]
    no_kernels = target.get("backend") not in (None, "", "java") and "tornado-profiler" in session.tools \
        and session.status == "completed" and not kernels
    if bailouts or no_kernels:
        findings.append(Finding(
            id="not-accelerated", title="Code is not running on the accelerator", severity="high", impact_share=1.0,
            explanation="TornadoVM could not compile one or more tasks for the device and executed them as plain "
                        "Java, or the profiler recorded no kernel at all. Every other number is then meaningless.",
            fix="Check the reported reason. Common causes: unsupported Java constructs in the task (objects, "
                "exceptions, recursion, unsupported library calls), or a missing @Parallel annotation. "
                "TornadoInsight's static checks point to the line.",
            evidence={"messages": bailouts[:5] or ["no kernels recorded by the TornadoVM profiler"]},
            tasks=task_refs, docs=DOCS + "programming.html"))

    if tg > 0:
        transfer = totals.get("copy_in_time", 0.0) + totals.get("copy_out_time", 0.0)
        kernel = totals.get("kernel_time", 0.0)
        dispatch = totals.get("dispatch_time", 0.0)
        executions = max(int(pulse.get("executions") or 0), 1)

        # 2. Problem too small for the GPU ----------------------------------------------------------
        if target.get("device_type") == "gpu" and kernel / tg < th["small_problem_kernel_share"] \
                and (transfer + dispatch) > kernel:
            findings.append(Finding(
                id="problem-too-small", title="Problem too small for the GPU", severity="high",
                impact_share=(transfer + dispatch) / tg,
                explanation="The GPU computes for only a small part of the time; the rest is spent moving data and "
                            "launching kernels. At this input size the overheads outweigh the GPU's throughput.",
                fix="Run on the multi-core CPU, give each execution more work (larger inputs or batching several "
                    "items per execution), or keep data on the device across executions.",
                evidence={"kernel share": kernel / tg, "transfer + dispatch share": (transfer + dispatch) / tg,
                          "bytes copied in": totals.get("copy_in_bytes", 0.0), "executions": executions},
                tasks=task_refs,
                try_it={"kind": "compare-devices", "description": "Compare with the multi-core CPU and plain Java"}))

        # 3. Transfers dominate ------------------------------------------------------------------
        if transfer / tg > th["transfer_share"]:
            findings.append(Finding(
                id="transfers-dominate", title="Data transfers dominate", severity="high",
                impact_share=transfer / tg,
                explanation=f"Copying data between host and device takes {transfer / tg:.0%} of the steady-state "
                            f"TornadoVM time ({_ms(transfer)} of {_ms(tg)}, first-run compilation excluded).",
                fix="Copy read-only inputs once with DataTransferMode.FIRST_EXECUTION, copy results back only when "
                    "needed with DataTransferMode.UNDER_DEMAND, and keep intermediate buffers on the device.",
                evidence={"copy-in": _ms(totals.get("copy_in_time", 0.0)),
                          "copy-out": _ms(totals.get("copy_out_time", 0.0)),
                          "share": transfer / tg},
                snippet=("TaskGraph tg = new TaskGraph(\"s0\")\n"
                         "    .transferToDevice(DataTransferMode.FIRST_EXECUTION, a, b) // read-only: copy once\n"
                         "    .task(\"t0\", Kernels::compute, a, b, c)\n"
                         "    .transferToHost(DataTransferMode.UNDER_DEMAND, c);         // copy back on demand\n"
                         "TornadoExecutionResult result = plan.execute();\n"
                         "result.transferToHost(c); // only when the host needs c"),
                tasks=task_refs, docs=DOCS + "programming.html"))

        # 5. First-run compilation cost ------------------------------------------------------------
        if warm > 0 and first / warm > th["first_to_warm"]:
            findings.append(Finding(
                id="first-run-cost", title="First execution is much slower than later ones", severity="medium",
                impact_share=excess / tg_total if tg_total else None,
                explanation=f"The first execution takes {first / warm:.0f}x longer than a warm execution: it includes "
                            "the JIT compilation of the kernels and the first data transfers. This happens in every "
                            "run of the program (each run is a new JVM that compiles again), so re-running, or "
                            "warm-up launches of the whole program, do not change it. With few executions, this "
                            f"one-time cost dominates: here {excess / tg_total:.0%} of the TornadoVM time."
                            if tg_total else "",
                fix="In your program: execute the plan once before you start timing (warm-up), then time only the "
                    "later executions; or execute it more times (e.g. a larger iteration count) so the one-time cost "
                    "is spread out. To see the steady state of this run now: TornadoPulse → First vs warm.",
                evidence={"first execution": _ms(first), "warm execution (mean)": _ms(warm), "ratio": first / warm,
                          "compilation": _ms(totals.get("compile_time", 0.0))},
                snippet=("TornadoExecutionPlan plan = new TornadoExecutionPlan(taskGraph.snapshot());\n"
                         "plan.execute();                       // warm-up: compiles the kernels, not timed\n"
                         "long start = System.nanoTime();\n"
                         "for (int i = 0; i < iterations; i++) {\n"
                         "    plan.execute();                   // steady state\n"
                         "}\n"
                         "long perExecution = (System.nanoTime() - start) / iterations;"),
                tasks=task_refs))

        # 6. Execution plan rebuilt -----------------------------------------------------------------
        compile_execs = int(pulse.get("compile_executions") or 0)
        if executions > 2 and compile_execs / executions > th["compile_executions_ratio"]:
            findings.append(Finding(
                id="plan-rebuilt", title="Kernels are compiled again and again", severity="high",
                impact_share=totals.get("compile_time", 0.0) / tg_total if tg_total else None,
                explanation=f"Compilation time appears in {compile_execs} of {executions} executions. This usually "
                            "means a new TaskGraph or TornadoExecutionPlan is created inside a loop.",
                fix="Create the TaskGraph and the TornadoExecutionPlan once, outside the loop, and call execute() "
                    "repeatedly.",
                evidence={"executions with compilation": compile_execs, "executions": executions,
                          "compilation time": _ms(totals.get("compile_time", 0.0))},
                snippet=("ImmutableTaskGraph itg = taskGraph.snapshot();\n"
                         "try (TornadoExecutionPlan plan = new TornadoExecutionPlan(itg)) {\n"
                         "    for (int i = 0; i < iterations; i++) {\n"
                         "        plan.execute(); // compiled once, executed many times\n"
                         "    }\n"
                         "}"),
                tasks=task_refs, docs=DOCS + "programming.html"))

        # 7. Many tiny kernels / dispatch overhead --------------------------------------------------
        tiny = [k for k in kernels if k.get("time_ns", 0) / executions < th["tiny_kernel_ns"]]
        if dispatch / tg > th["dispatch_share"] or (len(kernels) > 1 and len(tiny) == len(kernels)):
            findings.append(Finding(
                id="dispatch-overhead", title="Many small kernels: launch overhead", severity="medium",
                impact_share=dispatch / tg,
                explanation=f"Launching kernels takes {dispatch / tg:.0%} of the TornadoVM time and "
                            f"{len(tiny)} of {len(kernels)} kernels run for less than "
                            f"{th['tiny_kernel_ns'] / 1000:.0f} µs per execution.",
                fix="Merge small tasks into fewer kernels, or give each kernel more work.",
                evidence={"dispatch share": dispatch / tg, "tiny kernels": [k["name"] for k in tiny][:10]},
                tasks=[t for t in task_refs if t["task"] in {k["name"] for k in tiny}] or task_refs))

        # 7b. The kernel itself takes the time (no vendor kernel profile to say why) ------------------
        # Vendor metrics that explain a kernel (occupancy, stalls, bandwidth) give their own findings (8-10);
        # a vendor profile with kernel times only (Nsight Systems, rocprofv3's kernel trace) does not.
        vendor = any(_explains_kernel(m) for tool in DEVICE_KERNEL_TOOLS
                     for k in session.summaries.get(tool, {}).get("kernels", []) for m in (k.get("metrics") or {}))
        timed = next((tool for tool in DEVICE_KERNEL_TOOLS if session.summaries.get(tool, {}).get("kernels")), "")
        timed_note = (f" {VENDOR_NAMES.get(timed, timed)} recorded the kernel times, not why they are long."
                      if timed else "")
        tiled = bool(session.summaries.get("tornado-kernels", {}).get("local_memory"))
        # Without the generated code (goal quick, breakdown: no tornado-kernels) local memory is not known.
        recorded = "local_memory" in session.summaries.get("tornado-kernels", {})
        matrix = bool(session.summaries.get("tornado-kernels", {}).get("matrix_units"))
        if target.get("device_type") == "gpu" and kernel / tg >= th["kernel_bound_share"] and not vendor and tiled:
            findings.append(Finding(
                id="kernel-bound", title="The kernel itself takes most of the time", severity="medium",
                impact_share=kernel / tg,
                explanation=f"The kernels compute for {kernel / tg:.0%} of the steady-state TornadoVM time "
                            f"({_ms(kernel)} of {_ms(tg)}); transfers, launches and compilation are small. The "
                            "generated kernel already uses local memory (KernelContext)"
                            + (" and the device's matrix units" if matrix else "") + ", so the next gains come "
                            "from how much work each thread does with what it loads." + timed_note,
                fix=("Compute more outputs per thread (e.g. a 2x2 or 4x4 block of results kept in registers; with "
                     "matrix units, more accumulator tiles per thread group) so each value loaded feeds more "
                     "operations; step through more of the shared dimension per tile so there are fewer barriers; "
                     "sweep the tile and work-group size." if matrix else
                     "Compute more outputs per thread (e.g. a 2x2 or 4x4 block of results kept in registers) so "
                     "each value loaded feeds more operations; step through more of the shared dimension per tile "
                     "so there are fewer barriers; use the device's matrix units where TornadoVM exposes them "
                     "(KernelContext simdgroup operations on Metal); sweep the tile and work-group size.")
                    + KERNEL_PROFILER_NOTE,
                evidence={"kernel share": kernel / tg, "kernel time": _ms(kernel), "executions": executions,
                          "local memory": True, "matrix units": matrix,
                          **({"kernel times from": VENDOR_NAMES.get(timed, timed)} if timed else {})},
                snippet=("// Each thread computes a 2x2 block of c: every value read from the tiles\n"
                         "// is used twice as often (row0/row1, col0/col1 from the thread's indices)\n"
                         "float s00 = 0, s01 = 0, s10 = 0, s11 = 0;\n"
                         "for (int k = 0; k < TILE; k++) {\n"
                         "    float a0 = ta[r0 * TILE + k], a1 = ta[r1 * TILE + k];\n"
                         "    float b0 = tb[k * TILE + c0], b1 = tb[k * TILE + c1];\n"
                         "    s00 += a0 * b0; s01 += a0 * b1; s10 += a1 * b0; s11 += a1 * b1;\n"
                         "}"),
                tasks=task_refs, docs=DOCS + "programming.html"))
        elif target.get("device_type") == "gpu" and kernel / tg >= th["kernel_bound_share"] and not vendor:
            findings.append(Finding(
                id="kernel-bound", title="The kernel itself takes most of the time", severity="medium",
                impact_share=kernel / tg,
                explanation=f"The kernels compute for {kernel / tg:.0%} of the steady-state TornadoVM time "
                            f"({_ms(kernel)} of {_ms(tg)}); transfers, launches and compilation are small. A faster "
                            "run now needs a faster kernel: how it uses the device's memory and threads, not how "
                            "the program calls it."
                            + ("" if recorded else " The generated kernel was not recorded in this run, so whether it "
                               "already uses local memory is not known (goal kernels records it).") + timed_note,
                fix=("Reuse data from local (on-chip) memory instead of reading global memory again: tile the "
                     "computation with the KernelContext API." if recorded else
                     "If the kernel does not use local memory yet, reuse data from local (on-chip) memory instead of "
                     "reading global memory again: tile the computation with the KernelContext API. If it already "
                     "does, compute more outputs per thread (e.g. a 2x2 or 4x4 block of results kept in registers) "
                     "and step through more of the shared dimension per tile.")
                    + " Also check that neighbouring threads access neighbouring elements, tune the work-group size, "
                    "and use float instead of double." + KERNEL_PROFILER_NOTE,
                evidence={"kernel share": kernel / tg, "kernel time": _ms(kernel), "executions": executions,
                          **({} if recorded else {"generated kernel": "not recorded"}),
                          **({"kernel times from": VENDOR_NAMES.get(timed, timed)} if timed else {})},
                snippet=("// KernelContext: each work-group copies a TILE x TILE block of a and b into local\n"
                         "// memory once and reuses it TILE times (TILE: a static final int; n a multiple of it)\n"
                         "float[] ta = context.allocateFloatLocalArray(TILE * TILE);\n"
                         "float[] tb = context.allocateFloatLocalArray(TILE * TILE);\n"
                         "int row = context.globalIdx, col = context.globalIdy;\n"
                         "int lr = context.localIdx, lc = context.localIdy;\n"
                         "float sum = 0.0f;\n"
                         "for (int t = 0; t < n; t += TILE) {\n"
                         "    ta[lr * TILE + lc] = a.get(row * n + t + lc);\n"
                         "    tb[lr * TILE + lc] = b.get((t + lr) * n + col);\n"
                         "    context.localBarrier();\n"
                         "    for (int k = 0; k < TILE; k++) {\n"
                         "        sum += ta[lr * TILE + k] * tb[k * TILE + lc];\n"
                         "    }\n"
                         "    context.localBarrier();\n"
                         "}\n"
                         "c.set(row * n + col, sum);"),
                tasks=task_refs, docs=DOCS + "programming.html"))

    # 4. Redundant transfers (bytecode log) ---------------------------------------------------------
    repeated = session.summaries.get("tornado-bytecodes", {}).get("repeated_transfers", [])
    if repeated:
        findings.append(Finding(
            id="repeated-transfers", title="The same data is copied to the device in every execution",
            severity="medium", impact_share=None,
            explanation="These objects are transferred host-to-device every time the task graph runs. If they do "
                        "not change between executions, copying them once is enough.",
            fix="Use DataTransferMode.FIRST_EXECUTION for inputs that do not change, or keep the data on the device "
                "between task graphs (persist on device / consume from device).",
            evidence={"objects": [f"{r['object']} in {r['graph']}: {r['transfers']} transfers" for r in repeated[:5]]},
            tasks=task_refs, docs=DOCS + "programming.html"))

    # 12. Wrong default device / 2. (comparison) ------------------------------------------------------
    timed = [s for s in [session, *(siblings or [])] if s.wall_time_s and s.status == "completed"]
    accel = [s for s in timed if s.target.get("backend") not in ("", "java")]
    if len(accel) > 1:
        best = min(accel, key=lambda s: s.wall_time_s)
        default = next((s for s in accel if s.target.get("is_default")), None)
        if default and best.id != default.id and best.wall_time_s < 0.9 * default.wall_time_s:
            findings.append(Finding(
                id="wrong-default-device", title="The default device is not the fastest", severity="medium",
                impact_share=1 - best.wall_time_s / default.wall_time_s,
                explanation=f"{best.target.get('label')} is {default.wall_time_s / best.wall_time_s:.1f}x faster "
                            f"than the default device {default.target.get('label')}.",
                fix=f"Select device {best.target.get('device_id')} in the execution plan, or pass "
                    f"-D<graph>.<task>.device={best.target.get('device_id')} when launching.",
                evidence={"fastest": f"{best.target.get('label')}: {best.wall_time_s:.3f} s",
                          "default": f"{default.target.get('label')}: {default.wall_time_s:.3f} s"},
                snippet=(f"TornadoDevice device = TornadoExecutionPlan.getDevice("
                         f"{best.target.get('device_id', '0:0').replace(':', ', ')});\n"
                         "plan.withDevice(device);"),
                tasks=task_refs))
    # 16. Energy: the most energy-efficient device is not the fastest -------------------------------
    with_energy = [s for s in accel if s.summaries.get("tornado-profiler", {}).get("metrics", {}).get("energy_j")]
    if len(with_energy) > 1:
        def energy(x):
            return x.summaries["tornado-profiler"]["metrics"]["energy_j"]
        fastest = min(accel, key=lambda x: x.wall_time_s)
        greenest = min(with_energy, key=energy)
        if fastest in with_energy and greenest.id != fastest.id and \
                energy(greenest) < (1 - th["energy_gap"]) * energy(fastest):
            findings.append(Finding(
                id="energy", title="The fastest device is not the most energy-efficient", severity="info",
                impact_share=None,
                explanation=f"{greenest.target.get('label')} uses {energy(greenest):.2f} J against "
                            f"{energy(fastest):.2f} J on the fastest device {fastest.target.get('label')} "
                            "(estimate: the reported power x device time, i.e. kernels, transfers and dispatch; one-time "
                            "compilation excluded).",
                fix="Prefer the energy-efficient device for batch work where time is less critical.",
                evidence={"fastest": f"{fastest.target.get('label')}: {energy(fastest):.2f} J, "
                                     f"{fastest.wall_time_s:.3f} s",
                          "most efficient": f"{greenest.target.get('label')}: {energy(greenest):.2f} J, "
                                            f"{greenest.wall_time_s:.3f} s"}))
    baseline = next((s for s in timed if s.target.get("backend") == "java"), None)
    if baseline and accel and all(s.wall_time_s >= baseline.wall_time_s for s in accel):
        findings.append(Finding(
            id="java-faster", title="Plain Java is faster than every accelerated run", severity="high",
            impact_share=None,
            explanation="No device beats the plain-Java run. Usually the input is too small, the run too short "
                        "(compilation dominates), or transfers dominate.",
            fix="Check the first-run and transfer findings; try larger inputs and measure steady state.",
            evidence={"plain Java": f"{baseline.wall_time_s:.3f} s",
                      "fastest accelerated": f"{min(s.wall_time_s for s in accel):.3f} s"},
            try_it={"kind": "size-sweep", "description": "Sweep input sizes to find the crossover point"}))

    # 11. Double precision on a GPU with weak FP64 ------------------------------------------------
    gen = session.summaries.get("tornado-kernels", {})
    if gen.get("fp64") and target.get("device_type") == "gpu":
        strong = bool(STRONG_FP64.search(target.get("name", "")))
        findings.append(Finding(
            id="fp64-on-gpu", title="Kernels use double precision" + ("" if strong else " on a GPU with slow FP64"),
            severity="info" if strong else "medium", impact_share=None,
            explanation=("This device has full-rate double precision, so doubles are fine if you need them."
                         if strong else
                         "Consumer and integrated GPUs run double-precision arithmetic at a small fraction of the "
                         "single-precision rate (some Intel GPUs emulate it). Kernels using double can be many "
                         "times slower than with float."),
            fix="Use float (FloatArray) or half precision where the accuracy is sufficient; keep double only "
                "where it is required.",
            evidence={"device": target.get("name", ""), "double-precision lines": gen.get("metrics", {})
                      .get("fp64_lines", 0), "examples": gen.get("fp64_examples", [])[:3]},
            snippet=("// before: DoubleArray a, b; double sum\n"
                     "FloatArray a = new FloatArray(n), b = new FloatArray(n);\n"
                     "float sum = 0.0f;"),
            tasks=task_refs))

    # 8-10. Vendor kernel metrics: occupancy, idle/stalls, memory-bound ----------------------------
    for tool in DEVICE_KERNEL_TOOLS:
        dev_kernels = session.summaries.get(tool, {}).get("kernels", [])
        total = sum(k.get("time_ns", 0) for k in dev_kernels) or 1
        for k in dev_kernels[:5]:  # heaviest kernels only
            share = k.get("time_ns", 0) / total
            if share < 0.1:
                continue
            for metric, value in (k.get("metrics") or {}).items():
                low = metric.lower()
                if "occupancy" in low and value < th["low_occupancy_pct"]:
                    findings.append(Finding(
                        id="low-occupancy", title=f"Low occupancy in kernel {k['name']}", severity="medium",
                        impact_share=share,
                        explanation=f"{tool} reports {metric} = {value:.0f}%: the device runs far fewer threads "
                                    "at once than it could, so it cannot hide memory latency.",
                        fix="Expose more parallelism (@Parallel on more loops, larger problems) and tune the "
                            "work-group size with WorkerGrid/GridScheduler; sweep it with a parameter sweep.",
                        evidence={"kernel": k["name"], metric: value, "share of device time": share},
                        snippet=("WorkerGrid grid = new WorkerGrid2D(size, size);\n"
                                 "grid.setLocalWork(16, 16, 1);  // try 8x8, 16x16, 32x8 ...\n"
                                 "GridScheduler scheduler = new GridScheduler(\"s0.t0\", grid);\n"
                                 "plan.withGridScheduler(scheduler);"),
                        tasks=task_refs,
                        try_it={"kind": "parameter-sweep", "description": "Sweep the work-group size"}))
                    break
                if ("idle" in low or "stall" in low) and "%" in metric and value > th["high_idle_pct"]:
                    findings.append(Finding(
                        id="device-idle", title=f"Execution units idle or stalled in {k['name']}", severity="medium",
                        impact_share=share,
                        explanation=f"{tool} reports {metric} = {value:.0f}%. The device spends much of the kernel "
                                    "waiting, usually for memory or because too few threads are active.",
                        fix="Check memory access patterns (contiguous accesses by neighbouring threads) and the "
                            "work-group size; consider local memory for reused data.",
                        evidence={"kernel": k["name"], metric: value, "share of device time": share},
                        tasks=task_refs,
                        try_it={"kind": "parameter-sweep", "description": "Sweep the work-group size"}))
                    break
                if ("bandwidth" in low or "memory bound" in low) and "%" in metric and value > th["memory_bound_pct"]:
                    findings.append(Finding(
                        id="memory-bound", title=f"Kernel {k['name']} is memory-bound", severity="medium",
                        impact_share=share,
                        explanation=f"{tool} reports {metric} = {value:.0f}%: the kernel is limited by memory "
                                    "bandwidth, not computation.",
                        fix="Reuse data from local/shared memory (KernelContext API), improve the data layout "
                            "(struct of arrays), use smaller types (half/float) or vector types.",
                        evidence={"kernel": k["name"], metric: value, "share of device time": share},
                        snippet=("// KernelContext: load a tile into local memory once, reuse it many times\n"
                                 "float[] tile = context.allocateFloatLocalArray(TILE * TILE);"),
                        tasks=task_refs, docs=DOCS + "programming.html"))
                    break

    # 13. Host-side GC -------------------------------------------------------------------------------
    jfr = session.summaries.get("jfr", {}).get("metrics", {})
    gc_ms = jfr.get("gc_time_ms") or 0
    if session.wall_time_s and gc_ms / 1000 > th["gc_share"] * session.wall_time_s:
        findings.append(Finding(
            id="gc-pressure", title="Garbage collection slows the host side", severity="medium",
            impact_share=(gc_ms / 1000) / session.wall_time_s,
            explanation=f"The JVM spends {gc_ms / 1000:.2f} s in garbage collection "
                        f"({jfr.get('gc_count', 0)} collections).",
            fix="Allocate TornadoVM arrays (FloatArray, IntArray, ...) once and reuse them; avoid boxing and "
                "allocation inside the execution loop.",
            evidence={"GC time": f"{gc_ms:.0f} ms", "collections": jfr.get("gc_count", 0),
                      "top host methods": [m["method"] for m in session.summaries.get("jfr", {})
                                           .get("hot_methods", [])[:5]]},
            snippet=("FloatArray input = new FloatArray(size);  // allocate once, off-heap\n"
                     "for (int i = 0; i < iterations; i++) {\n"
                     "    fill(input, i);                         // reuse the same buffer\n"
                     "    plan.execute();\n"
                     "}")))

    # Java profiling: where the plain-Java program spends its time = what to accelerate -------------
    if not session.summaries.get("tornado-profiler", {}).get("metrics"):
        app_methods = session.summaries.get("jfr", {}).get("app_methods") or []
        hot = [m for m in app_methods if m.get("share", 0) >= th["candidate_share"]][:3]
        if hot:
            top = hot[0]
            findings.append(Finding(
                id="acceleration-candidate",
                title=f"Candidate for TornadoVM: {top['method']}",
                severity="medium", impact_share=sum(m["share"] for m in hot),
                explanation="These methods of your code take most of the CPU time: "
                            + "; ".join(f"{m['method']} {m['share']:.0%}" for m in hot)
                            + ". Loops over arrays in them (independent iterations, the same operation per element) "
                              "are what TornadoVM runs on a GPU or on all CPU cores.",
                fix="Move the loop body into a static method over TornadoVM arrays (FloatArray, ...), mark the "
                    "parallel loop with @Parallel, run it in a TaskGraph, then profile the TornadoVM version "
                    "(TornadoVM profiling) and compare with this run.",
                evidence={"hot methods (share of samples)": [f"{m['method']}: {m['share']:.1%}" for m in hot],
                          "samples": session.summaries.get("jfr", {}).get("metrics", {}).get("samples")},
                snippet=("public static void compute(FloatArray in, FloatArray out) {\n"
                         "    for (@Parallel int i = 0; i < in.getSize(); i++) {\n"
                         "        out.set(i, f(in.get(i)));       // the body of the hot loop\n"
                         "    }\n"
                         "}\n"
                         "TaskGraph tg = new TaskGraph(\"s0\")\n"
                         "    .transferToDevice(DataTransferMode.FIRST_EXECUTION, in)\n"
                         "    .task(\"t0\", MyApp::compute, in, out)\n"
                         "    .transferToHost(DataTransferMode.EVERY_EXECUTION, out);"),
                tasks=[{"task": "", "method": m["method"], "device": "JVM"} for m in hot],
                docs=DOCS + "programming.html"))

    # Attach: recording mostly idle -----------------------------------------------------------------
    jfr_metrics = session.summaries.get("jfr", {}).get("metrics", {})
    idle_share = jfr_metrics.get("idle_share")
    if session.kind == "attach" and idle_share is not None and idle_share > 0.9:
        findings.append(Finding(
            id="idle-recording", title="The JVM was mostly idle during the recording", severity="info",
            impact_share=None,
            explanation=f"{idle_share:.0%} of the samples are threads waiting (for connections, locks or "
                        "sleep). There was little work to measure.",
            fix="Send the application work while recording (for a server: requests in a loop), or record "
                "for longer during a busy period.",
            evidence={"samples": jfr_metrics.get("samples"), "idle share": idle_share}))
    if session.kind == "attach" and jfr_metrics and not jfr_metrics.get("gc_count"):
        findings.append(Finding(
            id="no-gc", title="No garbage collection during the recording", severity="info", impact_share=None,
            explanation="The heap was not under pressure. TornadoVM arrays (FloatArray, ...) and model data live "
                        "off the Java heap, so accelerated applications often allocate little on the heap.",
            fix="Nothing to do.", evidence={"GC count": 0}))

    # 15. Noisy measurements ---------------------------------------------------------------------------
    cv = session.wall_time_cv
    if cv is not None and cv > th["noise_cv"]:
        findings.append(Finding(
            id="noisy", title="Measurements vary a lot between runs", severity="low", impact_share=None,
            explanation=f"Wall time varies by {cv:.0%} between repetitions, so small improvements cannot be "
                        "distinguished from noise.",
            fix="Use more repetitions and warm-up launches, close other GPU users, and check power/thermal settings.",
            evidence={"coefficient of variation": cv, "runs": len(session.wall_times)},
            try_it={"kind": "repetitions", "description": "Re-run with more repetitions"}))
    elif cv is None and session.kind == "run" and session.status == "completed" and len(session.wall_times) < 2:
        findings.append(Finding(
            id="single-run", title="Single measurement", severity="info", impact_share=None,
            explanation="This run was measured once; the variation between runs is unknown.",
            fix="Use 3–5 repetitions to get a median and see the noise.",
            try_it={"kind": "repetitions", "description": "Re-run with 5 repetitions"}))

    from .goals import NEXT_GOAL
    for f in findings:
        if f.id in NEXT_GOAL:
            goal, label = NEXT_GOAL[f.id]
            f.next = {"goal": goal, "label": label}
    findings.sort(key=lambda f: (SEVERITY_ORDER[f.severity], -(f.impact_share or 0)))
    return findings


def advise_session(store: SessionStore, session_id: str, thresholds: dict | None = None) -> dict:
    """Findings for a run, or for every run of a comparison (each with its siblings as context)."""
    session = store.get(session_id)
    if session.kind == "comparison":
        children = [store.get(c) for c in session.children]
        result = {"session": session_id, "runs": []}
        seen = set()
        for child in children:
            fs = advise(child, store, [c for c in children if c.id != child.id], thresholds)
            items = []
            for f in fs:  # comparison-level findings appear once
                key = f.id if f.id in ("wrong-default-device", "java-faster", "energy") else (child.id, f.id)
                if key in seen:
                    continue
                seen.add(key)
                items.append(f.to_dict())
            result["runs"].append({"session": child.id, "target": child.target.get("label", ""), "findings": items})
        return result
    siblings = []
    if session.parent:
        siblings = [store.get(c) for c in store.get(session.parent).children if c != session.id]
    return {"session": session_id, "runs": [{"session": session_id, "target": session.target.get("label", ""),
                                            "findings": [f.to_dict() for f in advise(session, store, siblings,
                                                                                    thresholds)]}]}
