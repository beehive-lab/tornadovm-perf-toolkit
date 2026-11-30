# TornadoVM Performance Toolkit — tutorial and options reference

![Tour of the toolkit](images/toolkit-tour.gif)

*The tour uses simulated devices; rebuild it with `python tools/make_tour.py`.*

This page explains how to use the toolkit and lists every option. For a first walk-through, see
[GETTING_STARTED.md](GETTING_STARTED.md).

---

## 1. Concepts

| Term | Meaning |
|---|---|
| **Target** | Where code runs: a TornadoVM device (`ptx:0:0`, `opencl:1:1`, `spirv:0:0`, … as `backend:driver:device`) or **Plain Java** (`java`), the baseline without acceleration. |
| **Data source / tool** | What is recorded: the TornadoVM profiler, bytecode log, generated kernels, JFR, async-profiler, vendor profilers (Nsight Systems, VTune, uProf, perf, rocprofv3, RGP), JMH results. |
| **Session** | One recorded run (or comparison, sweep, trace, attach, import) stored as a folder; see [SESSION_FORMAT.md](SESSION_FORMAT.md). |
| **Project** | A saved application setup (classpath, main class, arguments, tasks) with its run history. Used by **Run**. |
| **Trace** | Runs *your own* start command with TornadoVM's profiler switched on via `JAVA_TOOL_OPTIONS`. Traces with the same name form a history. |
| **Finding** | A bottleneck the advisor detected, with evidence, impact, a fix and an example. |

**Which page to use**

| Your situation | Page |
|---|---|
| A Java program you can describe as classpath + main class (or a JAR) | **Run** (projects, comparisons, sweeps) |
| An app you start with a script, a server command, Maven/Gradle, tests, or an app that starts Java internally | **Trace** |
| An app that is already running and must not be restarted | **Attach** (JVM data only) |
| Started from the IDE or a container | **Trace → Start the application yourself** |
| Files you already have (profiler logs, bytecode logs, `.jfr`, `.nsys-rep`, …) | **Sessions → Import file**, **TornadoPulse**, **TornadoViz** |

---

## 2. Example: MatMul with the TornadoVM profiler

`examples/matmul/MatMul.java` multiplies two `size × size` matrices.
- `--sequential`: run plain Java.
- `--transfers=every` (default) or `--transfers=once`: copy the inputs to the device every time, or only once. This is the before/after demo.
- Its TornadoVM task is `s0.t0`.

### a) With a TornadoVM SDK (the `tornado` launcher)

1. **Get started → Use the MatMul example**. The project is created and compiled when TornadoVM and `javac` are found.
2. **Run**: select a GPU, tick *TornadoVM profiler* and *bytecode log*, set 3 repetitions and 1 warm-up, then **Start**.
3. **Open session → Findings / TornadoVM**.
4. Change the arguments to `1024 20 --transfers=once`, press **Re-run**, and open **Before/after**.

### b) Without an SDK, with TornadoVM JARs shipped by another app (e.g. jitLLM Desktop)

```bash
JDK=/path/to/jdk/Contents/Home; LIB="/Applications/jitLLM Desktop.app/Contents/Resources/runtime/lib"
```

```bash
mkdir -p ~/tornado-matmul/classes && "$JDK/bin/javac" -cp "$LIB/*" -d ~/tornado-matmul/classes examples/matmul/MatMul.java
```

```bash
tornado-perf trace --name matmul --source tornado-profiler --source tornado-bytecodes --source tornado-kernels --source jfr -- "$JDK/bin/java" --enable-native-access=ALL-UNNAMED --add-modules=jdk.incubator.vector -cp "$HOME/tornado-matmul/classes:$LIB/*" MatMul 1024 20
```

Repeat with `--transfers=once` added and the same `--name`. The new session's **Before/after** tab compares
the two. The same works on the **Trace** page; tick *Run through the shell* so `$JDK`, `$LIB` and `$HOME` are expanded.

---

## 3. Pages and their options

### Get started
Steps of the everyday loop, a summary of this machine, sample results (no TornadoVM needed), and
the MatMul example.

### System
- **Machine / TornadoVM / Java** cards, **Execution targets** (key, device, backend, vendor, type,
  runtime, default).
- **Tool cards**, grouped into the TornadoVM, JVM and device layers. Each card has one of four states:

