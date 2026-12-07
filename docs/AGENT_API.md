# Agent API (exploration)

How an AI agent can run the profiling itself and decide what to do next: which goal or tool to run,
which device or input size to try, and what to change in the code. Status: design plus a prototype
on the Python edition (`tornado_perf_core.agent`, `tornado-perf mcp`, `tornado-perf agent`). The
Java edition is not changed yet.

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

Tool definitions are data: [`agent/tools.json`](../packages/tornado-perf-core/src/tornado_perf_core/agent/tools.json)
(names, descriptions, JSON Schemas, MCP annotations), so both editions serve the same tools.

| Tool | Input (main fields) | Output |
|---|---|---|
| `environment` | `refresh` | targets (`key`, label, type, backend), TornadoVM/JDK found, installed/missing profilers, the server's limits. ~2 KB |
| `goals` | `kind` | goals with the question, the `kind` they need (run/compare/sweep), whether they work here |
| `projects` | – | registered applications (main class, args, known TornadoVM tasks) |
| `start_profile` | `kind`, `targets`, `goal` or `tools`; one of `project` / `app` / `from_session`; `args`, `tasks`, `repeat`, `warmup`, `sweep`; `wait_s`; `dry_run` | the result (below) if it finishes within `wait_s`, else `status: running` + progress. `dry_run`: launches, time limit, the program, and the equivalent `tornado-perf` command |
| `job_status` | `session`, `wait_s`, `log_lines` | progress (`done`/`total`, current launch, recent output) or the result |
| `cancel` | `session` | stops the session and its program |
| `findings` | `session`, `min_severity`, `limit`, or `finding` | one line per finding (id, severity, impact, fix, methods); with `finding`: the full finding incl. `explanation`, `evidence`, `snippet`, `prompt_context` |
| `rerun` | `session`, `changes` (`args`, `jvm_options`, `tasks`, `repeat`, `warmup`) | as `start_profile`; the result has `diff` against the original session (or the pinned baseline) |
| `diff` | `after`, `before` (default: baseline or previous run) | before/after metrics, per task, `wall_change`, `significant` |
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
   `diff.wall_change = -0.63`, `significant: true` (beyond 2× the measured noise),
   copy-in −90%, and `transfers-dominate` is gone.
6. **Keep it.** `baseline {action: set}`: later runs and `gate` compare with it.
7. **Next question.** `start_profile {from_session, kind: sweep, goal: size, targets: [java, ptx:2:0],
   args: ["--size", "{size}"], baseline_args: ["--sequential"], sweep: {values: "64,1024"}}`:
   the crossover (from size 1024 the GPU beats plain Java) and the fastest target per size.

## 5. Long runs, cancellation, limits

- **Asynchronous by default.** `start_profile`/`rerun` start the profile in the server and wait at
  most `wait_s` (default 20 s, capped by `max_wait_s`, 60 s). `job_status` waits again. The
  session is on disk from the start, so the desktop app shows it too.
- **Progress.** With an MCP `progressToken`, the server sends `notifications/progress`
  (`done`/`total` launches, or runs of a comparison/sweep).
