# Agent API (exploration)

How an AI agent can run the profiling itself and decide what to do next: which goal or tool to run,
which device or input size to try, and what to change in the code. Status: implemented in both editions
(`tornado-perf mcp`, `tornado-perf agent`); see §8.

## 1. What an agent can do today, and where it gets stuck

An agent with a shell can already drive `tornado-perf --json` ([CLI_CONTRACT.md](CLI_CONTRACT.md)):
goals, run/compare/sweep, `advise`, `diff`, `rerun`, baselines, `gate`. The advisor was built
with LLM-assisted changes in mind: findings have `prompt_context`, the affected `tasks[].method`, a
`next` goal and `try_it` experiments. Measured with the stand-in TornadoVM of the tests, the gaps
are:

| Problem | What happens today |
|---|---|
| **Long runs** | `run`/`compare`/`sweep` block until done, with no progress on stdout. Agent tools time out (often 2–10 min), and a GPU sweep takes longer. Killing `tornado-perf` (SIGTERM) **leaves the profiled program running** (it has its own process group) and the session stays `running` forever. |
| **What to try next** | `next` names a goal, not the command: the agent has to work out the kind (`compare`/`sweep`), the targets, and for a size sweep a `{size}` placeholder. `try_it.kind` is only text. |
| **Errors** | Several errors bypass the JSON error document: an unknown target, a missing application or `diff … latest` with nothing to compare print plain text on stderr and nothing on stdout, although `--json` was given. A missing session shows a raw `[Errno 2] … session.json`. There are no error codes and no list of valid values. |
| **Output size** | `system --json` is ~39 KB, one `run --json` ~10 KB (the full session and every finding's long texts, `prompt_context` included). A loop of 10 steps fills a lot of the context window. |
| **Before/after** | A run without a project (`-- -cp … Main`) has no "previous run": `rerun` returns no `diff` unless a baseline was set. Whether a change beats the noise is only in the `summary` text. |
| **Safety** | The CLI runs whatever is given: any classpath, `trace --shell`, `--jvm=-javaagent:…`, `remote HOST`. That is right for a person, but an agent should choose *what to measure*, not *what to execute*. (A re-run of an imported session already needs `--trust`.) |

## 2. Options

| | A. MCP server over stdio | B. Agent JSON layer on the CLI | C. Library API |
|---|---|---|---|
| What | `tornado-perf mcp`: the host (Claude Code, an IDE, other MCP clients) starts it and calls typed tools | `tornado-perf agent call TOOL '{json}'` (or `--json` extended) | `import tornado_perf_core.agent` / a Java class |
| Discovery | Tools with JSON Schemas, server `instructions`, resources | `agent tools` prints the same definitions | Docstrings |
| Long runs | One process lives across calls: start, poll, progress notifications, cancel | One process per call: it has to block until done | In-process |
| Who can use it | Any MCP host, any language | Any agent with a shell | Python (or Java) code only |
| Cost | A small JSON-RPC loop (no network port, no new dependency) | Little; but still blocking | None, but no agent uses it directly |

These are layers rather than rivals: C holds the logic, A and B are transports. MCP over stdio
fits the owner's rules (no listening port: the host starts the process and talks on its
stdin/stdout) and is the only one where a long profile does not block the agent.

**Recommendation:** one agent layer in each edition's core (C), served mainly as an **MCP server
over stdio** (A), with the same tools also available from the command line (B) for agents that only
have a shell and for scripting. The `--json` contract stays as it is for TornadoInsight and CI; the
agent layer is a separate, versioned surface (`"agent_api": 1`) built on the same core.

## 3. What the agent sees

Tool definitions are data: [`agent/tools.json`](../java/core/src/main/resources/tornado-perf/agent/tools.json)
(names, descriptions, JSON Schemas, MCP annotations), so both editions serve the same tools.

