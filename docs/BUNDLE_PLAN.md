# TornadoVM Performance Toolkit — Bundle Plan

> **History.** This is the plan the toolkit was first built to, as a Python application. The Python edition was retired in December 2026 after `868faff`; the toolkit is now the Java/JavaFX application in `java/`. Paths and packaging below describe that first version.

> Status: **Implemented; validated on Linux (CUDA, Quadro GP100 and RTX 5080) and macOS (Metal); more hardware pending**. Items marked **(verify)** must be confirmed on real hardware or against the TornadoVM documentation before implementation.

## 1. Goal

Provide a single, installable desktop application (macOS, Linux, Windows) that facilitates **performance analysis of TornadoVM applications written in Java and accelerated on GPUs and multi-core CPUs**.

The application:

1. Detects the TornadoVM installation, its backends (OpenCL, PTX, SPIR-V) and the devices/drivers available on the machine (GPUs and multi-core CPUs).
2. Detects which profiling tools are installed, and for each tool shows whether it is usable with the detected backend/device combinations — with a reason when it is not, and installation instructions when it is missing.
3. Launches Java/TornadoVM applications under the selected profilers, collects the results into a session, and analyzes them in one place.
4. Compares the same application across devices (plain Java vs. TornadoVM multi-core CPU vs. each GPU) to answer *"where should this Java code run, and why is it slow there?"*

## 2. Scope

| Tool | Role | Location |
|---|---|---|
| **TornadoInsight** | IDE plugin (static analysis, dynamic task testing, scaffolding) | **Stays separate**, unchanged. Later: deep-link / open sessions in the toolkit. |
| **TornadoPulse** | TornadoVM profiler-log analysis (`--enableProfiler`, `--dumpProfiler`) | Bundle |
| **TornadoViz** | TornadoVM bytecode execution-log analysis | Bundle |
| **NVIDIA Nsight Systems** | Timeline / CUDA-level profiling of the PTX backend | Bundle (integration) |
| **Intel VTune Profiler** | GPU and CPU hotspots for OpenCL and SPIR-V (Level Zero) | Bundle (integration) |
| **AMD Radeon GPU Profiler (RGP)** | AMD GPU profiling | Bundle (integration) |
| **JDK Flight Recorder (JFR)**, **async-profiler** | Java / JVM-side analysis (JIT, GC, host hot methods, marshalling) | Bundle (new) |
| **AMD uProf**, Linux `perf` | Multi-core CPU profiling on AMD / any CPU | Bundle (new, later phase) |

## 3. Repository strategy

**Decision: a new monorepo** (working name `tornadovm-perf-toolkit`). TornadoInsight remains in its own repository.

Rationale:

- TornadoPulse and TornadoViz share the same stack (Python, pandas, Plotly) and overlapping dependencies.
- Discovery, the compatibility matrix, the session model and the profiler adapters are shared by all views; separate repositories would require a third "core" repo and cross-repo version pinning.
- Key features (multi-device comparison, cross-tool correlation) touch the core and several analyzers at once — one PR, one CI run.
- One packaging pipeline producing installers for all three operating systems.
- **No long-lived per-tool branches.** Use `main` plus short-lived feature branches merged through PRs.

Layout:

```
tornadovm-perf-toolkit/
├── packages/
│   ├── tornado_perf_core/        # discovery, compat matrix, sessions, adapters, runners
│   ├── tornadovm_pulse/          # analysis + figure building (UI-free), still pip-installable
│   └── tornadoviz/               # analysis + figure building (UI-free), still pip-installable
├── app/                          # desktop application (see §4)
├── packaging/                    # per-OS build, signing, installers
├── docs/
└── .github/workflows/            # CI matrix: ubuntu / windows / macos
```

Migration of the existing repositories:

- Import `TornadoVMPulse` and `tornadoviz` with `git subtree` (or `git filter-repo` into subfolders) to **preserve history and authorship**.
- Each package keeps its own `pyproject.toml`, README and `CITATION.cff` so existing citations remain valid.
- After the switch, archive the old repositories (read-only) with a README banner pointing to the monorepo.
- Versioning: one bundle version for the desktop app; per-package tags (e.g. `pulse-v1.3.0`) only if packages are published separately.

