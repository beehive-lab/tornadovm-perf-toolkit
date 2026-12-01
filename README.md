# TornadoVM Performance Toolkit

A desktop application for macOS, Linux and Windows for **performance analysis of
[TornadoVM](https://github.com/beehive-lab/TornadoVM) applications written in Java and
accelerated on GPUs and multi-core CPUs**.

It detects the TornadoVM backends and devices of the machine and the profilers installed on it,
shows which profiler works with which device, runs your Java application under the selected
profilers, and brings the results together in one place.

- **The development cycle:** **1 · Java profiling** finds what to accelerate in the plain Java
  program (JFR, async-profiler, flame graph, *Candidate for TornadoVM* findings); **2 · TornadoVM
  profiling** analyzes the accelerated program. There: *what* (Java code, an application), *where*
  (this machine or a GPU server) and a **goal**: *Quick check*, *Where does
  the time go?*, *Which device?*, *From which input size?*, *Why is this kernel slow?*, *Java side*,
  *Energy*. The goal decides what is recorded. **Copy as command** gives the same profile as a
  `tornado-perf` command.
- **TornadoVM layer:** TornadoPulse (profiler-log analysis) and TornadoViz (bytecode-log analysis).
- **JVM layer:** JDK Flight Recorder and async-profiler.
- **Device layer:** NVIDIA Nsight Systems, Intel VTune Profiler, AMD Radeon GPU Profiler,
  AMD rocprofv3, AMD uProf and Linux perf. These are detected, never bundled.
- **Device comparison:** runs the same application on plain Java, the multi-core CPU and each GPU,
  then reports speedups, a time breakdown (kernel, transfers, dispatch, compilation), first-run vs.
  warm-run cost, and hints on what to do next.
- **Correlation:** joins TornadoVM tasks, device kernels and Java host methods into one per-task view.
- **Projects and the everyday loop:** create a project from a Maven/Gradle folder or a JAR, run it
  with repetitions and warm-up, re-run after a change, and see a before/after comparison against the
  previous run or a pinned **baseline**.
- **Trace any start command:** profile your application however you start it (a script, `java -jar`, the
  `tornado` launcher, Maven/Gradle, tests or a server). The toolkit switches TornadoVM's profiler on through
  `JAVA_TOOL_OPTIONS`, can wait until a server is ready and run a workload, stops it cleanly, and collects
  TornadoPulse, TornadoViz and JFR data. For apps started from the IDE or a container, it shows the
  settings to paste and collects afterwards.
- **Sweeps:** run input sizes across devices to find the crossover point where the GPU starts to win;
  sweep any other parameter (work-group size, a JVM option, warm-up) to find the best value.
- **Beyond the launcher:** attach to a running JVM (JFR, async-profiler), run JMH benchmarks, start with
  plain `java`, capture on a remote GPU server over SSH, and gate CI on performance regressions
  ([docs/CI.md](docs/CI.md)).
- **Optimization advisor:** ranked findings (fallback to Java, transfers dominating, problem too small
  for the GPU, kernels recompiled in a loop, wrong default device, GC pressure, ...). Each finding
  includes its evidence, a concrete fix and a **Run next** goal, and can be handed to TornadoInsight's
  LLM-assisted code transformation.

![Tour of the toolkit](docs/images/toolkit-tour.gif)

*Tour with simulated devices. All pages and options are described in [docs/TUTORIAL.md](docs/TUTORIAL.md).*

The app is a native window. It runs locally, opens no network port and starts no web server.
TornadoInsight (the IDE plugin) remains a separate project and can hand results to the app
(see [docs/SESSION_FORMAT.md](docs/SESSION_FORMAT.md)).

## Repository layout

| Path | What |
|---|---|
| `packages/tornadovm-pulse` | TornadoVMPulse: profiler-log analysis library and CLI (`tornadovm-pulse`) |
| `packages/tornadoviz` | TornadoViz: bytecode-log analysis library and CLI (`tornadoviz`) |
| `packages/tornado-perf-core` | Discovery, compatibility matrix, profiler adapters, sessions, runner, comparison, CLI (`tornado-perf`) |
| `app` | Desktop application (`tornadovm-perf-toolkit`) |
| `packaging` | PyInstaller spec, Windows installer, macOS dmg and Linux install scripts |
| `examples/matmul` | Getting-started example |
| `docs` | [Tutorial and options reference](docs/TUTORIAL.md), [getting started](docs/GETTING_STARTED.md), [plan](docs/BUNDLE_PLAN.md), [validation guide](docs/VALIDATION.md), [session format](docs/SESSION_FORMAT.md), [CLI contract](docs/CLI_CONTRACT.md), [CI and remote servers](docs/CI.md), [building the apps](docs/BUILDING.md) |

TornadoVMPulse and TornadoViz were imported with their full Git history.

## Install

Release builds are attached to GitHub releases:

- **Windows:** `TornadoVM-Performance-Toolkit-<version>-windows-x64-setup.exe` (per-user install).
- **macOS:** `TornadoVM-Performance-Toolkit-<version>-macos-<arch>.dmg`.
- **Linux:** `tornadovm-perf-toolkit-<version>-linux.tar.gz`. Install the system web view first
  (for example `sudo apt install python3-venv python3-gi gir1.2-webkit2-4.1`), then run `./install.sh`.

From source (Python 3.11 or later):

```bash
pip install ./packages/tornadovm-pulse ./packages/tornadoviz ./packages/tornado-perf-core ./app
```

```bash
tornadovm-perf-toolkit
```

New here? Start with [docs/GETTING_STARTED.md](docs/GETTING_STARTED.md), or the **Home** page in the app (also File → Open recording… for files you already have).

## Command line

Everything is also available without the window. Add `--json` for scripts and CI
([contract](docs/CLI_CONTRACT.md)):

```bash
tornado-perf system
```

```bash
tornado-perf compare --goal devices --target ptx:0:0 --target opencl:1:0 --target java --task s0.t0 -- -cp app.jar com.example.Main 1024
```

```bash
tornado-perf trace --name my-server --goal breakdown --ready-url http://127.0.0.1:8080/ --workload ./load.sh --stop after-workload -- ./start-server.sh
```

```bash
tornadovm-pulse prof.json --html report.html
```

```bash
tornadoviz bytecodes.log --html report.html
```

## Development

```bash
python -m venv .venv && . .venv/bin/activate
pip install -e packages/tornadovm-pulse -e packages/tornadoviz -e packages/tornado-perf-core -e ./app pytest
```

```bash
python -m pytest
```

UI tests drive the real UI in Chromium. They need `pip install playwright`, plus
`python -m playwright install chromium` or `PW_CHROMIUM=/path/to/chrome`; without these they are skipped.

Dependencies must be permissively licensed (MIT, BSD, Apache, PSF). `python tools/check_licenses.py`
enforces this, and CI runs it. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

CI runs only when asked, since GitHub Actions minutes are limited (macOS counts 10x, Windows 2x).
Pushing starts nothing.
- **Tests and the license check:** add the label `ci` to a pull request, or remove it and add it
  again for another run. After merging, use **Actions → CI → Run workflow**. CI tests Linux with
  Python 3.11 and 3.13, and macOS and Windows with 3.13.
- **Installers** (`.dmg`, `.exe`, Linux bundle, built and self-tested): add the label `installers`
  to a pull request, or use **Actions → Release → Run workflow**.
- **Release:** a version tag (`v1.2.3`) builds the installers and creates a draft GitHub release.

## Status

The compatibility matrix (`packages/tornado-perf-core/src/tornado_perf_core/compat/matrix.toml`)
is a first draft: rules marked `verified = false` still have to be confirmed on real hardware
(Phase 0, see [docs/VALIDATION.md](docs/VALIDATION.md)).

## License

[Apache License 2.0](LICENSE)

## Acknowledgments

This work is partially funded by the EU Horizon Europe & UKRI grants
[AERO 101092850](https://aero-project.eu/), [P2CODE 101093069](https://p2code-project.eu/),
[ENCRYPT 101070670](https://encrypt-project.eu) and [TANGO 101070052](https://tango-project.eu),
as acknowledged by the imported projects.
