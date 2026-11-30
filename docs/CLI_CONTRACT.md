# Command-line contract (`tornado-perf --json`)

TornadoInsight, CI scripts and other tools drive the toolkit through `tornado-perf`. With
`--json` (placed **before** the command), every command prints exactly one JSON document on
stdout. Progress and errors go to stderr.

Every document has `"contract": 1`. Fields may be added in later versions; existing fields keep
their meaning until the contract number changes. Errors are `{"contract": 1, "error": "..."}` with
exit code 1.

| Command | Output fields |
|---|---|
| `system` | `environment` (hardware, tornado, jdk, tools, targets), `tools` (availability cards) |
| `project create PATH [--name N] [--no-build-tool]` | `project` |
| `project list` | `projects` |
| `project show ID` | `project`, `sessions` (ids, newest first) |
| `run --target KEY [--project ID \| -- APP] [--tool T]... [--task G.T]... [--repeat N] [--warmup N]` | `session`, `folder`, `advice`, `diff` (when an earlier run of the same project and device exists) |
| `compare --target KEY... [...]` | `session` (the comparison), `folder`, `advice`, `comparison` (rows, baseline, hints) |
| `rerun SESSION` | same as `run` / `compare` |
| `advise SESSION` | `advice` |
| `diff BEFORE AFTER\|latest [--fail-above F]` | `diff`; exit code 2 when wall time grew by more than `F` (a fraction) |
| `import FILE [--tool T]` | `session`, `advice` |
| `sessions [--project ID]` | `sessions` |
| `validate [--out DIR]` | `report`, `files` |

Exit codes: `0` success, `1` error or failed run, `2` regression detected by `diff --fail-above`.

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

## Finding ids

`not-accelerated`, `problem-too-small`, `transfers-dominate`, `repeated-transfers`,
`first-run-cost`, `plan-rebuilt`, `dispatch-overhead`, `wrong-default-device`, `java-faster`,
`gc-pressure`, `noisy`, `single-run`.
