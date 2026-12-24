# TornadoVM Performance Toolkit: user guide

![Tour of the toolkit](images/toolkit-tour.gif)

*The tour uses simulated devices.*

1. [Getting started](#getting-started): the development cycle on the MatMul example, step by step.
2. [Reference](#reference-concepts-pages-and-options): the concepts, every page and option, the findings and
   the command line.
3. [In CI and on GPU servers](#in-ci-and-on-gpu-servers): a performance gate in your CI, and profiling on a
   remote GPU server.

The `--json` documents of the command line are specified in [CLI_CONTRACT.md](CLI_CONTRACT.md), the session
folders in [SESSION_FORMAT.md](SESSION_FORMAT.md), and the API for AI agents in [AGENT_API.md](AGENT_API.md).

## Getting started

This guide follows the development cycle:

**1 · Java profiling** (find what to accelerate) → **port to TornadoVM** → **2 · TornadoVM profiling**
(measure, find the bottleneck, change the code, re-run, compare)

It uses the bundled `MatMul` example (`examples/matmul/MatMul.java`). The same steps apply to your
own Maven or Gradle project. In the app everything starts from **Home** and the two sections
**1 · Java profiling** and **2 · TornadoVM profiling**: choose *what*, *where* and (for TornadoVM) a
*goal*; the goal decides what is recorded.

### Before porting: Java profiling
Profile the plain Java version of your program in **1 · Java profiling** (JFR and async-profiler, no
TornadoVM needed). The **Hot spots** tab and the finding *Candidate for TornadoVM: …* show the
methods worth accelerating; **Copy for TornadoInsight** hands one to its LLM-assisted port.

```bash
tornado-perf run --target java --launcher plain --goal java -- src/com/example/matmul/MatrixMultiplication.java 1024
```

A single `.java` file is compiled for you (with the other `.java` files of its folder); a `.class`
file or `-cp CLASSES com.example.Main` work too. In the app: **Java code → Program → File…**.

### 0. Install and check the machine

Install a JDK 21 or later and the toolkit (the [README](../README.md#install) lists the packages for each system),
and TornadoVM with the backends of your machine
([TornadoVM installation](https://tornadovm.readthedocs.io/en/latest/installation.html)). The toolkit uses the JDK
in `TORNADO_PERF_JAVA_HOME`, else `JAVA_HOME`, else `java` on the `PATH` (the macOS app reads them from your login shell); the programs it profiles run on the JDK
you give them (or TornadoVM's). The desktop window also needs the system's web engine, which macOS and Windows 11
include; on Linux it is WebKitGTK 4.1 ([README](../README.md#install) has the command for each system). Then check what
the toolkit finds:

```bash
tornado-perf system
```

The output lists your TornadoVM devices (for example `ptx:0:0`, `opencl:1:1`), which profilers are ready,
and whether the desktop window can run (`Window`). If TornadoVM is not found, set `TORNADO_SDK` or choose the SDK folder in **Settings**.

**No TornadoVM yet?** In the app, open **Home → A recording → Sample profile** and
**Sample bytecodes** to see what the analyzers show.

### 1. Create a project

A project remembers how to launch your application and keeps its run history.

- **The example:** *Home → Java code → MatMul example*. The app copies `MatMul.java` to your
  data folder and compiles it when it finds TornadoVM's API JAR and `javac`. Otherwise it shows the
  `javac` command to run.
- **Your application:** *2 · TornadoVM profiling → Java code → From folder…* (a Maven or Gradle project; the runtime
  classpath is taken from the build tool and the main classes from the sources) or *New from JAR…*.

From the command line:

```bash
tornado-perf project create path/to/my-maven-project
```

#### Already have a start command? Trace it

If you start your application with a script, a server command, `java -jar`, Maven/Gradle or tests,
use **2 · TornadoVM profiling → An application** instead of describing it as a project. Paste the command exactly as you run it, choose
what to record, and for servers choose *Ready when* (e.g. a URL answers), a *Workload* (e.g. `curl`
requests in a loop) and *Stop after the workload*. The toolkit switches TornadoVM's profiler on
through `JAVA_TOOL_OPTIONS`, so your command stays unchanged.

```bash
tornado-perf trace --name llm --goal quick --ready-url http://127.0.0.1:8080/ --workload "./send-requests.sh" --stop after-workload -- ./start-server.sh --port 8080
```

Starting it from IntelliJ or a container instead? *An application → Start it yourself* shows
the VM options or environment variable to use; run the app, stop it, and press **Collect**.

An application that is **already running** cannot get TornadoVM's profiler switched on afterwards;
**A running JVM** records it with JFR (Java side) only.

### 2. First run: did it run on the accelerator?

In **2 · TornadoVM profiling → Java code**, choose the goal **Quick check** (or **Where does the time go?** to
add the bytecode log), pick your GPU and press **Start**. Use 3 measured repetitions (and in
Advanced, 1 warm-up launch) to get a median and see the noise.

Then open the session:

- **Findings** shows a high-severity finding first if TornadoVM fell back to plain Java.
- **TornadoVM** shows the kernel, transfer and dispatch times per task.
- Most findings have a **Run next** button: it opens the profiling page with the same target and the
  goal that answers the next question.
- The tasks found (`s0.t0` for MatMul) now appear as checkboxes in TornadoVM profiling, so you choose
  which tasks to place on the device instead of typing their names.

```bash
tornado-perf run --project <id> --target ptx:0:0 --goal breakdown --repeat 3 --warmup 1
```

### 3. Compare devices: where should it run?

Choose the goal **Which device?**. Every device is selected; keep **Plain Java**, the multi-core
CPU and each GPU, then press **Start comparison**. Plain Java uses the *Plain Java extra arguments*
(Advanced; `--sequential` for MatMul).

The **Compare** page shows:

- the wall time and the speedup against plain Java;
- where the time goes on each device (kernel, transfers, dispatch, compilation);
- findings per device, such as *problem too small for the GPU*, *transfers dominate*, or *the
  default device is not the fastest*.

```bash
tornado-perf compare --project <id> --goal devices --target java --target opencl:1:1 --target ptx:0:0
```

With small inputs (try `MatMul 128 20`), the CPU or even plain Java often wins. With larger inputs
(`MatMul 2048 20`), the GPU pulls ahead.

To find the exact point, run a **size sweep**:

1. Choose the goal **From which input size?**.
2. Set the application arguments to `{size} 20` and the input sizes to `128..4096x2`.
3. Select plain Java, the CPU and the GPU, then press **Start sweep**.

The **Sweeps** page shows the size from which each device beats plain Java, and from which the GPU
beats the CPU.

From the command line, give the application with the `{size}` placeholder:

```bash
tornado-perf sweep --goal size --values 128..4096x2 --target java --target opencl:1:1 --target ptx:0:0 --task s0.t0 --baseline-arg=--sequential -- -cp classes MatMul {size} 20
```

### 4. Drill down on the best device

Choose the goal **Why is this kernel slow?**. It adds the generated kernels and the vendor
profiler for that device when one is installed (**System** shows what is available):

- Nsight Systems for NVIDIA with PTX;
- VTune for Intel GPUs and CPUs;
- RGP, rocprofv3 or uProf for AMD.

The goal **Java side** records JFR (and async-profiler) for the host. In the session, **Device kernels** lists the kernels measured by
the vendor tool. **Correlation** joins TornadoVM tasks, device kernels and Java methods. **Open**
on an artifact opens the report in the vendor's own GUI.

### 5. Change the code, re-run, compare

MatMul's default `--transfers=every` copies the input matrices to the device in every execution.
The advisor reports *Data transfers dominate* and suggests `DataTransferMode.FIRST_EXECUTION`.

0. On the session of the current version, press **Set as baseline**. Every later run of this
   project on this device is compared with it (without a baseline: with the previous run).
1. Change the application argument to `--transfers=once`. In your own code, apply the fix
   shown in the finding.
2. Press **Re-run** on the session.
3. Open **Before/after** (*Against the baseline*). It shows the change in wall time, kernel, copy-in/out and dispatch time,
   and kernel time per task. It also says whether the difference is larger than the measurement
   noise.

```bash
tornado-perf baseline set <session-id>
```

```bash
tornado-perf rerun <session-id>
```

```bash
tornado-perf diff <before-session> latest
```

**Copy for TornadoInsight** on a finding copies a structured description of the problem (evidence,
affected Java methods, suggested change, example code). TornadoInsight's LLM-assisted
transformation can use it as input. Re-run afterwards to verify the change.

### 6. Automate it

Everything is available as JSON for scripts and CI (see [CLI_CONTRACT.md](CLI_CONTRACT.md)). For
example, this fails a CI job when wall time grows by more than 5% against a baseline run:

```bash
tornado-perf diff <baseline-session> latest --fail-above 0.05
```

Every profiling form has **Copy as command**: it shows the `tornado-perf` command for
exactly that profile, so a setup you tried in the app can go straight into a script or CI.

## Reference: concepts, pages and options

### 1. Concepts

| Term | Meaning |
|---|---|
| **Target** | Where code runs: a TornadoVM device (`ptx:0:0`, `opencl:1:1`, `spirv:0:0`, … as `backend:driver:device`) or **Plain Java** (`java`), the baseline without acceleration. |
| **Data source / tool** | What is recorded: the TornadoVM profiler, bytecode log, generated kernels, JFR, async-profiler, vendor profilers (Nsight Systems, VTune, uProf, perf, rocprofv3, RGP), JMH results. |
| **Session** | One recorded run (or comparison, sweep, trace, attach, import) stored as a folder; see [SESSION_FORMAT.md](SESSION_FORMAT.md). |
| **Project** | A saved application setup (classpath, main class, arguments, tasks) with its run history. Used for *Java code*. |
| **Goal** | What you want to find out (*Quick check*, *Where does the time go?*, *Which device?*, …). The goal decides what is recorded, so you pick a question instead of a list of tools. |
| **Trace** | How *an application* is profiled: your own start command runs with TornadoVM's profiler switched on via `JAVA_TOOL_OPTIONS`. Traces with the same name form a history. |
| **Baseline** | A run you pinned as the reference. Later runs of the same project/application on the same device are compared with it instead of the previous run. |
| **Finding** | A bottleneck the advisor detected, with evidence, impact, a fix, an example and a **Run next** goal. |

**The app in one picture**

| Sidebar | What it is for |
|---|---|
| **Home** | The development cycle: **1 · Java profiling** and **2 · TornadoVM profiling**, *Already have a recording?*, recent sessions. |
| **1 · Java profiling** | Find what to accelerate: your plain Java application with JFR and async-profiler. No TornadoVM needed. |
| **2 · TornadoVM profiling** | Analyze the accelerated application: My apps (jitLLM, …), or your TornadoVM program with a goal (quick check, time breakdown, devices, input sizes, kernels, energy). |
| **Results**: Sessions, Compare, Sweeps | Everything recorded, grouped by project and application; findings, before/after, baselines. |
| **Analyzers**: TornadoPulse, TornadoViz | Open profiler and bytecode logs directly. |
| **Setup**: System, Settings | Devices and tools on this machine; paths, GPU servers. |

The menu bar has **File** (Open recording…, Add file to this session…, Export session…, Save HTML
report…, Open sessions folder, Quit), **View** (every page, theme, Reload; called **Go** on macOS,
next to the system's own Edit and View menus) and **Help** (tutorial, getting started, command line,
report an issue, About). On macOS it is the system menu bar.

**The development cycle**
1. **Java profiling:** profile the plain Java version. The hot methods of your own code are the
   candidates; the finding *Candidate for TornadoVM: …* names them, with a sketch of the port and
   **Copy for TornadoInsight**.
2. Port the hot loop to TornadoVM (by hand or with TornadoInsight's LLM-assisted transformation).
3. **TornadoVM profiling:** profile the accelerated version. Pin a good run as the baseline, change,
   re-run, compare.

**What to choose in step 1 (What)**

| Your situation | What |
|---|---|
| A Java program you can describe as classpath + main class, a JAR, a module or JMH benchmarks | **Java code** (projects, device comparisons, sweeps) |
| An app you start with a script, a server command, Maven/Gradle, tests, or an app that starts Java internally | **An application** |
| Started from the IDE or a container | **An application → Start it yourself** |
| An app that is already running and must not be restarted | **A running JVM** (in 1 · Java profiling) |
| Files you already have (profiler logs, bytecode logs, `.jfr`, `.nsys-rep`, …) | **Home → A recording**, **Sessions → Import file**, **TornadoPulse**, **TornadoViz** |

---

### 2. Example: MatMul with the TornadoVM profiler

`examples/matmul/MatMul.java` multiplies two `size × size` matrices.
- `--sequential`: run plain Java.
- `--transfers=every` (default) or `--transfers=once`: copy the inputs to the device every time, or only once. This is the before/after demo.
- Its TornadoVM task is `s0.t0`.

#### a) With a TornadoVM SDK (the `tornado` launcher)

1. **Home → Java code**, then **MatMul example**. The project is created and compiled when TornadoVM and `javac` are found.
2. Goal **Where does the time go?**, select a GPU, set 3 repetitions (Advanced: 1 warm-up launch), then **Start**.
3. **Open session → Findings / TornadoVM**. Press **Set as baseline**.
4. Change the arguments to `1024 20 --transfers=once`, press **Re-run**, and open **Before/after** (*Against the baseline*).

#### b) Without an SDK, with TornadoVM JARs shipped by another app (e.g. jitLLM Desktop)

```bash
JDK=/path/to/jdk/Contents/Home; LIB="/Applications/jitLLM Desktop.app/Contents/Resources/runtime/lib"
```

```bash
mkdir -p ~/tornado-matmul/classes && "$JDK/bin/javac" -cp "$LIB/*" -d ~/tornado-matmul/classes examples/matmul/MatMul.java
```

```bash
tornado-perf trace --name matmul --goal breakdown -- "$JDK/bin/java" --enable-native-access=ALL-UNNAMED --add-modules=jdk.incubator.vector -cp "$HOME/tornado-matmul/classes:$LIB/*" MatMul 1024 20
```

Repeat with `--transfers=once` added and the same `--name`. The new session's **Before/after** tab compares
the two. The same works in the app with **2 · TornadoVM profiling → An application**; tick *Run through the shell* (Advanced) so `$JDK`, `$LIB` and `$HOME` are expanded.

---

### 3. Pages and their options

#### Home
*What do you want to profile?* Four cards (Java code, An application, A running JVM, A recording),
the recent sessions, and *How it works* with a summary of this machine. A recording opens a file,
or the sample profile and bytecode log (no TornadoVM needed).

#### My apps
Applications the toolkit knows how to profile, each through a **recipe** (a TOML file). A recipe
holds:
- how the app starts;
- how it switches TornadoVM's profiler and bytecode log on (jitLLM's launcher overrides
  `JAVA_TOOL_OPTIONS`, so its recipe uses jitLLM's own `--profiler` and `--print-bytecodes`);
- where the app writes its own metrics;
- how to name the **steps** of a run.

A step is one pass over the app's task graphs: for jitLLM, one forward pass, i.e. one token,
named *prefill* or *decode*.

**jitLLM**:
- **Settings:** the jitLLM folder (found in `~/repositories/jitLLM` or `~/jitLLM`), the model (the
  `.gguf` files in `~/models`, smallest first), the prompt and the number of tokens. The settings
  are remembered.
- **Overview:** TornadoVM profiler, jitLLM's own metrics and JFR.
- **Detailed:** adds the bytecode log for TornadoViz, in a short run of 8 tokens.
- **Java side:** JFR only.

**Record** starts the app and opens the session. Its first tab, **Inside the run**, shows:
- the app's own numbers (prefill and decode tokens/s, model load, plan creation, JIT, weight upload);
- the phases with the first, median and p90 device time per step (the first step includes kernel
  compilation);
- a chart of device time per step (kernels, copy-in, copy-out, dispatch, other);
- the task graphs, with numbered ones folded together (`layer_*`);
- links to TornadoPulse and TornadoViz.

TornadoVM's profiler has no timestamps, so steps are laid back to back by device time.

Command line:

```bash
tornado-perf app list
```

```bash
tornado-perf app record jitllm --depth overview --set model=~/models/your-model.gguf --set max_new_tokens=64
```

Your own recipes go in `<data folder>/recipes/*.toml`, next to the sessions folder. A file with
the same `id` replaces a shipped recipe. The shipped one is
`java/core/src/main/resources/tornado-perf/recipes/jitllm.toml`.

#### System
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

#### 1 · Java profiling
Profiles a plain Java program, with no TornadoVM and no GPU needed, to find what is worth accelerating.

1. **What**:
   - *Java code*: one required field, **Program**: a single `.java` file (compiled for you with the
     other `.java` files of its folder, package handled), a `.class` file, a JAR, or a folder (a
     Maven/Gradle project, or compiled classes: then also the main class). **Arguments** are
     optional; everything else is under *Advanced (all optional)*. Runs with plain `java`
     (launcher `plain`). A `.java` file that uses TornadoVM belongs in 2 · TornadoVM profiling,
     where it is compiled against TornadoVM's API. Before launching, the toolkit checks
     that the main class is on the classpath and names the right folder when it is not (e.g. the
     package folder instead of its root);
   - *An application*: your start command, with JFR added to every JVM it starts;
   - *A running JVM*: attach without restarting it.
2. **Where**: this machine, or a GPU server from Settings.
3. **Records**: JFR (hot methods of your code, GC, JIT, threads) and async-profiler (flame graph)
   when it is installed.
4. **Details** and **Start** or **Copy as command** (`tornado-perf run --target java --launcher plain …`).

The session opens on **Hot spots**:
- running Java code, native code and idle time;
- GC and JIT;
- **Your code**: the methods of your application where the samples land;
- hot and native methods, and the flame graph.

The finding **Candidate for TornadoVM** lists the methods with at least 10% of the samples, with a
TaskGraph sketch and **Copy for TornadoInsight**. Its **Run next** opens TornadoVM profiling.

#### 2 · TornadoVM profiling
Profiles the accelerated application. At the top: **My apps** (see above). Below it, *Your TornadoVM
program*, in four steps:

1. **What**: *Java code* or *An application* (a running JVM cannot get TornadoVM's profiler
   afterwards: restart it with the profiler as an application, e.g. with *Copy from a running app…*).
2. **Where**: *This machine* or a **GPU server** from Settings. On a server the profile runs there
   over SSH (`tornado-perf remote HOST …`) and the session is copied back here. A running JVM is
   always local.
3. **Goal**: what you want to find out. The goal decides what is recorded:

| Goal | Question | Java code | An application | A running JVM |
|---|---|---|---|---|
| `quick` · Quick check | Is it running on the accelerator, and what should I look at? | TornadoVM profiler + JFR | profiler + JFR | JFR |
| `breakdown` · Where does the time go? | Kernels, transfers, dispatch or compilation? | profiler + bytecode log | profiler + bytecode log | – |
| `devices` · Which device? | Plain Java, CPU or GPU? | comparison, profiler | – | – |
| `size` · From which input size? | When does the GPU start to pay off? | sweep, profiler | – | – |
| `kernels` · Why is this kernel slow? | Occupancy, stalls, memory, precision | profiler + generated kernels + the vendor profiler for the device | profiler + kernels | – |
| `java` · Java side | Hot methods, GC, JIT, threads (what *1 · Java profiling* records) | JFR + async-profiler | JFR | JFR + async-profiler |
| `energy` · Energy | Which device uses the least energy? | comparison, profiler | – | – |
| `custom` · Custom | Choose the data sources yourself | any | any | JFR / async-profiler |

Tools that are not installed are skipped, so a goal always works with what the machine has. A goal
this machine cannot deliver at all is hidden, with one line saying why: e.g. **Energy** needs power
readings, which TornadoVM gets from NVIDIA GPUs (NVML) and Intel GPUs (SPIR-V, Level Zero), not from
Apple Metal. A goal that works only in part says so: on Metal, *Why is this kernel slow?* shows the
generated kernels, as no vendor profiler exists for it yet.
4. **Details**: the essentials first; **Advanced** holds the rest.

**Start** records; progress shows live output, the elapsed time, **Cancel** (and **Stop & collect**
for applications), then **Open session / comparison / sweep**. **Copy as command** shows the same
profile as a `tornado-perf` command for a terminal, a script, CI or an IDE plugin.

##### Java code
Launches an application the toolkit can describe: classpath + main class, a JAR, a module, a free
command, or JMH.

| Option | Meaning |
|---|---|
| **Project** | Choose a saved setup, or create one: **New from folder…** (Maven `pom.xml` / Gradle `build.gradle(.kts)`: classpath from the build tool, main classes from the sources), **New from JAR…** (Main-Class from the manifest), **MatMul example**. *History* lists the project's sessions. |
| **Device(s)** | One device for a run; *Which device?*, *Energy* and *From which input size?* select several (a **comparison** or a sweep, run one after another). *Plain Java* runs without TornadoVM instrumentation. |
| **Data sources** | Only with the *Custom* goal: badges show support for the selected devices; vendor tools that cannot profile them are disabled. |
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
| **Plain Java extra arguments** | Added for the Plain Java target only (e.g. `--sequential`). |
| **Working directory** | Where the application starts. |
| **Input sizes / Placeholder** | Goal *From which input size?*: values (`128, 256` or `128..4096x2`) put into `{size}` in the arguments. *Advanced → Sweep where*: JVM option template with `{value}` or a run setting (`warmup_runs`, `repetitions`). |

##### An application
Profiles *your* start command, unchanged.

| Option | Meaning |
|---|---|
| **Copy from a running app…** | Lists running JVMs and copies the exact Java command of one (JVM options, classpath, main class, arguments, working directory). Leftover profiler settings and `--parent-pid` are removed. A ready URL is suggested when the arguments name a port. |
| **Presets** | Program · Server + workload · Maven / Gradle · Tests (fill the fields only). |
| **Record** (Custom goal) | TornadoVM profiler (`tornado.profiler`, `tornado.log.profiler`, `tornado.profiler.dump.dir`) · bytecode log (`tornado.dump.bytecodes.dir`) · generated kernels (`tornado.printKernel`, `tornado.print.kernel.dir`) · JFR (`-XX:StartFlightRecording`, one file per JVM). |
| **Name** | Traces with the same name form a history (Before/after, Re-run). |
| **Start command** | Exactly as typed in a terminal. Leading `NAME=value` sets environment variables; `~` is expanded. |
| *Run through the shell* | For pipes, `&&`, `$VARIABLES`. |
| **Working directory** | Where the command starts. |
| **Ready when** | right away · a URL answers · a port opens (`[host:]port`) · a line appears in the output (text or regex). The toolkit refuses to start if something already answers at that URL/port. |
| **Workload** | Command run through the shell once ready (e.g. `curl` requests, a load-test script). |
| **Stop** | when the application exits · after the workload · after a time (seconds after ready) · when you press **Stop & collect**. Stopping is clean: JFR is saved, then the process tree gets SIGTERM, then is killed if it hangs. |
| **Start it yourself** | Shows the settings for IntelliJ/Eclipse VM options, a macOS/Linux terminal, PowerShell and Docker (plus a file for the output if needed). Run the app, stop it, press **Collect**. |

The session's target is detected from the profiler data (device and backend). If no JVM reported
`Picked up JAVA_TOOL_OPTIONS`, the session says so.

##### A running JVM
**Find running JVMs**, choose *Record for (seconds)*, then **Attach** (or **Copy as command**). The
Java / host data is split into *running Java code*, *native code* (e.g. TornadoVM waiting for the
GPU driver) and *idle*. TornadoVM's own profiler cannot be enabled in a running JVM; profile it as
an application for that.

#### Sessions
Sessions grouped by project, by traced application, running JVMs, comparisons and sweeps, and
imports; comparisons and sweeps group their runs. A **baseline** tag marks pinned runs. **Import file…** (profiler log, bytecode log,
`.jfr`, `.nsys-rep`, `.rgp`, collapsed stacks, JMH JSON, session `.zip`) · **Fetch from server…**
(list and copy sessions from a GPU server over SSH).

The **bin** next to a session deletes it (after a confirmation). The bin at the top (**Clean up…**) deletes several sessions at once: tick them, or tick **Failed and cancelled** or
**Older than 30 days**, then **Delete selected**. The confirmation says how many sessions and how
much disk space go. The quick picks leave pinned baselines, running sessions and runs inside a
comparison or sweep you keep unticked; a session you tick yourself is deleted (a baseline is then
cleared, and a comparison or sweep goes with its runs).

Session tabs:

| Tab | Content |
|---|---|
| Overview | target, tools, TornadoVM/JDK versions, folder; message; application output (last lines); launches (command, exit code, wall time); artifacts (**Open** uses the vendor GUI where possible); **Open folder**, **Import artifact…**, **Export…** (zip), **Save HTML report…**, **Delete** |
| Findings | advisor findings (see section 4), each with **Run next** (the profiling page with the same target and the suggested goal), **Try it**, **Copy for TornadoInsight**, **Docs** |
| Before/after | *Against the baseline* when one is set, otherwise *Since the previous run* of the same project/trace and device (noise-aware), kernel time per task |
| JMH | benchmark scores (JMH runs) |
| TornadoVM | profiler totals, tasks with Java methods → **Open in TornadoPulse / TornadoViz** |
| Java / host | JFR (busy/native/idle, GC, JIT, your code, hot and native methods), async-profiler flame graph, host hot methods from VTune/uProf/perf |
| Device kernels | kernels measured by Nsight Systems / VTune / rocprofv3 |
| Correlation | TornadoVM tasks joined with device kernels and host samples |

**Re-run** repeats the run, comparison, sweep or trace with the same setup. **Set as baseline** /
**Clear baseline** pins a completed run or trace as the reference for its project/application and
device.

#### Compare
Pick a comparison (or several runs): wall time, **speedup vs plain Java**, kernel / transfers /
dispatch, first-vs-warm ratio, GC, energy; observations; findings per device; charts.

#### Sweeps
Pick a sweep. You get the crossover summary ("from size N the GPU beats plain Java / the CPU") or the best value per device, wall time per value and device (chart and table), and **Re-run**.

#### TornadoPulse and TornadoViz
Open a profiler log (`--dumpProfiler` output or Pulse CSV) or a bytecode log; the time unit can be changed; tabs per chart; *Save CSV…*.

#### Settings
TornadoVM SDK folder, JDK home, sessions folder, GPU servers (SSH destinations and the
`tornado-perf` command on them), and a location for each tool (an executable or install folder). Empty
fields mean automatic detection. The theme switch (**Auto / Light / Dark**) is at the bottom of the sidebar.

---

### 4. Findings

| Id | Finding | Fires when |
|---|---|---|
| `not-accelerated` | Code is not running on the accelerator | `[Bailout] … sequential implementation` in the output, or no kernels recorded |
| `problem-too-small` | Problem too small for the GPU | kernel share < 10% of steady-state time and transfers + dispatch exceed kernel time |
| `transfers-dominate` | Data transfers dominate | copy-in + copy-out > 40% of steady-state TornadoVM time |
| `repeated-transfers` | Same data copied every execution | `TRANSFER_HOST_TO_DEVICE_ALWAYS` of an object in several executions |
| `first-run-cost` | First execution much slower | first / warm execution > 5× |
| `plan-rebuilt` | Kernels compiled again and again | compilation in more than half of the executions |
| `dispatch-overhead` | Many small kernels | dispatch > 20%, or every kernel < 20 µs per execution |
| `kernel-bound` | The kernel itself takes most of the time | on a GPU, kernel ≥ 80% of steady-state TornadoVM time and no vendor metric that says why (occupancy, stalls, bandwidth; Nsight Systems records kernel times only, Nsight Compute measures those). Advice: tiles in local memory with `KernelContext`; if the generated kernel already uses local memory (`tornado-kernels`; without it, as in goal quick, the advice covers both cases and says goal kernels tells which), more outputs per thread, deeper tiles, and the device's matrix units unless the kernel already uses them (Metal simdgroup, CUDA/PTX wmma/mma, HIP MFMA/WMMA); on Metal, simdgroup matrix operations are named from the first step, since TornadoVM's KernelContext exposes them there |
| `wrong-default-device` | Default device is not the fastest | in a comparison, another device is ≥10% faster |
| `java-faster` | Plain Java faster than every device | in a comparison |
| `energy` | Fastest device not the most energy-efficient | ≥15% less energy on another device |
| `fp64-on-gpu` | Double precision on a GPU with slow FP64 | generated kernels use double on a non-datacentre GPU |
| `low-occupancy`, `device-idle`, `memory-bound` | Kernel limited by occupancy / stalls / memory | vendor metrics of kernels with ≥10% of device time |
| `gc-pressure` | GC slows the host side | GC > 10% of wall time |
| `idle-recording`, `no-gc` | Attach: mostly idle / no GC | idle > 90% / no collections |
| `noisy`, `single-run` | Measurements vary / measured once | variation > 10% / one repetition |

Most findings suggest a goal to run next (`next` in the JSON): e.g. *transfers dominate* →
*Where does the time go?*, *problem too small* → *From which input size?*, *wrong default device* →
*Which device?*, *GC pressure* → *Java side*.

Thresholds are listed in `advisor.THRESHOLDS`. The JSON form of every finding has a `prompt_context`
for TornadoInsight's LLM-assisted code transformation.

---

### 5. Command line (`tornado-perf`)

Global options: `--json` (one JSON document, see [CLI_CONTRACT.md](CLI_CONTRACT.md)) · `--settings FILE` ·
`--tornado-sdk DIR`.

| Command | Purpose |
|---|---|
| `system` | hardware, TornadoVM devices, tool availability |
| `goals` | the goals and where they apply |
| `app list` · `app record APP [--depth overview\|detailed\|java] [--set KEY=VALUE]…` | profile a known app (jitLLM) with its recipe |
| `project create PATH [--name N] [--no-build-tool]` · `project list` · `project show ID` | projects |
| `run --target KEY [run options] [-- APP]` | one target |
| `compare --target KEY … [run options] [-- APP]` | several targets |
| `sweep --target KEY … --param P --values V [--where arg\|jvm\|setting] [--template T] [run options] [-- APP]` | sweeps |
| `trace [trace options] -- COMMAND` | trace your own command |
| `collect prepare NAME [--source S]…` · `collect finish SESSION` | apps started elsewhere |
| `jvms` · `jvms --command-of PID` | list JVMs · print a JVM's start command |
| `attach --pid PID [--goal quick\|java] [--tool jfr\|async-profiler]… [--duration S]` | record a running JVM |
| `rerun SESSION` | repeat a run / comparison / sweep / trace |
| `baseline set\|clear\|show SESSION` | pin a session as the reference for its project/trace and device |
| `advise SESSION` | findings |
| `diff BEFORE AFTER\|latest [--fail-above F]` | before/after; exit 2 on regression |
| `report SESSION --html FILE` | HTML report |
| `gate --target KEY [--baseline ID\|ZIP] [--threshold F] [--report FILE] [--save-baseline ZIP] [run options] [-- APP]` | CI regression check; without `--baseline` it uses the pinned baseline |
| `remote HOST run\|compare\|sweep\|attach\|trace … ` · `remote HOST list` · `remote HOST fetch SESSION` | capture on a GPU server over SSH |
| `import FILE [--tool T]` · `sessions [--project ID]` | import, list |
| `sessions delete [ID]… [--failed] [--older-than 30d\|12h\|2w] [--dry-run] [--yes]` | delete sessions (asks first; rules keep baselines and running sessions) |
| `validate [--out DIR] [--include-unsupported] [run options] [-- APP]` | check every tool/target combination on this machine |

**Run options** (run, compare, sweep, gate, validate):

| Option | Meaning |
|---|---|
| `--project ID` | use a project's setup instead of `-- APP` |
| `--goal G` | what to find out (`tornado-perf goals`); decides the data sources |
| `--tool T` | data source (repeatable; overrides `--goal`; default `tornado-profiler`) |
| `--task G.T` | place a task on the target device (repeatable) |
| `--jvm OPT` | extra JVM option (repeatable) |
| `--repeat N` · `--warmup N` | measured repetitions · warm-up launches |
| `--positional` | pass app arguments positionally instead of `--params` |
| `--combine` | vendor profilers in the same launch |
| `--launcher tornado\|java` | start with the launcher or plain java + TornadoVM flags |
| `--baseline-arg A` | extra argument for the plain-Java run (repeatable) |
| `--jmh JAR` | run JMH benchmarks (JMH options after `--`) |
| `-- APP` | `File.java ARGS` · `File.class ARGS` · `-cp CP MAIN ARGS` · `-jar JAR ARGS` · `-m MODULE ARGS` · `MAIN ARGS` |

**Trace options**: `--name`, `--command` (or after `--`), `--shell`, `--cwd`, `--goal`, `--source` (repeatable, overrides `--goal`:
`tornado-profiler`, `tornado-bytecodes`, `tornado-kernels`, `jfr`), `--ready-url` / `--ready-port` /
`--ready-log`, `--workload`, `--stop exit|after-workload|after-time|manual`, `--duration S`,
`--group ID`.

Standalone analyzers: `tornadovm-pulse PROFILE [--csv OUT] [--html OUT] [--unit ns|us|ms|sec]` and
`tornadoviz LOG [--html OUT] [--csv OUT]`. Desktop app: `tornadovm-perf-toolkit [--import FILE] [--session ID] [--settings FILE] [--debug] [--self-test]`.

## In CI and on GPU servers

`tornado-perf gate` runs your application, compares it with a baseline run, writes an HTML report,
and exits with code **2** when wall time grows by more than the threshold, and by more than the
measured noise. The baseline is a session exported as a `.zip`.

```bash
tornado-perf gate --target ptx:0:0 --task s0.t0 --baseline baseline.zip --threshold 0.05 --report report.html -- -cp target/classes demo.Main 2048
```

On the first run, `baseline.zip` does not exist yet: the gate passes. With `--save-baseline baseline.zip` it
writes one.

### GitHub Actions

The job needs a runner with TornadoVM and the target device (a self-hosted GPU runner). The
repository includes a composite action, `.github/actions/tornado-perf-gate`. This workflow keeps
the baseline from `main` in the Actions cache and checks every pull request against it:

```yaml
name: Performance
on:
  push:
    branches: [main]
  pull_request:

jobs:
  perf:
    runs-on: [self-hosted, gpu]
    steps:
      - uses: actions/checkout@v4
      - run: mvn -q package -DskipTests
      - uses: actions/cache/restore@v4
        with:
          path: tornado-perf-baseline.zip
          key: tornado-perf-baseline-${{ github.run_id }}
          restore-keys: tornado-perf-baseline-
      - uses: beehive-lab/tornadovm-perf-toolkit/.github/actions/tornado-perf-gate@main
        with:
          target: ptx:0:0
          tasks: s0.t0
          app: -cp target/classes demo.Main 2048
          threshold: "0.05"
          save-baseline: ${{ github.ref == 'refs/heads/main' }}
      - uses: actions/cache/save@v4
        if: github.ref == 'refs/heads/main'
        with:
          path: tornado-perf-baseline.zip
          key: tornado-perf-baseline-${{ github.run_id }}
```

Every job uploads `tornado-perf-report.html` as an artifact.

The toolkit repository is private. Workflows in other repositories can use the action only if
the repository's Actions settings allow access from them; otherwise copy the action into your
repository.

### Other CI systems

Install the core packages, then call `tornado-perf --json gate ...` and use the exit code (`0` ok,
`1` error, `2` regression). The JSON output is described in [CLI_CONTRACT.md](CLI_CONTRACT.md).

### Remote GPU servers

When the GPU machine is not the CI runner, or for capturing from your laptop:

```bash
tornado-perf remote me@gpu-server compare --target java --target ptx:0:0 --task s0.t0 -- -cp app.jar demo.Main 2048
```

This runs `tornado-perf` on the server over SSH with your SSH configuration and keys, then copies the
session (with its child runs) into your local sessions folder. `remote HOST list` shows the
server's sessions, and `remote HOST fetch SESSION` copies one. Set `remote_command` in the
settings if `tornado-perf` is not on the server's PATH (for example
`~/.local/bin/tornado-perf`).