## 4. Application architecture — native desktop, no localhost server

The toolkit is **installed as a native application** on macOS, Linux and Windows. It must **not** run as a web server on `localhost` (as the current Streamlit apps do): no open port, no browser tab, no firewall prompts, works offline.

### 4.1 Chosen stack: Python + pywebview (license-driven)

The first draft proposed PySide6 (Qt). It was replaced because Qt is LGPLv3, and bundling it in
installers brings relinking and source-offer obligations. **All bundled dependencies must be
permissively licensed** (see `THIRD_PARTY_NOTICES.md` and `tools/check_licenses.py`).

| Concern | Choice |
|---|---|
| Window | **pywebview** (BSD-3-Clause), using the OS web view: WebView2 (Windows), WKWebView (macOS), WebKitGTK (Linux, from the distribution) |
| UI | Plain HTML/CSS/JavaScript, no framework; loaded from local files (`file://`) with `http_server=False`, so no server and no open port |
| Python ↔ UI | pywebview's in-process JavaScript bridge (`window.pywebview.api`) |
| Charts | The existing **Plotly** figures, serialized to JSON and drawn with plotly.js (MIT) taken from the installed plotly package |
| Analysis | Pulse and Viz analysis code called in-process |
| Long-running work | Runs in background threads, with process-tree cancel and live log polling |
| Packaging | **PyInstaller** one-folder builds → `.dmg` (macOS, optional signing and notarization), Inno Setup `.exe` installer (Windows, optional signing); Linux: wheels + `install.sh` (per-user venv that uses the distribution's PyGObject and WebKitGTK, so no LGPL component is redistributed) |
| Settings / data | JSON settings and session folders in per-user directories (`platformdirs`, MIT) |

### 4.2 Alternatives considered

- **PySide6/Qt:** rejected (LGPL bundling obligations).
- **Tauri** with a Python sidecar: permissive, but adds Rust and a front-end build step. Reconsider only if pywebview becomes limiting.
- **Electron:** rejected (size).
- **Streamlit + pywebview:** rejected, because it still runs a localhost server underneath.

### 4.3 Refactoring rule

All analyzer packages must be **UI-agnostic**: they take files/DataFrames and return DataFrames, summary objects and Plotly figures. The desktop app is the only interactive UI. The Streamlit front ends were removed; for standalone use, each analyzer has a CLI that writes CSV files and self-contained offline HTML reports.

### 4.4 Core module structure

```
tornado_perf_core/
├── env/
│   ├── os_info.py           # OS, arch, CPU model/cores/NUMA, GPU vendors
│   ├── tornado_probe.py     # TORNADO_SDK, `tornado --version`, `tornado --devices`
│   ├── jdk_probe.py         # JDK version, JFR availability
│   └── tool_probe.py        # nsys / vtune / RGP / async-profiler / uProf / perf
├── compat/
│   ├── matrix.toml          # tool × OS × backend × device vendor × device type × host CPU vendor → support
│   ├── install_help.toml
│   └── matrix.py
├── adapters/
│   ├── base.py              # ProfilerAdapter interface
│   ├── tornado_native.py    # profiler + bytecode logs (Pulse / Viz inputs)
│   ├── jfr.py  async_profiler.py
│   ├── nsight.py  vtune.py  rgp.py  uprof.py  perf.py
├── runners/                 # build JVM/TornadoVM command lines, run, capture output
└── sessions/                # session folder model, metadata, import/export
```

Adapter interface:

```python
class ProfilerAdapter:
    id: str
    def detect(self, env) -> ToolStatus                  # installed? version? path?
    def supports(self, target, os) -> Support            # SUPPORTED / PARTIAL / UNSUPPORTED + reason
    def install_help(self, os) -> InstallInfo            # official URL + per-OS steps
    def jvm_flags(self, target) -> list[str]             # e.g. symbol-resolution flags
    def build_command(self, run_cfg) -> list[str]
    def collect(self, session) -> list[Artifact]         # report files, CSV/SQLite exports
    def summarize(self, artifacts) -> Summary            # key metrics for in-app views
    def open_native(self, artifact) -> None              # launch the vendor GUI on the report
```

A new tool (e.g. `rocprofv3`, Apple Instruments, Intel Advisor) = one adapter + matrix rows.

## 5. Discovery

### 5.1 TornadoVM

- Locate the SDK via `TORNADO_SDK`, `PATH` (`tornado` / `tornado.cmd`), or a user-set path.
- Parse `tornado --version` and `tornado --devices` → backend → driver → device (name, vendor, type GPU/CPU/accelerator).
- Backends: OpenCL, PTX, SPIR-V (Level Zero and OpenCL runtimes). AMD GPUs are reached through OpenCL **(verify; no HIP backend assumed)**.

### 5.2 Hardware and drivers (diagnostics, independent of TornadoVM)

| OS | Sources |
|---|---|
| Linux | `lspci`, `nvidia-smi`, `clinfo`, `/sys/class/drm`, `lscpu` |
| Windows | WMI `Win32_VideoController`, `Win32_Processor`, `clinfo` if present |
| macOS | `system_profiler SPDisplaysDataType`, `sysctl` |

Also detect the CPU OpenCL runtime (Intel CPU runtime, PoCL) — required for TornadoVM multi-core CPU execution.

### 5.3 Profiling tools

| Tool | Detection | Typical install locations |
|---|---|---|
| Nsight Systems | `nsys --version` | `/opt/nvidia/nsight-systems/*`, `C:\Program Files\NVIDIA Corporation\Nsight Systems *` |
| VTune | `vtune --version` | `/opt/intel/oneapi/vtune/latest`, `C:\Program Files (x86)\Intel\oneAPI\vtune\latest` (source `setvars`) |
| RGP | Radeon Developer Tool Suite folder (`RadeonGPUProfiler`, `RadeonDeveloperPanel`) | user-selected folder, remembered |
| AMD uProf | `AMDuProfCLI` | `/opt/AMDuProf_*`, `C:\Program Files\AMD\AMDuProf` |
| async-profiler | `asprof` / `libasyncProfiler.*` | user-selected or bundled |
| JFR | part of the JDK (`jcmd`, `jfr`) | from detected JDK |
| perf | `perf --version` | Linux only |

Results are cached; the UI offers **Re-scan** and **Set path manually** per tool.

## 6. Compatibility matrix

Data-driven (`matrix.toml`, read with the standard-library `tomllib`, or `tomli` on Python 3.10), keyed on **tool × OS × backend × device vendor × device type × host CPU vendor**. Rules are ordered, and the first match wins. Every cell holds a status and a human-readable reason shown in the UI. Draft content — **all to verify in Phase 0**:

| Tool | Target | Linux | Windows | macOS |
|---|---|---|---|---|
| TornadoPulse / TornadoViz | any backend/device | ✅ | ✅ | ✅ |
| JFR / async-profiler | any (Java host side) | ✅ | ✅ (JFR; async-profiler ⚠️ verify) | ✅ |
| Nsight Systems | PTX on NVIDIA GPU | ✅ | ✅ | ❌ (host viewer only) |
| Nsight Systems | OpenCL on NVIDIA GPU | ⚠️ CPU/OS timeline, no kernel trace (verify) | ⚠️ | ❌ |
| Nsight Systems | non-NVIDIA devices | ❌ NVIDIA GPUs only | ❌ | ❌ |
| VTune | SPIR-V (Level Zero) / OpenCL on Intel GPU | ✅ GPU hotspots | ✅ | ❌ |
| VTune | OpenCL on Intel multi-core CPU | ✅ hotspots / threading | ✅ | ❌ |
| VTune | AMD CPU | ⚠️ user-mode sampling only | ⚠️ | ❌ |
| VTune | NVIDIA / AMD GPU | ⚠️ host/JVM hotspots only | ⚠️ | ❌ |
| RGP | OpenCL on AMD GPU (RDNA) | ⚠️ guided capture; compute support (verify) | ⚠️ (verify) | ❌ |
| AMD uProf | OpenCL on AMD multi-core CPU | ✅ | ✅ | ❌ |
| perf | OpenCL on any CPU | ✅ | ❌ | ❌ |

Tool card states in the UI:

1. **Ready** — installed and compatible with at least one detected target.
2. **Not installed** — link to the official installer + per-OS setup (drivers, permissions such as `kernel.perf_event_paranoid`, environment scripts).
3. **Installed but incompatible** — disabled, with the reason (e.g. *"No NVIDIA device with the PTX backend detected"*).
4. **Partial** — enabled, with a note on what will not be captured.

Vendor installers are **linked, not redistributed** (licensing).

## 7. Running and sessions

### 7.1 Run configuration

The user selects:

- the Java application (jar / main class / classpath / args / JVM options),
- the target(s) from `tornado --devices` (GPU, multi-core CPU), plus an optional plain-Java baseline,
- the profiler(s) to use.

The runner builds the command line, including the JVM flags required by the tool for **Java symbol resolution** (e.g. `-XX:+PreserveFramePointer` + perf map for `perf`; VTune's Java collector), so vendor reports show Java method names instead of raw JIT addresses.

Example commands (flags **verify**):

- Native profiler (Pulse): `tornado --enableProfiler silent --dumpProfiler <session>/prof.json ...`
- Bytecode log (Viz): `tornado --printBytecodes ... > <session>/bytecodes.log`
- JFR: `-XX:StartFlightRecording=filename=<session>/app.jfr,settings=profile`
- Nsight Systems: `nsys profile --wait=primary -t cuda,nvtx -o <session>/nsys tornado ...` (OS runtime tracing, `osrt`, only on request: it made one launch take 44 s instead of 7 s) → `nsys stats --format csv`
- VTune: `vtune -collect gpu-hotspots|hotspots|threading -r <session>/vtune -- tornado ...` → `vtune -report summary -format csv`
- AMD uProf: `AMDuProfCLI collect --config tbp -o <session>/uprof tornado ...`
- RGP: no headless capture — guided capture through the Radeon Developer Panel, then import of the `.rgp` file. `rocprofv3` (Linux) is evaluated as a scriptable AMD GPU alternative.

Vendor profilers add overhead, so by default they run as **separate runs** from the TornadoVM native profiler; combining is optional.

### 7.2 Sessions

A session is a folder in the user's data directory:

```
<session>/
├── session.json        # command, env, TornadoVM/JDK/driver/tool versions, target device
├── logs/               # stdout/stderr, profiler JSON, bytecode log
├── reports/            # .nsys-rep, VTune result dir, .rgp, .jfr, uProf, CSV exports
└── summary.json        # normalized metrics used by the comparison views
```

Sessions can be reopened, compared, exported (zip) and shared. TornadoInsight can later write/open the same format.

## 8. Analysis views

1. **System** — OS, CPU, GPUs, drivers, TornadoVM backends/devices, JDK, and the tool availability grid (§6).
2. **Run** — run configuration and live progress / logs.
3. **Device comparison** (headline feature) — the same Java app and input on:
   - plain Java (baseline),
   - TornadoVM on the multi-core CPU,
   - TornadoVM on each detected GPU.

   Shows end-to-end time and speedup vs. baseline; a breakdown into compilation/JIT, host-to-device transfer, kernel, device-to-host transfer, dispatch, and Java host time; first vs. warm iterations; and hints (e.g. *"transfers are 70% of GPU time — the multi-core CPU wins at this input size"*, *"kernel time dominates — open in Nsight / VTune"*).
4. **TornadoPulse** — profiler-log analysis (existing features).
5. **TornadoViz** — bytecode/task-graph/memory analysis (existing features).
6. **Java / JVM** — JFR / async-profiler summaries: hot methods, GC, JIT, allocation, flame graph.
7. **Vendor reports** — key kernel/transfer/utilization metrics parsed from tool exports, with **Open in Nsight / VTune / RGP / uProf**.
8. **Correlation** (later) — one per-task table joining Java frames, TornadoVM tasks (Pulse/Viz) and device kernels (vendor tools).

## 9. Phases and implementation status

All phases are implemented. Items marked ⏳ need real hardware or credentials and cannot be finished in CI.

| Phase | Deliverables | Status |
|---|---|---|
| **0. Validate** | Validation kit: `tornado-perf validate` runs every allowed tool/target combination and writes a Markdown/JSON report; manual checklist in `docs/VALIDATION.md`. | Kit ✅ · runs on hardware ⏳ |
| **1. Monorepo + refactor** | Pulse and Viz imported with history; UI-free packages with CLIs and offline HTML reports; CI on Ubuntu/Windows/macOS; license check. | ✅ |
| **2. Discovery** | OS/CPU/GPU, TornadoVM (`tornado --devices`, `tornado.backend`), JDK/JFR and tool probes; `matrix.toml`; install guidance; availability cards. | ✅ |
| **3. Native views** | pywebview desktop app: System, TornadoPulse and TornadoViz views; session model. | ✅ |
| **4. Runs + device comparison** | Run view, plain-Java baseline, multi-target comparison, JFR, hints. | ✅ |
| **5. Vendor adapters** | Nsight Systems, VTune (GPU + CPU), async-profiler, AMD uProf, perf, rocprofv3, guided RGP capture. | ✅ (exports to verify ⏳) |
| **6. Packaging + release** | PyInstaller spec, `.dmg`, Windows installer, Linux bundle, release workflow with optional signing, frozen-app self-test. | ✅ · signing certificates ⏳ |
| **7. Correlation + integration** | Per-task correlation (TornadoVM tasks ↔ device kernels ↔ host methods), flame graph, comparison of any sessions, `--import` deep link and session format for TornadoInsight. | ✅ |

## 10. Risks and open questions

- **RGP** is graphics-oriented; compute/OpenCL capture is limited and version-dependent. Decide whether `rocprofv3` is the primary AMD GPU path with RGP as an extra.
- **macOS**: none of the vendor GPU profilers collect on macOS. If a Metal backend is targeted, Apple Instruments becomes the natural adapter.
- **Permissions**: GPU counters and kernel sampling may need elevated rights or driver settings (`perf_event_paranoid`, NVIDIA `NVreg_RestrictProfilingToAdminUsers`, Windows admin). The app must detect and explain, not fail silently.
- **Java baseline**: optional for now (extra arguments such as `--sequential`); decide whether the getting-started example and the advisor should require it.
- **Linux web view**: the window needs the distribution's PyGObject + WebKitGTK (LGPL, used from the system, not bundled). Without them, the CLI tools still work.
- **Code signing**: Apple Developer ID and a Windows code-signing certificate are needed for frictionless installs.
- **Licensing**: only permissive dependencies are bundled (CI-enforced). Before the first Windows release, review the license of the Microsoft WebView2 SDK assemblies shipped inside pywebview. Vendor tools are linked to, never bundled.

## 11. How the bundle is used

### 11.1 Users and situations

| Who | Where | What they need |
|---|---|---|
| **Application developer** (most users) | Laptop or workstation, in the IDE, many short runs a day | "Did it run on the GPU? Is it faster than Java? What should I fix?" in a few clicks, without leaving the IDE |
| **Performance engineer** | GPU workstation, longer sessions | Device comparison, input-size sweeps, vendor-tool drill-down, before/after evidence |
| **Remote / cluster user** | Code on a laptop, GPUs on a headless server or cluster node | Capture on the server from the command line, analyze the session on the laptop |
| **CI / nightly benchmarks** | Build server with a GPU | Run, compare with a baseline, fail on regression, publish a report |
| **TornadoVM team and support** | Anywhere | Open a session zip sent with a bug report and see exactly what ran, where, and how |

### 11.2 How profilers are used locally, and what the toolkit supports

| Mode | Common tools | Toolkit |
|---|---|---|
| Launch and profile (saved project, re-run after each change) | VTune, Nsight Systems, uProf | Run page; **projects and re-run** (P1) |
| Profile the user's own start command, unchanged (scripts, servers, build tools, tests) | `JAVA_TOOL_OPTIONS` agents, APM tools | **Trace**: TornadoVM profiler + JFR injected via `JAVA_TOOL_OPTIONS`; ready check, workload, clean stop; collect variant for IDE/containers (implemented) |
| Attach to a running JVM | async-profiler, JFR via `jcmd`, RGP panel | **Attach** (P2) |
| Open a recording made elsewhere | JMC, Nsight/VTune GUIs | Import, session zip |
| From the IDE ("Run with Profiler") | IntelliJ Profiler | **TornadoInsight executor** (P1, see §12.2) |
| Headless / CI | `nsys`/`vtune` CLIs | `tornado-perf` CLI; **JSON output and regression gate** (P1/P2) |

The loop every developer repeats: **measure → find the bottleneck → change → re-run the same setup → compare with the last run**. The toolkit is organized around that loop: projects hold the setup, sessions hold the history, and comparisons show the effect of each change.

### 11.3 The questions a TornadoVM developer asks, in order

1. Did my code actually run on the accelerator, or did TornadoVM fall back to Java?
2. Is it faster than plain Java, and is that the steady state or first-run compilation?
3. Where does the time go: kernels, transfers, dispatch or compilation?
4. Which device is best, and from which input size on?
5. Why is this kernel slow? (vendor tool)
6. Did my change help?

Vendor profilers answer question 5 only; the toolkit guides users through 1–4 and hands over to the right vendor tool, already configured, for 5.

## 12. Build tools and IDE integration

### 12.1 How Java developers build TornadoVM applications

- **Maven** (most common) and **Gradle**, with the `tornado-api` dependency; JDK 21 (OpenJDK or GraalVM).
- Run with the `tornado` launcher or with plain `java` plus TornadoVM's JVM options (argument file); from the IDE through a run configuration.
- Performance-minded developers also use **JMH** for benchmarks.

The toolkit must accept what those tools produce, without asking users to assemble classpaths by hand:

| Feature | Priority |
|---|---|
| Project from a folder: detect `pom.xml` / `build.gradle(.kts)`, get the runtime classpath (`mvn dependency:build-classpath`, a Gradle task) and offer the main classes found | P1 |
| Project from a runnable JAR, or a classes folder plus a `lib/` folder | P1 |
| Launch with plain `java` + TornadoVM JVM options, as an alternative to the `tornado` launcher | P2 |
| JMH: run selected benchmarks with the TornadoVM profiler enabled and keep per-benchmark results in a session | P2 |
| Maven/Gradle plugin goal (`tornado-perf:profile`) that runs the app under the toolkit from the build | P3 |

### 12.2 IDE: extend TornadoInsight rather than adding a second plugin

Recommendation: **no separate JetBrains plugin for the bundle.** TornadoInsight is already the TornadoVM plugin for IntelliJ; adding a second one would split users and duplicate the TornadoVM setup. Instead, TornadoInsight gains a profiling front end that drives the toolkit engine, the way IntelliJ's built-in profiler drives async-profiler:

| Feature | Priority |
|---|---|
| **"Run with TornadoVM Profiler"** executor next to Run/Debug: starts the current run configuration through `tornado-perf run --json` with the chosen device and tools | P1 |
| Tool window with the first answers: device used, fallback warnings, time breakdown, top findings from the advisor (§13) | P1 |
| **"Open in Performance Toolkit"** for the full views (comparison, vendor reports, correlation) | P1 (exists: `--import` / `--session`) |
| Gutter marks on task methods (`@Parallel` loops, `KernelContext` kernels) with kernel time per task; findings link to the source line | P2 |
| Quick-fixes for code-level advice (e.g. change `DataTransferMode`), always shown as a diff for the user to accept | P3 |

What the toolkit provides for this: a stable command-line contract with JSON output (`tornado-perf --json run|compare|rerun|advise|diff`, see `docs/CLI_CONTRACT.md`) and the documented session format, so the plugin needs no Python code. VS Code or Eclipse integrations can use the same contract later.

**Link with TornadoInsight's LLM-assisted code transformation.** TornadoInsight can already transform Java code to use TornadoVM with an LLM. Performance analysis closes the loop. Every advisor finding carries a `prompt_context`: the problem, its evidence, the affected Java methods, the suggested change and an example in the TornadoVM API. TornadoInsight can hand that to the model to propose a targeted transformation (for example, switch read-only inputs to `DataTransferMode.FIRST_EXECUTION`, or move the execution plan out of a loop). The toolkit then verifies the result with `rerun` and `diff`: the change is kept only if it is measurably better than the noise and the results stay correct. In the app, "Copy for TornadoInsight" puts the same text on the clipboard.

## 13. Optimization advisor

An **"Analyze"** button (and `tornado-perf advise`) turns measurements into a ranked list of findings. Each finding has: the **evidence** (numbers from the session), the **estimated impact** (share of time at stake), an **explanation**, a **concrete fix** (code snippet or setting, with a link to the TornadoVM docs), and, where the fix is a setting rather than code, a **"Try it"** button that re-runs with the change and shows before/after.

**"Optimize"** means automated *experiments*, not automatic code edits: the toolkit tries devices, input sizes, warm-up and work-group sizes, and reports the best measured configuration. Code changes are always suggestions that the developer applies (in the IDE, as a quick-fix diff, via TornadoInsight).

### 13.1 Findings catalogue

| # | Finding | Detected from | Typical fix |
|---|---|---|---|
| 1 | **Not running on the accelerator** (bailout to sequential Java) | Bailout/fallback messages in the log; no kernel time | Show the reason; point to the unsupported construct (TornadoInsight checks) |
| 2 | **Problem too small for the GPU** | Kernel time ≪ dispatch + transfer time; small byte counts; CPU target or Java faster | Use the multi-core CPU, batch more work per execution, or raise the input size |
| 3 | **Transfers dominate** | Copy-in/out share of task-graph time | Transfer read-only data once (`DataTransferMode.FIRST_EXECUTION`), copy results back only when needed (`UNDER_DEMAND`) |
| 4 | **Redundant transfers** | Bytecode log: same unchanged buffer transferred every execution | Same as 3; keep intermediate data on the device between task graphs (persist/consume on device) |
| 5 | **First-run compilation cost** | First vs. warm execution ratio; compile-time metrics | Warm up before measuring; compare steady state; build the execution plan once |
| 6 | **Execution plan or task graph rebuilt in a loop** | Compilation time on many executions, not just the first | Create the `TaskGraph` / `TornadoExecutionPlan` once and re-execute it |
| 7 | **Many tiny kernels / dispatch overhead** | High dispatch share; many tasks with small kernel time | Merge tasks, give each kernel more work |
| 8 | **Not enough parallelism** | Global work size vs. device compute units; low occupancy (vendor) | Parallelize the outer loops (`@Parallel` on more loops), larger problem |
| 9 | **Work-group size** | Occupancy and timing from the vendor tool | Tune with `WorkerGrid` / `GridScheduler`; "Try it" sweeps sizes |
| 10 | **Memory-bound kernel** | Memory throughput near the device peak (Nsight, VTune) | Local/shared memory via the `KernelContext` API, data layout (arrays of structs → struct of arrays), vector types |
| 11 | **Double precision on a GPU with weak FP64** | Kernel uses doubles; device FP64 ratio | Use float/half where accuracy allows |
| 12 | **Wrong default device** | Device comparison: best device ≠ default | Select the device in the execution plan or with `-D<graph>.<task>.device` |
| 13 | **Host-side GC and allocation** | JFR: GC time, allocation in the execution loop | Reuse TornadoVM native arrays, avoid boxing and per-iteration allocation |
| 14 | **Data larger than device memory / out of memory** | Allocation failures, device memory size | Batch processing (`withBatch`) or a device with more memory |
| 15 | **Noisy measurements** | High coefficient of variation across executions | More repetitions, warm-up; check power and thermal settings |
| 16 | **Energy cost** | Power metrics (NVML, Level Zero) × time | Report energy per run; suggest the most energy-efficient device |
| 17 | **Profiler overhead** | Wall time of the vendor pass vs. the reference pass | Trust the reference pass for timings; vendor pass for kernel details |

All thresholds are configurable and every finding links to its evidence, so users can see why it fired.

### 12.3 Decision (December 2026): the two tools stay decoupled for now

The toolkit and TornadoInsight are developed and released independently. Nothing in the toolkit
depends on TornadoInsight, and TornadoInsight needs no change for the toolkit to work. The only
link today is manual: **Copy for TornadoInsight** puts a finding's `prompt_context` on the clipboard.

Note for later, when the integration is picked up. TornadoInsight feeds measured context into its
LLM-assisted transformation and verifies the result:

1. **Profile from the IDE:** `tornado-perf --json collect prepare` (VM options for the run
   configuration), run, `collect finish`; or `run --goal …` directly.
2. **Findings in the editor:** each finding names its Java methods (`tasks[].method`). Mark them in
   the gutter, e.g. "Candidate for TornadoVM: 97% of the time" (1 · Java profiling) or "Data
   transfers dominate: 62%" (2 · TornadoVM profiling).
3. **Transform with context:** when the user asks TornadoInsight to port or optimize a method, the
   prompt includes the finding: measurements, evidence, device, suggested change and example.
   - Java profiling → port, e.g. "matrixMultiplication takes 97%: a TaskGraph with @Parallel loops".
   - TornadoVM profiling → tune, e.g. "inputs copied every execution: FIRST_EXECUTION".
4. **Verify:** after the user accepts the change, `tornado-perf --json rerun SESSION`; `diff.against`
   says whether time changed beyond the noise (against the baseline when one is pinned). New
   findings feed the next round. Changes are always shown as diffs for the user to accept.

Toolkit side, when needed: a richer context than one paragraph, e.g. `tornado-perf --json context
SESSION --finding ID`, with the device and its weak points (e.g. slow FP64), numbers per task, the
generated kernel code of the task (goal "Why is this kernel slow?") and the Java method's source.
TornadoInsight side: calling the command line, gutter marks, the prompt, the verification step.

## 14. Feature backlog

**P1: next iteration** (Option A). Toolkit side implemented: items 1–6, 8 and 9. Item 7 belongs in the TornadoInsight repository and will use the JSON contract.

1. Projects: saved application setups with run history; create from a folder (Maven/Gradle detection), a JAR, or classes + `lib/`.
2. Re-run, and before/after comparison with the previous run of the same project.
3. Automatic task detection from the first run; pick tasks to place on a device from a list.
4. Repetitions and warm-up per run, with median and variation instead of a single wall time.
5. Optimization advisor with findings 1–7, 12, 13 and 15 (the ones that need only TornadoVM and JFR data).
6. Command-line JSON output (`run`, `compare`, `advise`) as the contract for TornadoInsight and CI.
7. TornadoInsight "Run with TornadoVM Profiler" executor and summary tool window (in the TornadoInsight repository).
8. Getting-started guide and bundled `MatMul` example that walk through the loop in §11.2, plus "Open sample results" for users without TornadoVM.
9. TornadoVM visual identity: palette (Purple `#8A7CA8`, Plum `#514066`, Lavender `#D9CEDE`, Gray `#E6E5E7`, Black `#17151A`, White), light and dark mode with a manual switch, and an app icon made of the TornadoVM mark with a stopwatch.

**P2** — toolkit side implemented: items 10–16 (sweeps with crossover detection and parameter sweeps; "Try it" for repetitions, warm-up, device comparison, size and work-group sweeps; vendor-metric, FP64 and energy findings; attach; remote capture; CI gate with HTML report and GitHub Action; JMH and plain-java launch). Item 17 belongs in TornadoInsight: per-task kernel times and Java methods are in the JSON (`summaries["tornado-profiler"].kernels`).

10. Input-size sweep: run a range of sizes on each device and show the **crossover point** where the GPU starts to beat the CPU and plain Java.
11. "Try it" experiments: device, work-group size and warm-up sweeps with automatic before/after.
12. Advisor findings that need vendor data (8–11) and energy (16).
13. Attach to a running JVM (JFR, async-profiler) for long-running services and LLM workloads.
14. Remote capture: run `tornado-perf` on a headless GPU server (over SSH) and pull the session to the laptop.
15. Regression gate for CI: compare with a stored baseline, fail above a threshold, publish an HTML report (GitHub Action).
16. JMH integration and launch with plain `java` + TornadoVM options.
17. Gutter marks in TornadoInsight with kernel time per task.

**P3**

18. Maven/Gradle plugin goal.
19. IDE quick-fixes for code-level advice (as diffs, applied by the developer).
20. Session reports as PDF and a "share with the TornadoVM team" bundle for bug reports.
21. VS Code integration through the same command-line contract.
22. TornadoInsight integration as in §12.3 (on hold: the tools stay decoupled for now): toolkit
    `tornado-perf context SESSION --finding ID`; TornadoInsight profiling, gutter marks, context in
    the LLM prompt, verification with `rerun`.