| Tool | Input (main fields) | Output |
|---|---|---|
| `environment` | `refresh`, `host` | targets (`key`, label, type, backend), TornadoVM/JDK found, installed/missing profilers, the server's limits. ~2 KB. With `host`: that server's devices |
| `goals` | `kind` | goals with the question, the `kind` they need (run/compare/sweep), whether they work here |
| `projects` | `host` | registered applications (main class, args, known TornadoVM tasks, `buildable`); with `host`: those of that server |
| `apps` | – | applications with a recipe (`tornado-perf app`, e.g. jitLLM): depths, settings with the values found here, problems |
| `record_app` | `app`, `depth`, `settings`, `wait_s`, `dry_run` | records the app with its recipe; the result adds the app's own metrics and phases |
| `jvms` | – | running JVMs of this user (pid, main class, TornadoVM or not) |
| `attach` | `pid`, `goal` (`quick`/`java`), `duration_s`, `wait_s` | records the JVM with JFR for `duration_s` (at most the time limit); returns like `start_profile` |
| `start_profile` | `kind`, `targets`, `goal` or `tools`; one of `project` / `app` / `from_session`; `args`, `tasks`, `repeat` (default 3, 1 for sweeps), `max_repeat` (adaptive), `warmup`, `sweep`, `tool_options` (`{"nsight-systems": {"trace": "cuda,nvtx,osrt"}}`, as `--tool-option`); `build`; `host`; `wait_s`; `dry_run` | the result (below) if it finishes within `wait_s`, else `status: running` + progress. `dry_run`: launches, time limit, the program, and the equivalent `tornado-perf` command |
| `job_status` | `session`, `wait_s`, `log_lines` | progress (`done`/`total`, current launch, recent output) or the result |
| `cancel` | `session` | stops the session and its program |
| `findings` | `session`, `min_severity`, `limit`, or `finding` (+ `sources`) | one line per finding (id, severity, impact, fix, methods); with `finding`: the full finding incl. `explanation`, `evidence`, `snippet`, `prompt_context`, and `code`: the lines to change in the program's Java sources (below) |
| `rerun` | `session`, `changes` (`args`, `jvm_options`, `tasks`, `repeat`, `max_repeat`, `warmup`, `tool_options`, merged with the original's), `build`, `compare_with` | as `start_profile`; the result has `diff` against the original session (or the pinned baseline, or `compare_with`). A session from a remote host runs there again; an app recording is recorded again |
| `diff` | `after`, `before` (default: baseline or previous run) | before/after metrics, per task, `wall_change`, `significant`, `test` (below) |
| `sessions` | `project`, `kind`, `limit` | recent sessions |
| `baseline` | `session`, `action` | pin/clear/show the reference run |
| `read_output` | `session`, `pass`, `tail`, `grep` | the program's output lines |

A finished run's result (about 2–3 KB):

```json
{"agent_api": 1, "session": "…", "kind": "run", "status": "completed",
 "target": {"key": "ptx:2:0", "label": "PTX 2:0 · NVIDIA GeForce RTX 3070"},
 "wall_time_s": 0.3965, "repetitions": 3, "noise_cv": 0.02,
 "breakdown": {"task_graph_ms": 28.8, "executions": 5,
               "share": {"kernel": 0.042, "copy_in": 0.139, "copy_out": 0.007, "dispatch": 0.003, "compile": 0.017},
               "first_to_warm": 20.0, "kernels": [{"task": "compute.mxm", "method": "demo.MatMul.matrixMultiplication", "time_ms": 1.2}]},
 "findings": [{"id": "transfers-dominate", "severity": "high", "impact": 0.7, "title": "Data transfers dominate",
               "fix": "Copy read-only inputs once with DataTransferMode.FIRST_EXECUTION, …", "methods": ["demo.MatMul.matrixMultiplication"]}],
 "diff": {"against": "previous", "wall_change": -0.63, "significant": true, "summary": "Wall time improved by 63.1%.", "metrics": […]},
 "next_actions": [
   {"tool": "start_profile", "arguments": {"from_session": "…", "goal": "breakdown", "kind": "run"}, "why": "Data transfers dominate: See every transfer and allocation"},
   {"tool": "findings", "arguments": {"session": "…", "finding": "transfers-dominate"}, "why": "Details and prompt_context of the top finding, for a code change."},
   {"tool": "rerun", "arguments": {"session": "…"}, "why": "After changing the code (and rebuilding), run again: the result has a before/after diff."}],
 "equivalent_command": "tornado-perf run --target ptx:2:0 --goal quick --task compute.mxm --repeat 3 -- -cp … demo.Main"}
```

- **`next_actions`** turns the advisor's `next` goals and `try_it` experiments into ready-made
  calls with the kind and targets filled in (devices → `compare` on every target, size → `sweep`
  with plain Java, noisy → `rerun` with `repeat: 5`). When a call needs something only the agent
  knows, it says so (`"needs": "args with a {size} placeholder …"`).
- **Errors** are `{"error": {"code", "message", "hint", "valid", "fix", "retryable"}}`, with
  `isError: true` in MCP. Codes: `invalid-argument`, `unknown-target|goal|session|project|finding`,
  `goal-needs-kind`, `app-missing`, `cannot-run`, `policy-denied`, `untrusted-session`,
  `limit-exceeded`, `busy`, `not-finished`. Example: an unknown target returns the valid keys;
  `goal: devices` with `kind: run` returns `fix: {"tool": "start_profile", "arguments": {…, "kind": "compare"}}`.
- **Is a change real?** `diff.test` is Welch's t-test on the logarithms of the measured wall times
  of the launches: `ratio` after/before with its 95% interval `ci95`, `p_value`, and `significant`
  (p < 0.05 and at least 3% change). Runs and comparisons measure 3 launches by default for this;
  with single launches the advisor's rule of thumb is used and the result says so.
- **Code hints.** For findings that map onto TornadoVM API calls, `findings` with `finding` returns
  `code.edits`: file, line, the line as it is, the suggested line and when it applies; plus
  `code.kernels`, where the affected Java methods are declared. Covered:
  `transfers-dominate`/`repeated-transfers` (`DataTransferMode.EVERY_EXECUTION` →
  `FIRST_EXECUTION` for inputs, `UNDER_DEMAND` for results), `first-run-cost`
  (`plan.withPreCompilation()`), `plan-rebuilt` (task graphs and plans created in a loop),
  `wrong-default-device` (`plan.withDevice(TornadoExecutionPlan.getDevice(d, i))` with the fastest
  device), `fp64-on-gpu` (`double`/`DoubleArray` in the kernel) and `low-occupancy`/`device-idle`
  (`setLocalWork(wg, …)` with the work-group size from the program's arguments, or a `WorkerGrid` and
  `withGridScheduler` where there is none; the next action sweeps `wg`). For `low-occupancy`,
  `device-idle` and `java-faster`, a kernel with no `@Parallel` loop (and no `KernelContext`) runs as
  one GPU thread: the hint marks its outer loop. For `not-accelerated`, kernel parameters that are
  arrays of objects or collections are named, with TornadoVM's types to use instead. For `kernel-bound`
  (a GPU kernel with 80% or more of the time and no vendor profile), the kernel's declaration, unless
  it already uses `KernelContext`: rewrite it with tiles in local memory. A kernel that already uses `KernelContext` gets the next step instead (more outputs per thread, deeper tiles, the device's matrix operations); the finding's own text does the same when the generated kernel (`tornado-kernels`) uses local memory. The sources are the project's
  folder, the program's working folder, or `sources` (inside the allowed folders).
- **Machine load.** A result warns when the machine was busy before the measurement (load average
  above half the CPUs), as other programs may have disturbed the numbers.
- **Size**: every result is trimmed to `max_output_chars` (12 000) by shortening its longest lists,
  and says which lists were shortened (`truncated`). Long texts are behind `findings` with
  `finding` and `read_output`.
- **MCP resources** for clients that use them: `tornado-perf://goals`, `tornado-perf://environment`,
  `tornado-perf://session/{id}` (the full session) and `tornado-perf://session/{id}/advice` (the
  contract's `advice` document).

## 4. A profiling loop

From [`examples/agent/mcp_loop.py`](../examples/agent/mcp_loop.py), run as a test against the
stand-in TornadoVM (`tests/data/fake_tornado.py`; the "source code" of the stand-in program is a
flags file next to it):

1. **Question → setup.** `environment` lists the devices; `goals` the questions.
2. **First run.** `start_profile {app, targets: [ptx:2:0], goal: quick, tasks, repeat: 3, wait_s: 0}`
   returns `status: running` at once; `job_status {wait_s: 60}` with a progress token streams
   `notifications/progress` ("launch 2/3") and returns the result: transfers take 70% (high).
3. **Next run, chosen from the result.** The first `next_action` (goal `breakdown`, same program and
   device) runs and confirms it, adding `repeated-transfers`.
4. **What to change.** `findings {finding: transfers-dominate}` returns `prompt_context`: the
   evidence, the method `demo.MatMul.matrixMultiplication`, the suggested change and a TornadoVM
   example (`DataTransferMode.FIRST_EXECUTION`).
5. **Change and verify.** The agent edits and rebuilds the program, then `rerun {session}`:
   `diff.wall_change = -0.63`, `significant: true` (Welch's t-test over the 3 launches, p < 0.05),
   copy-in −90%, and `transfers-dominate` is gone.
6. **Keep it.** `baseline {action: set}`: later runs and `gate` compare with it.
7. **Next question.** `start_profile {from_session, kind: sweep, goal: size, targets: [java, ptx:2:0],
   args: ["--size", "{size}"], baseline_args: ["--sequential"], sweep: {values: "64,1024"}}`:
   the crossover (from size 1024 the GPU beats plain Java) and the fastest target per size.

## 5. Long runs, cancellation, limits

- **Asynchronous by default.** `start_profile`/`rerun`/`record_app` start the profile in the server
  and wait at most `wait_s` (default 20 s, capped by `max_wait_s`, 60 s). `job_status` waits again.
  The session is on disk from the start, so the desktop app shows it too. A build (`build: true`)
  runs before that, within its own limit.
- **Progress.** With an MCP `progressToken`, the server sends `notifications/progress`
  (`done`/`total` launches, or runs of a comparison/sweep).
- **Cancellation.** MCP `notifications/cancelled` stops *waiting* (no answer is sent); the profile
  goes on, and `cancel` stops it (the program's whole process tree). When the client closes stdin,
  calls in progress answer with what they have; then, as on SIGTERM/SIGHUP, every running profile
  is cancelled: no program is left behind. The command line does the same when it is interrupted.
- **One measurement at a time, on the whole machine.** Every run, comparison step and trace takes
  the measurement lock of the session folder (`.measure.lock`, an operating-system file lock: it is
  released when a process ends, even by a crash). The desktop app, the command line and agent
  servers all take it; a run that finds it taken waits (`pending`, with a message saying for which
  session). The agent API does not wait: it answers `busy` (retryable) with the session that
  measures. Before each measurement the machine's load is recorded in the session.
- **Runs of other processes.** A profile another process runs is reported as `running` with
  `elsewhere: true` (it can be waited for, not cancelled from here): known exactly when that process
  holds the lock or is an agent server (`agent-owner.json`), otherwise judged by the time limit of
  its launches. A session left behind by a process that died is reported as `interrupted`.
- **Builds.** `build: true` on `start_profile` or `rerun` builds a registered Maven or Gradle
  project first, with the command the toolkit derives from the project (its wrapper, else `mvn
  -q -DskipTests compile` / `gradle -q classes`), never one from the agent; within
  `max_build_seconds` (900 s). A failure is a `build-failed` error with the compiler's messages
  (`details.problems`). The result's `next_actions` propose `rerun` with `build: true` for projects.
- **Remote hosts.** `host` on `environment`, `projects` and `start_profile` runs `tornado-perf` on a
  GPU server over the user's ssh, only on hosts the person allowed (`--allow-host`). There the
  agent runs projects registered on that server and sessions recorded there (no programs given by
  path, builds or JVM options); the job (`remote-…`) is polled with `job_status`, and the session
  is copied here when it ends. Next actions of such a session run on the same host. Cancelling stops
  the local ssh; the remote run ends within its time limit.
- **Machine-wide.** A second lock, `/tmp/tornado-perf-measure.lock` (`%ProgramData%\tornado-perf\measure.lock`
  on Windows, created writable for every user), keeps measurements with different session folders
  apart too: other users, other settings files. The folder lock is always taken first, so two
  processes never wait for each other. `TORNADO_PERF_MACHINE_LOCK` (Java also the system property
  `tornado.perf.machineLock`) names another file, or turns it off when empty; the tests use their own.
- **The GPU's state (NVIDIA).** Laptop GPUs run at a fraction of their clock on battery, in quiet power
  modes or when hot: on the RTX 5080 Laptop the same kernel took 590 ms one day and 1010 ms the next,
  with `nvidia-smi` showing P4 at 1492 of 3090 MHz and two hours of thermal and power capping since
  boot. Runs on NVIDIA devices record `nvidia-smi -q` just before and after their launches
  (`environment.gpu`: performance state, SM clock and its maximum, power draw and limit, temperature,
  throttle counters), and sample the GPU every 0.5 s while the launches run (one `nvidia-smi
  --query-gpu ... --loop-ms` process; `environment.gpu.sampled`: busy time, median SM clock while busy
  against the maximum). `throttled_s` is the time a throttle reason was active **while the GPU was
  busy** (utilisation of 30% or more). The driver's counters are kept (`counters_s`) but not used: on
  the RTX 5080 Laptop both SW counters grew by 10 s in 10 s with the GPU idle, so every run looked
  held back. The agent's run summary shows the state, with the busy clock and a `note` when the
  GPU was held back for 0.5 s or more (a state, not a warning: a laptop GPU under load is usually at its
  power limit). `diff` speaks up only when the two runs worked in different states (`gpu_state`).
- **Per device (opt-in).** `TORNADO_PERF_LOCK_SCOPE=device` (Java also the system property
  `tornado.perf.lockScope`) takes both locks per device instead (`.measure-cuda-0-0.lock`,
  `/tmp/tornado-perf-measure-cuda-0-0.lock`; an app recording, which may run on any device, takes a
  `host` lock and every device's, in a fixed order), for
  machines with several GPUs where throughput matters more than the last few percent. Runs on
  different devices then measure at the same time; the agent's `busy` concerns only the devices a
  profile uses, and builds do not wait. Each session records the measurements on other devices that
  overlapped it (`environment.lock: "device"`, `environment.concurrent`: device and session), and
  `diff` adds `concurrent` and says in its summary that the numbers may be disturbed. Overlaps come
  from the locks held at a run's start and end, and from `.measure-overlaps.jsonl` in the sessions
  folder, where each per-device measurement writes its start and end: a run that starts and ends
  inside another counts too. On the rog, CUDA on the RTX 5080 took 5.0-5.6 s per launch while HIP ran
  on the Radeon 890M, against 2.7 s alone (+83%), and before the log only the HIP run knew. Both
  editions use the same file names and log, so they exclude and see each other per device too.
- **Adaptive repetitions.** `max_repeat` (CLI `--max-repeat N`): after `repeat` measured launches,
  the run keeps launching, up to `max_repeat`, until the mean wall time is known within 1% (standard
  error / mean); the pass records `adaptive` (`stopped`: `precise` or `limit`). The launch budget
  counts `max_repeat`.
- **Inconclusive before/after.** When a change is not significant yet (p < 0.2, fewer than 9 launches)
  or was measured with single launches, the first next action re-measures the new version with more
  launches (adaptively, 5 to 15) and compares it with the same reference (`rerun` with `compare_with`).
- **Attach.** `jvms` and `attach` record a running JVM of the same user with JFR, which loads no code
  into it; async-profiler (goal `java`) loads a native agent and is left out unless the policy sets
  `attach_agents`. The recording lasts at most the time limit; `allow_attach: false` turns it off.
- **App recipes.** `apps` and `record_app` record applications the toolkit has a recipe for (their
  own start commands). Settings that are folders or files (the app's folder holds the launcher
  that runs) take only the values found, a listed choice, or a path in the allowed folders.
- **What may run** ([`AgentPolicy`](../java/core/src/main/java/uk/ac/manchester/tornado/perf/core/AgentPolicy.java);
  set with `--policy FILE` (TOML/JSON) and flags):
  - registered projects (`tornado-perf project create`, a person's step) and sessions recorded
    on this machine; never sessions imported or fetched from elsewhere (except on their own host);
  - programs given by path (`app`) from the folder the server was started in, or the
    `--allow-root` folders instead; none with `--projects-only`. Only Java programs (classpath +
    main class, JAR, `.java`/`.class` file): no shell commands, no traces other than app recipes,
    no environment variables;
  - JVM options that load or run code are refused (`-javaagent`, `-agentpath`, `-XX:OnError`, `@argfiles`, …);
  - a time limit per launch (`max_run_seconds`, 900 s) and a launch budget per profile
    (`max_launches`, 60: (warm-up + repeat) × devices × values);
  - `dry_run` shows the program, the launches and the equivalent command without running anything.

## 6. Both editions

Both editions serve the same tools with the same arguments, results and error codes.

| | Python edition | Java edition |
|---|---|---|
| Logic | `tornado_perf_core/agent/` (`api.py`, `policy.py`, `errors.py`, `stats.py`, `hints.py`, `build.py`, `remote.py`) over `Runner`, `advisor`, `comparison`, `sweeps`, `baselines` | `core/…/AgentApi.java`, `AgentPolicy`, `AgentError`, `AgentStats`, `AgentHints`, `AgentBuild`, `AgentRemote` over the existing `Runner`, `Advisor`, `Comparison`, `Sweeps`, `Baselines` |
| Tools | `agent/tools.json` | the same file, packaged as a resource by `core/pom.xml` (like the TOML files: one source of truth) |
| MCP | `agent/mcp.py`, standard library only | `McpServer.java`, JSON-RPC with Jackson (already a dependency); no MCP library |
| CLI | `tornado-perf mcp`, `tornado-perf agent tools\|call` | the same commands (`AgentCli.java`), the same help texts and error documents (`tools/make_cli_parity.py`) |
| Measurement lock | `measure_lock.py` (`fcntl.lockf`, `msvcrt` on Windows) | `MeasureLock.java` (`FileChannel.lock`): the same file and the same kind of lock, so the two editions wait for each other (`MeasureLockTest`) |
| Sessions | same folders and format | same folders and format: an agent's sessions show in either app |
| Tests | `tests/test_agent_api.py`, `tests/test_cli_errors.py` | `AgentApiTest`, `MeasureLockTest`, `CliTest` (parity); and `test_end_to_end_loop_over_stdio[java]` drives the Java server through the loop of `examples/agent/mcp_loop.py` when it is built |

The `--json` contract (TornadoInsight, CI) keeps its documents: `mcp` and `agent` are new commands,
errors gained `error_code`, and `agent call` errors add `error_detail`.

## 7. Using it

```bash
tornado-perf mcp                           # an MCP server for the folder you work in
tornado-perf mcp --projects-only --allow-host me@gpu-server
tornado-perf --json agent call start_profile '{"project": "…", "targets": ["ptx:0:0"], "goal": "quick"}'
```

Claude Code (`.mcp.json` in the project, or `claude mcp add tornado-perf -- tornado-perf mcp`):

```json
{"mcpServers": {"tornado-perf": {"command": "tornado-perf", "args": ["mcp"]}}}
```

## 8. Status

Both editions: implemented and tested. Python: `tests/test_agent_api.py` and `tests/test_cli_errors.py`
on Python 3.10 and 3.13, including the official MCP Python client. Java: `AgentApiTest`,
`MeasureLockTest` and the command-line parity test. The loop in `examples/agent/` runs against
either edition's server. Not yet: Windows (not run; the lock uses `msvcrt` / `LockFileEx` there),
and more sessions with a real agent host (one so far, below).

On real hardware (December 2026), with the command line and the example in `examples/matmul`
(`--transfers=every` against `--transfers=once`, 3 launches each):

| Machine | Edition | Result |
|---|---|---|
| Linux, RTX 5080 Laptop, TornadoVM 8.1.0 (CUDA) | Java (`.deb`) | Copy-in −99% (485 ms → 4 ms); wall time −7% to −13%, "a real change" (p = 0.002). |
| macOS, M4 Pro, TornadoVM 8.2.0 (Metal) | Java (`.app`) and Python | Copy-in −87% (7.5 ms → 1 ms, shared memory); wall time −4.7% (p = 0.035), mostly run-to-run variation. |

What this changed in the toolkit: `diff` on the command line gives the statistical verdict (not only
the agent's `diff`); the `tornado` launcher runs with the JDK the toolkit reports (a shell or Settings
JDK of another version made a JDK 22+ TornadoVM refuse to start); a JDK home given with a
`Contents/Home` it does not have is corrected, and Settings refuse a JDK home without `bin/java`; a
launcher that rejects the program's arguments (`--positional` with options) says to use `--params`.

A real agent (Claude Code over MCP, the packaged Java app on the M4 Pro) was asked to profile
`MatMul 2048 100` on the GPU, fix what slows it down, recompile and show the before/after. It read
the breakdown (kernel 91.5% of the run), rewrote the kernel with `KernelContext` tiles in local
memory, copied the inputs once and compiled before the timed loop: 3.75 s → 2.21 s (−41%, "a real
change"). Asked to go on, it used Metal's simdgroup matrix operations: 1.30 s (kernel 3078 → 733 ms,
about 0.56 → 2.3 TFLOP/s). It checked the results (checksums, and element by element against the
previous kernel) and said what it could not check. Two gaps it showed, now closed in both editions:
the advisor had no finding for a run where the kernel itself takes the time (the agent got there on
its own; now `kernel-bound`, with a code hint at the kernel), and the agent ran the `tornado`
launcher by hand for the plain-Java check, which rejected `--sequential` (the `environment` tool now
says to run plain Java with `start_profile` and the target `java`). Checked afterwards on the M4 Pro with goal
kernels: the original kernel gets the tiling advice (kernel 96% of the time), the simdgroup kernel the
next-step advice (93%; the generated Metal code declares `threadgroup` arrays). A second session on the
simdgroup version, with that advice (local memory and matrix units already used), made each
simdgroup compute 32x32 of C from 8x8 tiles read directly from device memory, with no local-memory
staging or barriers: kernel 743 → 352 ms (about 2.3 → 4.9 TFLOP/s), wall time −29% (p < 0.001, 3
and 5 launches). It compared two designs by hand first, passing the program's options with
`--params` as the `environment` tool says, and kept the one that was faster and gave identical output.

On CUDA (RTX 5080 Laptop, TornadoVM 8.1.0, the Linux `.deb`), the same request on the original
program went in two steps. First the copies: A and B copied once instead of 100 times (242 ms of
copies) and the kernel compiled before the timed loop. Then, with the kernel at 81% of the time
(`kernel-bound`), a 32x32 `KernelContext` tiled kernel in shared memory: kernel 880 → 588 ms
(−33%), wall time −8% (p = 0.011, "a real change"), energy 33.7 → 22.1 J (−34%, NVML); from the first
profile, time inside TornadoVM 1913 → 798 ms. It kept the naive kernel behind `--kernel=naive`, fell
back to it for sizes that are not a multiple of 32, and named the next steps the advisor gives (more
outputs per thread; copying C back only when needed). Its correctness check was weaker than on Metal:
one checksum element, not the whole matrix, which it said.

A second CUDA session ran the kernels goal (Nsight Systems) and compared the tiled and the naive kernel.
It showed four gaps, closed since in both editions: with Nsight Systems' kernel times the advisor said
nothing about the kernel (now `kernel-bound`, noting that Nsight Systems records times, not causes);
each profile waited minutes for `nsys stats` (the report is now converted once, not for every report);
`diff` compared a run under Nsight with one without it without saying so (it now names different
tools); and a sweep could not use the kernels goal (a run goal now profiles every sweep value, and the
agent's sweep rows give each value's sessions and kernel times). The example now prints
`matrix_sum` and `matrix_digest`, so a device run can be checked against plain Java as a whole. On
the RTX 5080 the 32x32 tiled kernel was not clearly faster than the naive one (p = 0.18, 3 launches
each).

## 9. Decisions and what is still open

Decided (December 2026), as recommended in the review of the open questions:

| Question | Decision |
|---|---|
| CLI errors | `--json` errors are always the error document, with a stable `error_code` (additive to contract 1); an interrupted CLI stops its program and saves the session as `cancelled`. Both editions. |
| Traces, attach, remote | App recipes (`record_app`) and remote hosts from an allowlist; no arbitrary traces, no attach. |
| Building | `build: true` builds registered Maven/Gradle projects with a derived command; `build-failed` with the compiler's messages. |
| Default policy | The server's working folder is allowed; `--projects-only` for locked-down setups. |
| MCP tasks | Later: the session/job model maps onto them when the main hosts support them. |
| Noise | 3 launches by default; Welch's t-test on log wall times (p-value, 95% interval). |
| Hardware sharing | A measurement lock in the session folder, taken by every process and both editions; machine load recorded. |
| Code changes | Structured hints (file, line, current, suggested) for the findings that map onto API calls; the agent makes the edit. |

Decided next (December 2026), as conservative defaults that are easy to change:

| Question | Decision |
|---|---|
| Attach | `jvms` and `attach`: JVMs of the same user, JFR only by default (async-profiler with `attach_agents`), within the time limit. |
| Lock scope | A machine-wide lock in a shared place besides the folder lock (`TORNADO_PERF_MACHINE_LOCK` to move or turn it off). Per device only as an opt-in (`TORNADO_PERF_LOCK_SCOPE=device`), with overlapping runs recorded and flagged by `diff`: runs on separate GPUs still share the CPU, memory and PCIe, and before/after verdicts need undisturbed runs. |
| Adaptive repetitions | Not inside one run: an inconclusive before/after proposes re-measuring with 9 launches against the same reference (`compare_with`). |
| More code hints | Work-group sizes (`setLocalWork`, `WorkerGrid`, `GridScheduler`) and a `wg` sweep. |

Then: adaptive repetitions within one run (`max_repeat`, the 1% rule above) and code hints for
`@Parallel` loops and kernel parameter types.

Still open:

1. **Windows**: not run yet (the locks use `msvcrt` / `LockFileEx`; the machine lock lives in
   `%ProgramData%`).
2. **More real agent sessions**: three sessions (two on Metal, one on CUDA, section 8) led to good
   changes; a session that uses Nsight Systems' kernel metrics, and programs other than matrix
   multiplication, are not tried yet. The agent compared
   design variants by hand; a sweep already does this for variants the program selects with an
   argument (`args: ["--kernel={kernel}"]`, `sweep.param: "kernel"`, `values: ["simd", "tiled"]`), and
   the `start_profile` description now says so.
3. **Several GPUs in one machine**: decided (the machine-wide lock by default, per device as an
   opt-in, section 5); not tried yet on a machine with several GPUs.
