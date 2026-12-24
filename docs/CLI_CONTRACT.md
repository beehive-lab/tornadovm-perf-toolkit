# Command-line contract (`tornado-perf --json`)

TornadoInsight, CI scripts and other tools drive the toolkit through `tornado-perf`. With
`--json` (placed **before** the command), every command prints exactly one JSON document on
stdout. Progress and errors go to stderr.

Every document has `"contract": 1`. A field whose note starts with "only" or "with" is there only in that case;
the others are always there. Fields may be added in later versions; existing fields keep
their meaning until the contract number changes. Errors are `{"contract": 1, "error": "...",
"error_code": "..."}` with exit code 1. `error` is for people; `error_code` is stable, for programs:
`unknown-target`, `unknown-session`, `unknown-project`, `unknown-goal`, `goal-needs-command`,
`app-missing`, `nothing-to-compare`, `untrusted-session`, `file-not-found`, `interrupted`, `java-missing` (added,
contract 1: the packaged launcher found no JDK 21 or later), `internal` (added, contract 1: a bug in the toolkit; the stack trace is on stderr), or `error` (anything else). Usage errors (unknown options, missing values) are reported by the argument parser
on stderr with exit code 2, before any JSON.

When `tornado-perf` is interrupted (Ctrl-C, SIGTERM, SIGHUP) while a run is going, it stops the
program it started, saves the session as `cancelled` and reports `interrupted`.

