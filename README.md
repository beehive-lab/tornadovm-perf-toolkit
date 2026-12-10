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
  ([user guide: in CI and on GPU servers](docs/USER_GUIDE.md#in-ci-and-on-gpu-servers)).
- **Optimization advisor:** ranked findings (fallback to Java, transfers dominating, problem too small
  for the GPU, kernels recompiled in a loop, wrong default device, GC pressure, ...). Each finding
  includes its evidence, a concrete fix and a **Run next** goal, and can be handed to TornadoInsight's
  LLM-assisted code transformation.

![Tour of the toolkit](docs/images/toolkit-tour.gif)

*Tour with simulated devices. All pages and options are described in the [user guide](docs/USER_GUIDE.md#reference-concepts-pages-and-options).*

The app is a native window. It runs locally, opens no network port and starts no web server.
TornadoInsight (the IDE plugin) remains a separate project and can hand results to the app
(see [docs/SESSION_FORMAT.md](docs/SESSION_FORMAT.md)).

## Repository layout

| Path | What |
|---|---|
| `java` | The toolkit: desktop window (JavaFX), the `tornado-perf` command line and its agent API (MCP), the core (discovery, compatibility matrix, profiler adapters, sessions, runner, advisor) and the installers ([java/README.md](java/README.md)) |
| `packages/tornadovm-pulse` | TornadoVMPulse: profiler-log analysis library and CLI (`tornadovm-pulse`), a Python package |
| `packages/tornadoviz` | TornadoViz: bytecode-log analysis library and CLI (`tornadoviz`), a Python package |
| `packaging` | The app's icons |
| `examples` | [MatMul](examples/matmul) to start with, and an [agent API loop](examples/agent) |
| `tools` | Local CI (`tools/ci.py`) and the license check of the Python packages |
| `docs` | [User guide](docs/USER_GUIDE.md) (getting started, pages and options, CI and GPU servers), [developing](docs/DEVELOPING.md) (build, test, package, validate on hardware), [compatibility](docs/COMPATIBILITY.md) (backends, tools, what is confirmed), [agent API](docs/AGENT_API.md), [session format](docs/SESSION_FORMAT.md), [CLI contract](docs/CLI_CONTRACT.md), [history](docs/history/BUNDLE_PLAN.md) |

TornadoVMPulse and TornadoViz were imported with their full Git history. Until December 2026 the
toolkit also had a Python edition (`app`, `packages/tornado-perf-core`); it was retired after
`868faff`, where it remains in the history.

## Install

Release builds are attached to GitHub releases, each with its own Java runtime:

- **Linux:** `tornadovm-performance-toolkit_<version>_amd64.deb`: `sudo apt install ./tornadovm-performance-toolkit_*.deb`
  puts `tornado-perf` on the PATH and the app in the desktop menu.
- **macOS:** `TornadoVM Performance Toolkit-<version>.dmg`.
- **Windows:** `TornadoVM Performance Toolkit-<version>.msi`.

From source (JDK 21 or later and Maven):

```bash
java/run.sh                 # the window
java/tornado-perf system    # the command line
java/package.sh installer   # your own .deb or .dmg (see java/README.md)
```

TornadoPulse and TornadoViz on their own: `pip install ./packages/tornadovm-pulse ./packages/tornadoviz`.

New here? Start with the [user guide](docs/USER_GUIDE.md#getting-started), or the **Home** page in the app (also File → Open recording… for files you already have).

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
cd java && mvn -q package        # build and test the toolkit (JDK 21+; the tests' stand-in tools need Python 3)
python3 tools/ci.py              # the local CI: tests, the window's self-test, the agent loop, the app image, and TornadoVM runs when it is installed
```

The Python packages: `pip install -e packages/tornadovm-pulse -e packages/tornadoviz pytest && python -m pytest`.

Dependencies must be permissively licensed (MIT, BSD, Apache, PSF). `python tools/check_licenses.py`
enforces this for the Python packages, and CI runs it. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

CI runs only when asked, since GitHub Actions minutes are limited (macOS counts 10x, Windows 2x).
Pushing starts nothing.
- **Tests and the license check:** add the label `ci` to a pull request, or remove it and add it
  again for another run. After merging, use **Actions → CI → Run workflow**. The main job runs
  `tools/ci.py` on our own Linux machine; macOS, Windows and the Python packages on several Pythons
  run with "hosted" or the label `ci-hosted`.
- **Installers** (`.deb`, `.dmg`, `.msi`, built and self-tested): add the label `installers`
  to a pull request, or use **Actions → Release → Run workflow**.
- **Release:** a version tag (`v1.2.3`) builds the installers and creates a draft GitHub release.

## Status

The compatibility matrix (`java/core/src/main/resources/tornado-perf/compat/matrix.toml`)
is a first draft: rules marked `verified = false` still have to be confirmed on real hardware
(Phase 0, see [validating on real hardware](docs/DEVELOPING.md#validating-on-real-hardware)).

## License

[Apache License 2.0](LICENSE)

## Acknowledgments

This work is partially funded by the EU Horizon Europe & UKRI grants
[AERO 101092850](https://aero-project.eu/), [P2CODE 101093069](https://p2code-project.eu/),
[ENCRYPT 101070670](https://encrypt-project.eu) and [TANGO 101070052](https://tango-project.eu),
as acknowledged by the imported projects.
