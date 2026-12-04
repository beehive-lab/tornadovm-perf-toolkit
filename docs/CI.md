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

## Local CI on your own machines (`tools/ci.py`)

GitHub Actions is optional. `tools/ci.py` runs the same checks on any machine, with a report,
without any external service:

```bash
python3 tools/ci.py
```

| Stage | What it checks |
|---|---|
| `env` | OS, CPU, Python, Java, NVIDIA GPU (`nvidia-smi`), TornadoVM and its devices |
| `licenses` | a clean environment with only the toolkit: everything bundled is permissively licensed |
| `tests` | the full test suite, including the UI tests in Chromium (Playwright, installed without sudo) |
| `bundle` | Linux: the bundle (wheels + `install.sh`) installed into a temporary HOME, then `tornado-perf system` and `--self-test`; macOS/Windows: the PyInstaller app and `--self-test` |
| `java` | 1 · Java profiling of a plain Java program: expects *Candidate for TornadoVM* |
| `gpu` | 2 · TornadoVM profiling on the machine's first TornadoVM device (MatMul example): goals quick, kernels and breakdown with profiler data, and an energy comparison; skipped without TornadoVM |
| `javafx` | the Java/JavaFX edition (`java/`): Maven build and its tests, its `tornado-perf` (Java profiling; with TornadoVM, the MatMul example on the first device and a comparison with plain Java), the window's `--self-test` (under `xvfb-run` on Linux without a display) and the jpackage app image with both launchers; skipped without JDK 21+ and Maven |

- `--stages tests,gpu` runs only some stages; `env` always runs.
- Work happens in `.ci/` (ignored by git); nothing is installed for the user.
- The report is `.ci/report.md` (and `.json`); the exit code is 1 when a stage failed.

Needs Python 3.10+, git, and Java for the `java` stage; JDK 21+ (`JAVA_HOME` or `java` on `PATH`) and
Maven for `javafx`. For `gpu`: a TornadoVM SDK
(`TORNADOVM_HOME` or `tornado` on `PATH`). For the window check of the Linux bundle: WebKitGTK
(`gir1.2-webkit2-4.1` on Debian/Ubuntu); without it, only the command line is checked. On a minimal
Linux, Chromium may lack system libraries; the UI tests are then reported as skipped.


### The toolkit's own CI on a self-hosted runner

`.github/workflows/ci.yml` runs `tools/ci.py` on a self-hosted Linux x86 runner (labels
`self-hosted, linux, x64`; ours is called *thunder*), so it uses no Actions minutes. It starts
only when asked: **Actions → CI → Run workflow**, or the label `ci` on a pull request. The report
appears on the run's summary page. Ticking *hosted* (or the label `ci-hosted`) also runs the
billed jobs on GitHub's macOS and Windows machines, among them the `javafx` stage there (the Java
edition's build, tests, window self-test and app image).

Setting up a runner, in its folder after `config.sh`:

```bash
sudo ./svc.sh install $USER
sudo ./svc.sh start
```

The service does not read your shell profile. For the GPU stage, put what TornadoVM needs in the
runner folder's `.env` file (one `NAME=value` per line), then `sudo ./svc.sh stop && sudo ./svc.sh start`:

```
TORNADOVM_HOME=/path/to/tornadovm/bin/sdk
JAVA_HOME=/path/to/jdk
PATH=/path/to/tornadovm/bin/sdk/bin:/path/to/jdk/bin:/usr/local/bin:/usr/bin:/bin
```

The UI tests need Chromium's system libraries; if they fail with a missing `.so`, run once on the
machine: `sudo npx playwright install-deps chromium` (or `python3 -m playwright install-deps chromium`).
