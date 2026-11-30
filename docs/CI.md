# Performance checks in CI

`tornado-perf gate` runs your application, compares it with a baseline run, writes an HTML report,
and exits with code **2** when wall time grows by more than the threshold, and by more than the
measured noise. The baseline is a session exported as a `.zip`.

```bash
tornado-perf gate --target ptx:0:0 --task s0.t0 --baseline baseline.zip --threshold 0.05 --report report.html -- -cp target/classes demo.Main 2048
```

On the first run, `baseline.zip` does not exist yet: the gate passes. With `--save-baseline baseline.zip` it
writes one.

## GitHub Actions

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

## Other CI systems

Install the core packages, then call `tornado-perf --json gate ...` and use the exit code (`0` ok,
`1` error, `2` regression). The JSON output is described in [CLI_CONTRACT.md](CLI_CONTRACT.md).

## Remote GPU servers

When the GPU machine is not the CI runner, or for capturing from your laptop:

```bash
tornado-perf remote me@gpu-server compare --target java --target ptx:0:0 --task s0.t0 -- -cp app.jar demo.Main 2048
```

This runs `tornado-perf` on the server over SSH with your SSH configuration and keys, then copies the
session (with its child runs) into your local sessions folder. `remote HOST list` shows the
server's sessions, and `remote HOST fetch SESSION` copies one. Set `remote_command` in the
settings if `tornado-perf` is not on the server's PATH (for example
`~/.local/bin/tornado-perf`).
