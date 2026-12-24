# Session folder format

Every run, import and comparison is stored as a folder. Other tools (for example the
TornadoInsight IDE plugin) can create or read sessions, or hand results to the desktop app.

## Handing results to the desktop app

```bash
tornadovm-perf-toolkit --import profile.json        # TornadoVM profiler dump (--dumpProfiler)
tornadovm-perf-toolkit --import bytecodes.log       # output of a run with --printBytecodes (from TornadoVM 8.3.1: --printBytecodes=legacy)
tornadovm-perf-toolkit --import session.zip         # exported session
tornadovm-perf-toolkit --session <session-id>       # open an existing session
```

The app imports the file into a new session and opens it. File types are detected from their
content (`TOTAL_TASK_GRAPH_TIME`, `Interpreter instance running bytecodes`) or extension
(`.nsys-rep`, `.jfr`, `.rgp`, `.collapsed`). The same is available without a window:
`tornado-perf import FILE`.

## Layout

```
<sessions folder>/<id>/
├── session.json
├── pass-1/              one folder per application launch
│   ├── command.txt      exact command line
│   ├── stdout.log       application output (also holds the bytecode log)
│   ├── profile.json     TornadoVM profiler dump
│   ├── recording.jfr    JFR recording, jfr-summary.json
│   └── ...              vendor tool output (nsys.nsys-rep, vtune/, uprof/, perf.data, ...)
├── pass-2/
└── imported/            files added with "Import"
```

The default sessions folder is the per-user data directory
(`~/.local/share/tornadovm-perf-toolkit/sessions` on Linux,
`~/Library/Application Support/tornadovm-perf-toolkit/sessions` on macOS,
`%LOCALAPPDATA%\tornadovm-perf-toolkit\tornadovm-perf-toolkit\sessions` on Windows); it can be changed in Settings.

## session.json

| Field | Meaning |
|---|---|
| `id`, `name`, `created` | identifier (also the folder name), display name, ISO-8601 UTC time |
| `kind` | `run`, `import` or `comparison` |
| `status` | `pending`, `running`, `completed`, `failed`, `cancelled`, `imported` |
| `target` | execution target: `backend`, `vendor`, `device_type`, `name`, `device_id` (`driver:device`), `runtime` |
| `tools` | tool ids used (`tornado-profiler`, `tornado-bytecodes`, `jfr`, `async-profiler`, `nsight-systems`, `vtune`, `uprof`, `perf`, `rocprofv3`, `rgp`) |
| `config` | run configuration (application, arguments, JVM options, device tasks) |
| `environment` | OS, CPU, TornadoVM and JDK versions, tool versions |
| `passes` | per launch: `index`, `tools`, `command`, `exit_code`, `wall_time_s`, `dir` |
| `artifacts` | `tool`, `kind` (`profile`, `bytecodes`, `jfr`, `report`, `export`, `flamegraph`, `log`), `path` (relative), `label`; Nsight Systems' `report` also has `export_s` (seconds its export took; added) |
| `summaries` | per tool, normalized: `metrics`, `kernels` (`name`, `time_ns`, `calls`), `hot_methods` (`method`, `share`), `notes` |
| `children`, `parent` | comparison ↔ runs |

Writers should only add files under the session folder and keep `path` values relative.
