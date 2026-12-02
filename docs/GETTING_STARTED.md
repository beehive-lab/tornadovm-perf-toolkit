# Getting started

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

## 0. Install and check the machine

Follow the install steps in the [README](../README.md), then check what the toolkit finds:

```bash
tornado-perf system
```

The output lists your TornadoVM devices (for example `ptx:0:0`, `opencl:1:1`) and which profilers are
ready. If TornadoVM is not found, set `TORNADO_SDK` or choose the SDK folder in **Settings**.

**No TornadoVM yet?** In the app, open **Home → A recording → Sample profile** and
**Sample bytecodes** to see what the analyzers show.

## 1. Create a project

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

### Already have a start command? Trace it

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

## 2. First run: did it run on the accelerator?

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

## 3. Compare devices: where should it run?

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

## 4. Drill down on the best device

Choose the goal **Why is this kernel slow?**. It adds the generated kernels and the vendor
profiler for that device when one is installed (**System** shows what is available):

- Nsight Systems for NVIDIA with PTX;
- VTune for Intel GPUs and CPUs;
- RGP, rocprofv3 or uProf for AMD.

The goal **Java side** records JFR (and async-profiler) for the host. In the session, **Device kernels** lists the kernels measured by
the vendor tool. **Correlation** joins TornadoVM tasks, device kernels and Java methods. **Open**
on an artifact opens the report in the vendor's own GUI.

## 5. Change the code, re-run, compare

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

## 6. Automate it

Everything is available as JSON for scripts and CI (see [CLI_CONTRACT.md](CLI_CONTRACT.md)). For
example, this fails a CI job when wall time grows by more than 5% against a baseline run:

```bash
tornado-perf diff <baseline-session> latest --fail-above 0.05
```

Every profiling form has **Copy as command**: it shows the `tornado-perf` command for
exactly that profile, so a setup you tried in the app can go straight into a script or CI.