| Command | Output fields |
|---|---|
| `system` | `environment` (hardware, tornado, jdk, tools, targets), `tools` (availability cards), `window` (added, contract 1: can the desktop window run here: `ready`, `engine`, `engine_installed`, `library`, `problem`, `install` (steps for this system), `why`) |
| `goals` | `goals` (id, name, question, description, targets, mode, code, app, jvm) |
| `app list` | `apps` (id, name, settings, depths, values, problems, choices) |
| `app record APP [--depth D] [--set KEY=VALUE]...` | as `trace`; `session.summaries.app` has `metrics` (the app's own numbers) and `steps` (phases, task graphs, steps) |
| `project create PATH [--name N] [--no-build-tool]` | `project` |
| `project list` | `projects` |
| `project show ID` | `project`, `sessions` (ids, newest first) |
| `run --target KEY [--project ID \| -- APP] [--goal G \| --tool T...] [--task G.T]... [--repeat N] [--warmup N]` | `session`, `folder`, `advice`, `diff` (only with a reference: the baseline, or the previous run of the same project and device; `diff.against` is `baseline` or `previous`), `is_baseline` |
| `compare --target KEY... [...]` | `session` (the comparison), `folder`, `advice`, `comparison` (rows, baseline, hints) |
| `sweep --param P --values V --target KEY... [--where arg\|jvm\|setting] [--template T] [...]` | `session` (the sweep), `folder`, `advice`, `sweep` (values, targets, rows, crossover, best_value, summary) |
| `rerun SESSION` | same as `run` / `compare` / `sweep` |
| `trace [--name N] [--goal G \| --source S...] [--ready-url U \| --ready-port P \| --ready-log T] [--workload CMD] [--stop exit\|after-workload\|after-time\|manual] [--duration S] [--shell] [--cwd D] -- COMMAND` | `session` (kind `trace`, device detected from the profiler), `folder`, `advice`, `diff` (only with a reference: the baseline or the previous trace with the same name), `is_baseline` |
| `collect prepare NAME [--goal G \| --source S...]` | `session` (waiting), `instructions` (`jvm_options`, `posix_shell`, `powershell`, `cmd`, `docker`, `output_file`, `needs_output`) |
| `collect finish SESSION` | `session`, `folder`, `advice` |
| `jvms` | `jvms` (pid, main, tornado) |
| `attach --pid PID [--goal quick\|java \| --tool jfr\|async-profiler...] [--duration S]` | `session`, `folder`, `advice` |
| `baseline set\|clear\|show SESSION` | `baseline` (the pinned session id, or null) |
| `report SESSION --html FILE` | `report` |
| `gate --target KEY [--baseline ID\|ZIP] [--threshold F] [--report FILE] [--save-baseline ZIP] [...]` | `session`, `baseline` (given, or the pinned baseline; null without one), `diff` (only with a baseline), `regression`, `report` (with `--report`), `saved_baseline` (with `--save-baseline`); exit code 2 on regression |
| `remote HOST run\|compare\|sweep\|attach ...` | as the remote command, plus `remote` (host, remote session id); the session is copied to the local store |
| `remote HOST list` / `remote HOST fetch SESSION` | `sessions` / `session`, `folder` |
| `advise SESSION` | `advice` |
| `diff BEFORE AFTER\|latest [--fail-above F]` | `diff` (before, after, rows, tasks, summary, `test`); exit code 2 when wall time grew by more than `F` (a fraction). `test` (added, contract 1) is Welch's t-test on the log wall times: `n`, `method`, `ratio` (after/before), `ci95`, `p_value`, `significant` (p < 0.05 and a change of at least 3%; `null` with fewer than 2 launches a side). The `summary` states the verdict. `unfinished` (added, contract 1; only when a side failed or was cancelled): `before`/`after` `{status, message}` (the cause, without the program's output); `rows` and `tasks` are then empty and the summary says so. `gpu_state` (added, contract 1; only when the two runs' NVIDIA GPU worked in different states: different throttle reasons while busy, busy SM clocks more than 5% apart, or different power limits while the power cap held a run back): `before`/`after` `{held, busy_s, busy_sm_clock_mhz, sm_clock_max_mhz, power_limit_w}`, also described in the summary; a laptop GPU at its power limit in both runs is the same state. `gpu_throttled_s` (added, contract 1; with `gpu_state`, for the sides held back for 0.5 s or more while busy, from samples taken during the run, not the driver's counters): `before`/`after` seconds per reason (`sw_power_cap`, `sw_thermal`, `hw_thermal`, `hw_power_brake`), also named in the summary. `tools` (added, contract 1; only when the two runs used different tools): `before`/`after` sorted lists, also named in the summary, since profilers add their own overhead. `tool_options` (added, contract 1; only when the two runs used different `--tool-option`s): `before`/`after` sorted `tool.key=value` lists, also named in the summary. `concurrent` (added, contract 1; only with `TORNADO_PERF_LOCK_SCOPE=device`): `before`/`after` lists of `{device, session}` measured at the same time on other devices, also named in the summary |
| `import FILE [--tool T]` | `session`, `advice` |
| `sessions [--project ID]` | `folder`, `sessions` |
| `sessions delete [ID]… [--failed] [--older-than AGE] [--dry-run] [--yes]` | `delete` (id, name, status, bytes, reason, baseline), `keep` (id, reason), `count`, `bytes`; then `deleted`, or `dry_run`. With `--json`, `--yes` is required to delete |
| `validate [--out DIR]` | `report`, `files` |
| `hwcheck [--out DIR] [--check C]... [--expect BACKEND]... [--include-unsupported] [-- APP]` | `report` (`hwcheck`: 1, `created`, `machine`, `checks`, `counts`, `passed`), `files` (Markdown, JSON). Added, contract 1. Each check has `id` (`devices`, `kernel-times`, `gpu-state`, `concurrent`, `matrix`, `install`, `metal`), `title`, `status` (`pass`, `fail`, `skip`, `manual`), `detail`, `sessions` and `data`; exit code 1 when a check failed |
| `agent tools` | `agent_api`, `tools` (name, description, inputSchema): the agent API's tools ([AGENT_API.md](AGENT_API.md)) |
| `agent call TOOL [JSON] [--allow-root DIR]... [--projects-only] [--allow-host HOST]... [--policy FILE]` | `agent_api` and the tool's result; errors add `error_detail` (code, message, hint, valid, fix, retryable, details) |

`--goal` and `--tool`/`--source` are alternatives: tools win when both are given. A goal that needs
several devices (`devices`, `energy`) or a sweep (`size`) is an error for `run`; use `compare` or
`sweep`.

`tornado-perf mcp` serves the same tools as a Model Context Protocol server on stdin/stdout for AI
agents; it prints no `--json` document (see [AGENT_API.md](AGENT_API.md)).

Exit codes: `0` success, `1` error or failed run, `2` regression detected by `diff --fail-above`.

The tests hold the contract to this: `CliContractTest` runs every command in the table above and checks the fields
it lists, and every JSON path each document had when contract 1 was recorded
(`java/cli/src/test/resources/contract/v1-paths.json`) must still be there with the same type. Recording new fields
(`mvn test -Dtornado.perf.updateFixtures=true`) only adds paths; removing one means a new contract number.