- **Cancellation.** MCP `notifications/cancelled` stops *waiting* (no answer is sent); the profile
  goes on, and `cancel` stops it (the program's whole process tree). When the client closes stdin,
  calls in progress answer with what they have; then, as on SIGTERM/SIGHUP, every running profile
  is cancelled: no program is left behind.
- **Runs of other processes.** The session folder is shared with the desktop app, the command line
  and other agent servers. A profile one of them runs is reported as `running` with
  `elsewhere: true` (it can be waited for, not cancelled from here). An agent server records its
  process in `agent-owner.json` in the session folder, so its runs are known exactly; for runs of
  the app or the CLI, the time limit decides: each launch is stopped after `timeout_s` and writes
  files when it starts, so a session without a write for longer than its launches can take was left
  behind by a process that died, and is reported as `interrupted`.
- **One at a time.** `max_concurrent` (1), counted over every process on the same session folder:
  measurements on the same machine disturb each other. A second start returns `busy` (retryable)
  with the running sessions.
- **What may run** ([`policy.py`](../packages/tornado-perf-core/src/tornado_perf_core/agent/policy.py);
  set with `--policy FILE` (TOML/JSON) and flags):
  - registered projects (`tornado-perf project create`, a person's step) and sessions recorded
    on this machine; never sessions imported or fetched from elsewhere;
  - programs given by path (`app`) only under `--allow-root` folders (none by default), only as
    Java programs (classpath + main class, JAR, `.java`/`.class` file): no shell commands, no
    traces, no remote hosts, no environment variables;
  - JVM options that load or run code are refused (`-javaagent`, `-agentpath`, `-XX:OnError`, `@argfiles`, …);
  - a time limit per launch (`max_run_seconds`, 900 s) and a launch budget per profile
    (`max_launches`, 60: (warm-up + repeat) × devices × values);
  - `dry_run` shows the program, the launches and the equivalent command without running anything.

## 6. Both editions

| | Python edition (prototype) | Java edition (proposal) |
|---|---|---|
| Logic | `tornado_perf_core/agent/` (`api.py`, `policy.py`, `errors.py`) over `Runner`, `advisor`, `comparison`, `sweeps`, `baselines` | `core/…/agent/AgentApi.java`, `Policy`, `AgentError` over the existing `Runner`, `Advisor`, `Comparison`, `Sweeps`, `Baselines` |
| Tools | `agent/tools.json` | the same file as a resource (like the TOML files today: one source of truth) |
| MCP | `agent/mcp.py`, standard library only | `McpServer` in `app`, JSON-RPC with Jackson (already a dependency); no MCP SDK needed |
| CLI | `tornado-perf mcp`, `tornado-perf agent tools\|call` | the same commands in the Java `tornado-perf` |
| Sessions | same folders and format | same folders and format: an agent's sessions show in either app |
| Parity | `tests/test_agent_api.py` | `examples/agent/mcp_loop.py --server "java/tornado-perf"` drives the Java server through the same loop; plus result-shape parity like the existing CLI parity tests |

The `--json` contract (TornadoInsight, CI) is not changed: `mcp` and `agent` are new commands, and
`agent call` errors are the contract's error document with an added `error_detail`.

## 7. Using it

```bash
tornado-perf mcp --allow-root .            # an MCP server for the folder you work in
tornado-perf --json agent call start_profile '{"project": "…", "targets": ["ptx:0:0"], "goal": "quick"}'
```

Claude Code (`.mcp.json` in the project, or `claude mcp add tornado-perf -- tornado-perf mcp --allow-root .`):

```json
{"mcpServers": {"tornado-perf": {"command": "tornado-perf", "args": ["mcp", "--allow-root", "."]}}}
```

## 8. Status of the prototype

Ready to try and to review; not released. Tested: 20 tests (`tests/test_agent_api.py`) on Python
3.10, 3.11 and 3.13, including the official MCP Python client; the loop in `examples/agent/`; the
wheel carries `tools.json`. Not done yet: Windows (process ids for runs of other agent servers fall
back to the time limit), a session with a real agent host on a TornadoVM machine, the decisions
below, and the Java edition.

## 9. Open questions

1. **Contract fixes in both editions.** Should `tornado-perf --json` also give an error *code*
   (`"error_code"`, additive to contract 1) and turn its plain-text errors (unknown target, missing
   application, nothing to diff) into the JSON error document? And should the CLI stop the
   program it started when it is terminated? These are bugs for every client, not only agents, but
   change the Java/Python CLI parity fixtures, so they should land in both editions together.
2. **Traces, attach and remote.** Left out of the agent API: a trace runs a shell command, attach
   reads another process, remote runs on another machine. Possible: traces of app recipes only
   (`tornado-perf app`), and remote hosts from an allowlist in the policy.
3. **Building.** After a code change the agent rebuilds with its own tools. Should projects record
   their build command (Maven/Gradle) so `rerun` can rebuild first, and report build errors?
4. **Default policy.** Ad-hoc programs are refused unless `--allow-root` is given. Is the working
   folder a better default for coding agents, which can run programs from their shell anyway?
5. **MCP tasks.** Newer MCP versions add a task mechanism for long-running calls; the session/job
   model maps onto it. Adopt when the main hosts support it.
6. **Noise.** `significant` uses the advisor's rule (change > 3% and > 2× the larger coefficient of
   variation). Agents will make many small changes; is a statistical test over the repetitions
   (and a default of `repeat: 3`) needed?
7. **Hardware sharing.** `max_concurrent` is per server. Two agents (or an agent and a person in the
   desktop app) on one GPU machine still disturb each other's measurements: a lock in the session
   folder?
8. **Code changes by the toolkit.** The agent edits the code itself, guided by `prompt_context`.
   Should the advisor also return structured edits (file, method, a patch) where it can, e.g.
   for `DataTransferMode`?