| State | Meaning |
|---|---|
| ready | installed and fully supports at least one target |
| partial | installed, but only part of the data is available for these targets (e.g. host side only) |
| incompatible | installed but cannot profile any detected target (with the reason) |
| not installed | install steps and a link to the vendor's guide |

"Support per device" shows, for each target, the status, what is captured, and whether that rule
has been verified on real hardware. **Re-scan** detects everything again.

### Run
Launches an application the toolkit can describe: classpath + main class, a JAR, a module, a free
command, or JMH.

| Option | Meaning |
|---|---|
| **Project** | Choose a saved setup, or create one: **New from folder…** (Maven `pom.xml` / Gradle `build.gradle(.kts)`: classpath from the build tool, main classes from the sources), **New from JAR…** (Main-Class from the manifest), **MatMul example**. *History* lists the project's sessions. |
| **Targets** | One target = a run; several = a **comparison** (run one after another). *Plain Java* runs without TornadoVM instrumentation. |
| **Tools** | Data sources for this run; badges show support for the selected targets; vendor tools that cannot profile them are disabled. RGP shows a guided capture. |
| *Run vendor profilers in the same launch* | Off (default): TornadoVM/JVM sources run in one launch and every vendor profiler in its own, so vendor overhead does not distort TornadoVM timings. On: one launch (at most one vendor profiler). |
| **Name** | Session name prefix. |
| **Launch mode** | `classpath` (Classpath + Main class), `jar`, `module` (`module/main.Class`), `command` (free command with `{tornado_flags}`, `{jvm_options}`, `{device}`, `{args}`), `jmh` (benchmarks JAR + JMH options; TornadoVM flags go to the forked benchmark JVMs). |
| **Start with** | `tornado launcher` or `plain java + TornadoVM flags` (from `tornado --printJavaFlags`; JMH always uses this). |
| **Application arguments** | Passed to `main`; `{device}` is replaced by the target's `driver:device`; `{size}`/`{name}` are sweep placeholders. |
| **Argument style** | `--params "…"` (TornadoVM launcher's application parameters) or positional. |
| **Tasks to place on the target device** | `graph.task` names (learned from earlier runs and offered as checkboxes) → `-D<graph.task>.device=<driver:device>`. Leave empty if the application picks its device itself. |
| **Measured repetitions** | Launches whose wall time is measured; the session reports the median and the variation. |
| **Warm-up launches** | Launches before the measured ones, not measured. |
| **JVM options** | Extra JVM options. |
| **Baseline (plain Java) extra arguments** | Added for the Plain Java target only (e.g. `--sequential`). |
| **Working directory** | Where the application starts. |
| **Sweep a parameter** | Turns the run into a sweep (see Sweeps). *Parameter*, *Values* (`128, 256` or `128..4096x2`), *Where*: placeholder `{parameter}` in the arguments / JVM option template with `{value}` / run setting (`warmup_runs`, `repetitions`). |

While running: live output, elapsed time, **Cancel**; then **Open session / comparison / sweep**.

### Trace
Profiles *your* start command, unchanged.

| Option | Meaning |
|---|---|
| **Copy from a running app…** | Lists running JVMs and copies the exact Java command of one (JVM options, classpath, main class, arguments, working directory). Leftover profiler settings and `--parent-pid` are removed. A ready URL is suggested when the arguments name a port. |
| **Presets** | Program · Server + workload · Maven / Gradle · Tests (fill the fields only). |
| **Record** | TornadoVM profiler (`tornado.profiler`, `tornado.log.profiler`, `tornado.profiler.dump.dir`) · bytecode log (`tornado.dump.bytecodes.dir`) · generated kernels (`tornado.printKernel`, `tornado.print.kernel.dir`) · JFR (`-XX:StartFlightRecording`, one file per JVM). |
| **Name** | Traces with the same name form a history (Before/after, Re-run). |
| **Start command** | Exactly as typed in a terminal. Leading `NAME=value` sets environment variables; `~` is expanded. |
| *Run through the shell* | For pipes, `&&`, `$VARIABLES`. |
| **Working directory** | Where the command starts. |
| **Ready when** | right away · a URL answers · a port opens (`[host:]port`) · a line appears in the output (text or regex). The toolkit refuses to start if something already answers at that URL/port. |
| **Workload** | Command run through the shell once ready (e.g. `curl` requests, a load-test script). |
| **Stop** | when the application exits · after the workload · after a time (seconds after ready) · when you press **Stop & collect**. Stopping is clean: JFR is saved, then the process tree gets SIGTERM, then is killed if it hangs. |
| **Start the application yourself** | Shows the settings for IntelliJ/Eclipse VM options, a macOS/Linux terminal, PowerShell and Docker (plus a file for the output if needed). Run the app, stop it, press **Collect**. |

The session's target is detected from the profiler data (device and backend). If no JVM reported
`Picked up JAVA_TOOL_OPTIONS`, the session says so.

### Attach
For a JVM that is already running: **Find running JVMs**, choose *Record for (seconds)* and JFR
and/or async-profiler, then **Attach**. The Java / host data is split into *running Java code*,
*native code* (e.g. TornadoVM waiting for the GPU driver) and *idle*. TornadoVM's own profiler
cannot be enabled in a running JVM; use Trace for that.

### Sessions
List of sessions (comparisons and sweeps group their runs). **Import file…** (profiler log, bytecode log,
`.jfr`, `.nsys-rep`, `.rgp`, collapsed stacks, JMH JSON, session `.zip`) · **Fetch from server…**
(list and copy sessions from a GPU server over SSH).

Session tabs:

| Tab | Content |
|---|---|
| Overview | target, tools, TornadoVM/JDK versions, folder; message; application output (last lines); launches (command, exit code, wall time); artifacts (**Open** uses the vendor GUI where possible); **Open folder**, **Import artifact…**, **Export…** (zip), **Save HTML report…**, **Delete** |
| Findings | advisor findings (see section 4), each with **Try it**, **Copy for TornadoInsight**, **Docs** |
| Before/after | change against the previous run of the same project/trace and device (noise-aware), kernel time per task |
| JMH | benchmark scores (JMH runs) |
| TornadoVM | profiler totals, tasks with Java methods → **Open in TornadoPulse / TornadoViz** |
| Java / host | JFR (busy/native/idle, GC, JIT, your code, hot and native methods), async-profiler flame graph, host hot methods from VTune/uProf/perf |
| Device kernels | kernels measured by Nsight Systems / VTune / rocprofv3 |
| Correlation | TornadoVM tasks joined with device kernels and host samples |

**Re-run** repeats the run, comparison, sweep or trace with the same setup.

### Compare
Pick a comparison (or several runs): wall time, **speedup vs plain Java**, kernel / transfers /
dispatch, first-vs-warm ratio, GC, energy; observations; findings per device; charts.

### Sweeps
Pick a sweep. You get the crossover summary ("from size N the GPU beats plain Java / the CPU") or the best value per device, wall time per value and device (chart and table), and **Re-run**.

### TornadoPulse and TornadoViz
Open a profiler log (`--dumpProfiler` output or Pulse CSV) or a bytecode log; the time unit can be changed; tabs per chart; *Save CSV…*.

### Settings
TornadoVM SDK folder, JDK home, sessions folder, GPU servers (SSH destinations and the
`tornado-perf` command on them), and a location for each tool (an executable or install folder). Empty
fields mean automatic detection. The theme switch (**Auto / Light / Dark**) is at the bottom of the sidebar.

---

## 4. Findings

| Id | Finding | Fires when |
|---|---|---|
| `not-accelerated` | Code is not running on the accelerator | `[Bailout] … sequential implementation` in the output, or no kernels recorded |
| `problem-too-small` | Problem too small for the GPU | kernel share < 10% of steady-state time and transfers + dispatch exceed kernel time |
| `transfers-dominate` | Data transfers dominate | copy-in + copy-out > 40% of steady-state TornadoVM time |
| `repeated-transfers` | Same data copied every execution | `TRANSFER_HOST_TO_DEVICE_ALWAYS` of an object in several executions |
| `first-run-cost` | First execution much slower | first / warm execution > 5× |
| `plan-rebuilt` | Kernels compiled again and again | compilation in more than half of the executions |
| `dispatch-overhead` | Many small kernels | dispatch > 20%, or every kernel < 20 µs per execution |
| `wrong-default-device` | Default device is not the fastest | in a comparison, another device is ≥10% faster |
| `java-faster` | Plain Java faster than every device | in a comparison |
| `energy` | Fastest device not the most energy-efficient | ≥15% less energy on another device |
| `fp64-on-gpu` | Double precision on a GPU with slow FP64 | generated kernels use double on a non-datacentre GPU |
| `low-occupancy`, `device-idle`, `memory-bound` | Kernel limited by occupancy / stalls / memory | vendor metrics of kernels with ≥10% of device time |
| `gc-pressure` | GC slows the host side | GC > 10% of wall time |
| `idle-recording`, `no-gc` | Attach: mostly idle / no GC | idle > 90% / no collections |
| `noisy`, `single-run` | Measurements vary / measured once | variation > 10% / one repetition |

Thresholds are listed in `advisor.THRESHOLDS`. The JSON form of every finding has a `prompt_context`
for TornadoInsight's LLM-assisted code transformation.

---

## 5. Command line (`tornado-perf`)

Global options: `--json` (one JSON document, see [CLI_CONTRACT.md](CLI_CONTRACT.md)) · `--settings FILE` ·
`--tornado-sdk DIR`.

| Command | Purpose |
|---|---|
| `system` | hardware, TornadoVM devices, tool availability |
| `project create PATH [--name N] [--no-build-tool]` · `project list` · `project show ID` | projects |
| `run --target KEY [run options] [-- APP]` | one target |
| `compare --target KEY … [run options] [-- APP]` | several targets |
| `sweep --target KEY … --param P --values V [--where arg\|jvm\|setting] [--template T] [run options] [-- APP]` | sweeps |
| `trace [trace options] -- COMMAND` | trace your own command |
| `collect prepare NAME [--source S]…` · `collect finish SESSION` | apps started elsewhere |
| `jvms` · `jvms --command-of PID` | list JVMs · print a JVM's start command |
| `attach --pid PID [--tool jfr\|async-profiler]… [--duration S]` | record a running JVM |
| `rerun SESSION` | repeat a run / comparison / sweep / trace |
| `advise SESSION` | findings |
| `diff BEFORE AFTER\|latest [--fail-above F]` | before/after; exit 2 on regression |
| `report SESSION --html FILE` | HTML report |
| `gate --target KEY [--baseline ID\|ZIP] [--threshold F] [--report FILE] [--save-baseline ZIP] [run options] [-- APP]` | CI regression check |
| `remote HOST run\|compare\|sweep\|attach\|trace … ` · `remote HOST list` · `remote HOST fetch SESSION` | capture on a GPU server over SSH |
| `import FILE [--tool T]` · `sessions [--project ID]` | import, list |
| `validate [--out DIR] [--include-unsupported] [run options] [-- APP]` | check every tool/target combination on this machine |

**Run options** (run, compare, sweep, gate, validate):

| Option | Meaning |
|---|---|
| `--project ID` | use a project's setup instead of `-- APP` |
| `--tool T` | data source (repeatable; default `tornado-profiler`) |
| `--task G.T` | place a task on the target device (repeatable) |
| `--jvm OPT` | extra JVM option (repeatable) |
| `--repeat N` · `--warmup N` | measured repetitions · warm-up launches |
| `--positional` | pass app arguments positionally instead of `--params` |
| `--combine` | vendor profilers in the same launch |
| `--launcher tornado\|java` | start with the launcher or plain java + TornadoVM flags |
| `--baseline-arg A` | extra argument for the plain-Java run (repeatable) |
| `--jmh JAR` | run JMH benchmarks (JMH options after `--`) |
| `-- APP` | `-cp CP MAIN ARGS` · `-jar JAR ARGS` · `-m MODULE ARGS` · `MAIN ARGS` |

**Trace options**: `--name`, `--command` (or after `--`), `--shell`, `--cwd`, `--source` (repeatable:
`tornado-profiler`, `tornado-bytecodes`, `tornado-kernels`, `jfr`), `--ready-url` / `--ready-port` /
`--ready-log`, `--workload`, `--stop exit|after-workload|after-time|manual`, `--duration S`,
`--group ID`.

Standalone analyzers: `tornadovm-pulse PROFILE [--csv OUT] [--html OUT] [--unit ns|us|ms|sec]` and
`tornadoviz LOG [--html OUT] [--csv OUT]`. Desktop app: `tornadovm-perf-toolkit [--import FILE] [--session ID] [--settings FILE] [--debug] [--self-test]`.
