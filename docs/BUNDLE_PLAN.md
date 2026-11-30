# TornadoVM Performance Toolkit — Bundle Plan

> Status: **Draft / proposal**. Items marked **(verify)** must be confirmed on real hardware or against the TornadoVM documentation before implementation.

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

### 4.1 Recommended stack: Python + Qt (PySide6)

| Concern | Choice |
|---|---|
| UI toolkit | **PySide6 (Qt 6)** — native windows on all three OSes, LGPL |
| Charts | Existing **Plotly** figures rendered in-process via `QWebEngineView.setHtml()` with plotly.js bundled offline (no HTTP server, no network); `pyqtgraph` for very large timelines if needed |
| Tables | `QTableView` backed by pandas models |
| Analysis | Existing pandas/Plotly code from Pulse and Viz, called **in-process** |
| Long-running work | Profiler runs and parsing in `QThread` / `QProcess` workers with progress + cancel |
| Packaging | **PyInstaller** (or **Briefcase**) → `.dmg` / `.pkg` (macOS, signed + notarized), `.msi` / `.exe` (Windows, signed), `.AppImage` / `.deb` / `.rpm` (Linux) |
| Settings / cache | `QSettings` + per-user app data dir (`platformdirs`) |

Why this stack:

- Both analyzers are Python; the parsing and figure-building code is reused directly, in the same process — no IPC, no server.
- In TornadoPulse, Streamlit is used **only** in `src/app.py`; the parser (`tornadovm_profiler_log_json_analyzer.py`) and figure builders (`visualizer.py`, `visualization/*`) are already UI-free. TornadoViz has a similar `parsers/`, `analyzers/`, `visualizers/` split. Only the UI layer needs to be rewritten.
- One language for the whole team; mature cross-platform packaging.

### 4.2 Alternative considered

**Tauri** (Rust shell + web front end) with the Python analyzers frozen as a sidecar process communicating over **stdio JSON-RPC** (no port). Smaller installers and a web-style UI, but two/three languages and a front-end rewrite. Revisit only if Qt proves limiting. Electron is excluded (size), Streamlit + pywebview is excluded (still a localhost server underneath).

### 4.3 Refactoring rule

All analyzer packages must be **UI-agnostic**: they take files/DataFrames and return DataFrames, summary objects and Plotly figures. The Qt app is the only UI. During the transition, the existing Streamlit entry points may be kept as optional, unsupported dev tools.

### 4.4 Core module structure

```
tornado_perf_core/
├── env/
│   ├── os_info.py           # OS, arch, CPU model/cores/NUMA, GPU vendors
│   ├── tornado_probe.py     # TORNADO_SDK, `tornado --version`, `tornado --devices`
│   ├── jdk_probe.py         # JDK version, JFR availability
│   └── tool_probe.py        # nsys / vtune / RGP / async-profiler / uProf / perf
├── compat/
│   ├── matrix.yaml          # tool × backend × device vendor × device type × OS → support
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

Data-driven (`matrix.yaml`), keyed on **tool × backend × device vendor × device type × OS**. Every cell holds a status and a human-readable reason shown in the UI. Draft content — **all to verify in Phase 0**:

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
- Nsight Systems: `nsys profile -t cuda,nvtx,osrt -o <session>/nsys tornado ...` → `nsys stats --format csv`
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

## 9. Phases

| Phase | Deliverables |
|---|---|
| **0. Validate** | Verify every matrix cell on real hardware (NVIDIA PTX/OpenCL, Intel GPU SPIR-V/OpenCL, AMD GPU OpenCL, Intel/AMD multi-core CPU OpenCL) on Linux and Windows, plus macOS behaviour. Confirm TornadoVM flags, RGP compute support, Java symbol resolution per tool. |
| **1. Monorepo + refactor** | Create the new repo, import Pulse and Viz with history, extract UI-free analyzer packages, set up CI (ubuntu/windows/macos). |
| **2. Desktop shell + discovery** | PySide6 app skeleton, System view, `tornado_probe`, `tool_probe`, `jdk_probe`, `matrix.yaml`, install guidance. Unit tests with recorded `tornado --devices` outputs and fake tool directories per OS. |
| **3. Native views** | Port Pulse and Viz views to Qt (Plotly via offline `QWebEngineView`). File import + session model. |
| **4. Runs + device comparison** | Run view, Java baseline run, multi-device comparison, JFR capture. |
| **5. Vendor adapters** | Order: Nsight Systems → VTune (GPU + CPU) → async-profiler → AMD uProf → RGP / rocprofv3. |
| **6. Packaging + release** | Signed installers: `.dmg` (notarized), `.msi`, `.AppImage`/`.deb`/`.rpm`; auto-update check (optional, opt-in). |
| **7. Correlation + integration** | Unified per-task view, session comparison over time, TornadoInsight deep-link. |

## 10. Risks and open questions

- **RGP** is graphics-oriented; compute/OpenCL capture is limited and version-dependent. Decide whether `rocprofv3` is the primary AMD GPU path with RGP as an extra.
- **macOS**: none of the vendor GPU profilers collect on macOS. If a Metal backend is targeted, Apple Instruments becomes the natural adapter.
- **Permissions**: GPU counters and kernel sampling may need elevated rights or driver settings (`perf_event_paranoid`, NVIDIA `NVreg_RestrictProfilingToAdminUsers`, Windows admin). The app must detect and explain, not fail silently.
- **Java baseline**: required or optional? Depends on whether applications can run without TornadoVM acceleration (sequential fallback).
- **Qt WebEngine size**: adds ~100 MB to installers; acceptable for a desktop tool, otherwise fall back to native Qt charts / pyqtgraph for some views.
- **Code signing**: Apple Developer ID and a Windows code-signing certificate are needed for frictionless installs.
- **Licensing**: PySide6 (LGPL) is compatible with Apache-2.0 distribution when dynamically linked; vendor tools are linked to, never bundled.