## IDE flow (TornadoInsight and other plugins)

The desktop app's **Copy as command** produces these same commands, so a profile set up in the app
can be repeated from the IDE.

1. **Choose a goal.** `tornado-perf --json goals` lists the goals with the target kinds they apply
   to (`code`, `app`, `jvm`). Show the `question` text to the user.
2. **Run with the goal.** For a class or module the plugin can describe, use
   `tornado-perf --json run|compare|sweep --goal G --target KEY … -- -cp CP MAIN ARGS`.
3. **Or let the IDE start the program** (its own run configuration, debugger, test runner):
   - `tornado-perf --json collect prepare NAME --goal G` returns `instructions.jvm_options`.
   - Add them to the run configuration's VM options (or `instructions.posix_shell` /
     `powershell` for a terminal) and run the program until it exits.
   - `tornado-perf --json collect finish SESSION` returns `session`, `folder` and `advice`.
4. **Show the findings** at `advice.runs[].findings[].tasks[].method`. Each finding has
   `prompt_context` for the LLM-assisted transformation, and `next` (`{"goal", "label"}`) for a
   *Run next* action with the same target.
5. **After a change**, `tornado-perf --json rerun SESSION` returns `diff` with `against`. Offer
   `tornado-perf baseline set SESSION` to pin a good version; later runs are compared with it, and
   `gate` uses it in CI.

## `advice`

```json
{
  "session": "…",
  "runs": [{
    "session": "…", "target": "PTX 0:0 · NVIDIA GeForce RTX 3070",
    "findings": [{
      "id": "transfers-dominate",
      "title": "Data transfers dominate",
      "severity": "high",
      "impact_share": 0.62,
      "explanation": "…",
      "fix": "…",
      "snippet": "TaskGraph tg = new TaskGraph(\"s0\") …",
      "evidence": {"copy-in": "4.20 ms", "share": 0.62},
      "tasks": [{"task": "s0.t0", "method": "MatMul.matrixMultiplication", "device": "…"}],
      "try_it": null,
      "next": {"goal": "breakdown", "label": "See every transfer and allocation"},
      "docs": "https://tornadovm.readthedocs.io/en/latest/programming.html",
      "prompt_context": "Performance finding: Data transfers dominate. …"
    }]
  }]
}
```

- `severity`: `high`, `medium`, `low` or `info`, sorted most important first.
- `tasks[].method`: the Java method that implements the task. This is where to show the
  finding in the IDE.
- `prompt_context`: a self-contained description (finding, evidence, affected methods, suggested
  change, example) for an LLM-assisted code transformation. After applying a transformation, run
  `tornado-perf rerun SESSION` and check `diff` to verify it.
- `try_it.kind`: `repetitions`, `warmup`, `compare-devices` or `size-sweep`; experiments the
  toolkit can run without code changes.
- `next`: `{"goal": "breakdown", "label": "See every transfer and allocation"}` or `null`; the goal
  that answers the next question for the same target.

## Finding ids

`not-accelerated`, `problem-too-small`, `transfers-dominate`, `repeated-transfers`,
`first-run-cost`, `plan-rebuilt`, `dispatch-overhead`, `kernel-bound`, `wrong-default-device`, `java-faster`,
`gc-pressure`, `noisy`, `single-run`, `fp64-on-gpu`, `low-occupancy`, `device-idle`, `memory-bound`,
`energy`.

Run options shared by `run`, `compare`, `sweep`, `gate`, `validate` and `hwcheck`: `--project`, `--goal`, `--tool`, `--task`,
`--jvm`, `--repeat`, `--max-repeat` (adaptive: up to N launches until the mean is within 1%; the pass records
`adaptive`), `--warmup`, `--positional`, `--combine`, `--launcher tornado|java`,
`--baseline-arg`, `--jmh JAR` (JMH options after `--`).

`--tool-option TOOL.KEY=VALUE` (repeatable) sets a profiling tool's option; the session records them in
`config.tool_options` (`{"nsight-systems": {"trace": "cuda,nvtx,osrt"}}`). Known options, each with a checked
value: `nsight-systems.trace` (the `-t` trace list; default `cuda,nvtx`, add `osrt` for OS runtime calls at the
cost of slower post-processing), `vtune.analysis`, `uprof.config`, `jfr.settings` and `async-profiler.event`.
An unknown option or a value outside its pattern is a usage error.
