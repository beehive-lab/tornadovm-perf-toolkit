# TornadoVM Performance Toolkit (java/)

The toolkit: the desktop window, the `tornado-perf` command line and its agent API, built and run on
macOS, Linux and Windows with only a JDK. Until December 2026 there was also a Python edition; it was
retired after `868faff`, and this is now the only one.

## Design

- **The UI.** The window is a JavaFX `WebView` showing HTML/CSS/JS from
  `app/src/main/resources/tornado-perf/web`. The page talks to its backend only through
  `window.pywebview.api` (the name it was written with); a small shim gives it those calls, backed by
  Java (`Bridge`, `Api`). Every call runs on a worker thread and returns a Promise, so the window never
  blocks. No server, no network.
- **The data.** The compatibility matrix, install help, app recipes and the agent's `tools.json` are
  resources in `core/src/main/resources/tornado-perf`.
- **The numbers.** Tests compare the results with frozen expected results on the same inputs
  (`core/src/test/resources/parity/README.md`; `docs/DEVELOPING.md#expected-results-of-the-tests`): TornadoPulse
  statistics and analyses on two profiler logs, device parsing on four `tornado --devices` outputs, the
  compatibility-matrix answers, advisor findings on recorded sessions, the Compare table and hints,
  before/after, "Copy as command" (POSIX and Windows quoting), TornadoViz (metrics, tables and every
  chart's data) on six bytecode logs, the session view's per-task correlation and the async-profiler
  flame graph. Runs and traces use the stand-in TornadoVM launcher and application in `testdata`
  (small Python scripts), and a real JVM where it matters (copy its command, attach with JFR, trace it).
- **The command line.** `tornado-perf` (the `--json` documents are the contract used by TornadoInsight
  and CI scripts, docs/CLI_CONTRACT.md); its help, usage errors and JSON formatting are checked against
  frozen fixtures.
- **The agent API.** `tornado-perf mcp` (an MCP server on stdin/stdout for AI agents) and
  `tornado-perf agent tools|call` serve the tools in `tools.json` (`AgentApi`, `McpServer`; see
  docs/AGENT_API.md). Every run takes the measurement lock in the session folder, so the window, the
  command line and agents never measure at the same time.

Modules: `pulse` (TornadoPulse analysis and charts as Plotly JSON), `viz` (TornadoViz: bytecode log
parser and charts), `core` (discovery, settings,
sessions, cleanup, baselines), `cli` (the `tornado-perf` command line, its agent API and HTML reports; no JavaFX),
`app` (JavaFX window and bridge API).

Dependencies (runtime): Jackson (Apache-2.0) and Plotly.js (MIT) for the command line; the window adds
OpenJFX (GPLv2 with the Classpath Exception), which the packages do not ship. Tests: JUnit 5 (EPL-2.0, not shipped).

## Build, test, run

Needs JDK 21 or later and Maven.

```bash
cd java
mvn package                 # build and test (on Linux without a display: xvfb-run -a mvn package)
./run.sh                    # start the app from the build
./run.sh --self-test        # load the UI, call the bridge, print {"ok": true, ...}
./tornado-perf system       # the command line (tornado-perf.cmd on Windows)
./tornado-perf --json run --target ptx:0:0 -- -cp app.jar demo.Main 1024
```

The launcher also takes a command (`./run.sh system`): with a command, `-h` or `--json` it is the
command line; otherwise it opens the window (which also takes `--settings FILE`).

## Package

`jpackage` builds for the OS it runs on, with its own trimmed Java runtime (no JDK needed by users):

```bash
./package.sh                # macOS / Linux: app image in java/target/dist
./package.sh installer      # macOS .dmg, Linux .deb (needs fakeroot; TYPE_LINUX=rpm for .rpm)
package.cmd installer       # Windows .msi (needs the WiX Toolset)
```

The Linux app image is about 175 MB, most of it JavaFX's WebKit. It has two launchers: the app, and
`tornado-perf` (the command line; in `bin/` on Linux, `Contents/MacOS/` on macOS, next to the app's
`.exe` on Windows, where it is a console program).

Each `.deb`/`.rpm` gets the release `<commit count>.git<commit>` (`0.1.0-412.git0c5a0f7`), so a newer build
installs as an upgrade; set `RELEASE=` to choose one. The count comes from the clone: build from a full clone
(a shallow one counts fewer commits, and its package would be older to apt).

The `.deb` (`sudo apt install ./tornadovm-performance-toolkit_0.1.0-*_amd64.deb`) installs into
`/opt/tornadovm-performance-toolkit`, puts `tornado-perf` on the PATH (`/usr/bin`, through
`update-alternatives`) and the app in the desktop menu (Development). It also installs on servers without
a desktop. Its dependencies name both the Ubuntu 24.04 packages and the older ones (Ubuntu 22.04, Debian 12),
including GTK 3 and OpenGL for the window. The control file and scripts are in `jpackage/linux`.

## Status

Ported (same method names and results as `api.py`):

| Area | Bridge methods |
|---|---|
| System and settings | `get_system` (devices, JDK, tool cards with the compatibility matrix), `get_settings`, `save_settings`, `choose_path`, `open_path`, `examples` |
| Sessions | `list_sessions`, `get_session`, `delete_session`, `delete_sessions`, `cleanup_plan`, `export_session` (environment values hidden, JFR scrubbed), `import_into_session` (profiler logs, session zips), `set_baseline`, `clear_baseline` |
| TornadoPulse | `pulse_view` (all charts and tables), `pulse_csv` |
| TornadoViz | `viz_view` (task graph dependencies, memory timeline, object flow, memory usage, bytecode tables) |
| Traces and JVMs | `start_trace` (your own start command, TornadoVM's settings through `JAVA_TOOL_OPTIONS`; ready by URL, port or output; workload; stop on exit, after the workload, after a time or when asked), `stop_trace`, `prepare_collect` and `finish_collect` (applications started elsewhere), `list_jvms`, `jvm_command` (copy a running JVM's command), `start_attach` (JFR on a running JVM) |
| Sweeps | `start_sweep` (input sizes or a parameter as an argument, a JVM option or a TornadoVM setting; ranges like `128..2048x2`), `get_sweep` (table, crossover points, best device per value, chart), `rerun` of a sweep |
| Reports and vendor tools | `save_report` (self-contained HTML, Plotly.js inlined, opens offline), `open_artifact` (JFR in JDK Mission Control, Nsight Systems, VTune, RGP, else the default application), `launch_tool_gui` |
| My apps | `list_apps` (recipes shipped with the toolkit and your own in `<data folder>/recipes`, found folders and models, problems in words), `save_app_values`, `record_app` (a trace at the chosen depth, the app's own switches for the profiler and bytecode log), `app_view` (the app's own numbers, phases, task graphs and device time per step, e.g. per token) |
| GPU servers | `start_remote` (runs `tornado-perf` on the server over your own `ssh`, copies the session and its child sessions back as a tar stream: plain files and folders inside the session only), `job_status`, `remote_list`, `remote_fetch` |
| Runs | `start_run` (one device, or a comparison of several), `run_status`, `cancel_run`, `rerun` (sessions from elsewhere show their command first), `get_goals`, `goal_tools` |
| Projects | `list_projects`, `get_project`, `create_project` (Maven, Gradle, JAR, classes folder), `save_project`, `delete_project`, `create_example_project` (MatMul.java, compiled for the Java that runs it) |
| Findings and comparisons | `advise` (every rule of the advisor, same texts and TornadoInsight prompts), `get_comparison` (table, hints, charts), `get_diff` (before/after against the baseline or the previous run), `profile_command` ("Copy as command") |

Runs support every launch mode (classpath, `.java`/`.class` file compiled for the Java that runs it,
JAR, module, own command, JMH), the three launchers (tornado, java + TornadoVM's flags, plain java),
repetitions and warm-up, timeouts and cancel, and these data sources: TornadoVM profiler, bytecode
log (with the TornadoViz summary), generated kernels, JFR (with the hot-method summary), async-profiler,
JMH results, and the vendor profilers that launch the application: Nsight Systems, VTune, uProf, perf and
rocprofv3 (with their kernel and hot-function summaries), plus the guided Radeon GPU Profiler capture.
Attaching to a running JVM works with JFR and async-profiler.

The window has a menu bar (File, View, Help; on macOS in the system menu bar, with "Go" for
the pages).

Every bridge method the page calls exists (a test checks `app.js` against the Java bridge), and so does
every `tornado-perf` command: `system`, `project`, `run`, `compare`, `sweep`, `app`, `trace`,
`collect`, `jvms`, `attach`, `report`, `gate`, `remote`, `baseline`, `goals`, `rerun`, `advise`, `diff`,
`import`, `sessions` (list and delete) and `validate`.
