# Developing the toolkit

The toolkit is the Java application in `java/` (its design is in [java/README.md](../java/README.md));
TornadoPulse and TornadoViz are also Python packages in `packages/`.

1. [Build, test and package](#build-test-and-package)
2. [Local CI on your own machines](#local-ci-on-your-own-machines-toolscipy)
3. [Validating on real hardware](#validating-on-real-hardware)
4. [Expected results of the tests](#expected-results-of-the-tests)

## Build, test and package

The toolkit is built from `java/` with JDK 21 or later and Maven. The desktop window uses the operating system's own
web view through a small native library, [webview](https://github.com/webview/webview) (MIT), which
`java/webview/build.sh` builds for the system it runs on. The packages (`java/dist.sh`) contain no Java runtime:
users run them on their own JDK 21+.

### Build and test

```bash
cd java
webview/build.sh            # once: the window's native library in webview/target/native (see below)
mvn package                 # build and test (on Linux without a display: xvfb-run -a mvn package)
./run.sh --self-test        # open the window, load the UI, call the bridge, print {"ok": true, ...}
```

`webview/build.sh` clones webview 0.12.0 (checked against its commit) and builds it with CMake: on Linux it needs
`cmake g++ libgtk-3-dev libwebkit2gtk-4.1-dev`, on macOS the Xcode command-line tools (one universal library), on
Windows Visual Studio 2022 with C++ (run it from Git Bash). `run.sh` builds it on the first start of the window.
Without it, the window's self-test in `mvn package` is skipped; the command line does not need it.

The tests' stand-in TornadoVM launcher, `nvidia-smi`, `nsys`, `rocprofv3` and applications are small Python 3
scripts in `java/testdata`; without Python those tests are skipped.

### Packages

```bash
java/dist.sh                # java/target/dist: tornado-perf-<v>.tar.gz, .zip, tornado-perf_<v>_all.deb,
                            # tornado-perf-<v>-setup.exe, tornado-perf.rb (Homebrew formula), tornado-perf.json (Scoop manifest)
java/dmg.sh                 # on macOS, after dist.sh: tornado-perf-<v>.dmg
python3 tools/check_java_licenses.py   # every shipped jar permissively licensed
```

The packages hold the toolkit's jars and their runtime dependencies (Jackson, Plotly.js, JNA), the window's native
libraries from `java/webview/target/native` (`lib/native/<platform>/`; the release workflow builds them on Linux,
macOS and Windows and packs all three), `LICENSE`, `NOTICE`, `THIRD_PARTY_NOTICES.md`, and the launchers:
`bin/tornado-perf` (POSIX shell) and `bin/tornado-perf.cmd` for the command line, and the same scripts as
`bin/tornadovm-perf-toolkit(.cmd)` for the window. They find the user's JDK (`TORNADO_PERF_JAVA_HOME`, `JAVA_HOME`, `java` on the `PATH`), check it is 21 or later, and with
`--json` report a missing one as the contract error `java-missing`. No Java runtime is included. The `.deb` needs
`dpkg-deb` (Debian, Ubuntu); it installs into `/usr/share/tornado-perf`, puts `tornado-perf` on the PATH through
`update-alternatives` and `tornadovm-perf-toolkit` in `/usr/bin` and the desktop menu, and recommends a JDK 21
package and WebKitGTK 4.1 (the window). `TPK_VERSION` sets the version, `TPK_MAINTAINER` the `.deb`
maintainer. The archives are reproducible for a commit (file dates from the commit).

**The installers** hold the same files as the archives, and no Java runtime either:

- **macOS** (`java/dmg.sh`, `java/distribution/macos`): *TornadoVM Performance Toolkit.app*. Finder gives an app almost
  no environment, so `start.sh` takes `JAVA_HOME`, `PATH` and `TORNADO_SDK` from the user's login shell, else the newest
  JDK 21+ in macOS's own JDK folders. Without one, a dialog says so. `TPK_SIGN_IDENTITY` signs with a Developer ID;
  without it the signature is ad hoc and macOS asks the user to allow the app. Notarization is not set up; it also
  needs the libraries inside the JNA jar signed.
- **Windows** (`java/distribution/windows`): an NSIS installer for the current user. `java/dist.sh` builds it where
  `makensis` (`apt install nsis`) and `launcher.exe` are; `java/webview/build.sh` builds that one on Windows. The
  launcher runs `tornadovm-perf-toolkit.cmd` without a console window and shows its message when there is no JDK.
  `/S` installs silently. The installer is not signed, so SmartScreen warns.

### In CI

`.github/workflows/release.yml` builds the window's native library on Linux, macOS and Windows, then the packages
(`java/dist.sh`) after the license check of their jars; it installs the `.deb` with apt and runs it (the window under
Xvfb), runs the `.tar.gz` on macOS and the `.zip` on Windows (Temurin 21; command line and window), builds the `.dmg` on
macOS and opens its app, installs, upgrades and uninstalls the Windows setup, and builds the
TornadoPulse and TornadoViz wheels. It runs on a version tag (`v1.2.3`: packages of version 1.2.3 and
a draft GitHub release with them, the Homebrew formula, the Scoop manifest and `SHA256SUMS`), with
**Actions → Release → Run workflow**, or the label `installers` on a pull request (no release).

### Before a release

1. `python3 tools/ci.py` on Linux, and the `java` stage on macOS and Windows (CI with "hosted").
2. `tornado-perf hwcheck` on the machines that have the GPUs (the ROG for CUDA and HIP, the Mac for Metal; see
   [Validating on real hardware](#validating-on-real-hardware)); attach `hwcheck-report.md` to the release.
3. Tag and push: `git tag v1.2.3 && git push origin v1.2.3`. Tags are `v<major>.<minor>.<patch>`; the workflow
   refuses others.
4. Review the draft release on GitHub (packages, wheels, `SHA256SUMS`, notes) and publish it. Copy
   `tornado-perf.rb` into the Homebrew tap (`Formula/tornado-perf.rb`); Scoop users install from the release's
   `tornado-perf.json`. Put the new version into the macOS terminal commands of the README.

The packages take their version from the tag (`TPK_VERSION`; `java/dist.sh` uses it when set, else the Maven
version, `0.2.0`).

## Local CI on your own machines (`tools/ci.py`)

GitHub Actions is optional. `tools/ci.py` runs the same checks on any machine, with a report,
without any external service:

```bash
python3 tools/ci.py
```

| Stage | What it checks |
|---|---|
| `env` | OS, CPU, Python, Java, NVIDIA GPU (`nvidia-smi`), TornadoVM and its devices |
| `licenses` | a clean environment with TornadoPulse and TornadoViz: their dependencies are permissively licensed |
| `tests` | the Python packages' test suites (TornadoPulse, TornadoViz) |
| `java` | the toolkit (`java/`): the window's web view library (`java/webview/build.sh`, when its build tools are there), Maven build and its tests, its `tornado-perf` (Java profiling of a plain Java program, expecting *Candidate for TornadoVM*; with TornadoVM, the MatMul example on the first device and a comparison with plain Java), the window's `--self-test` (under `xvfb-run` on Linux without a display), the agent loop of `examples/agent` over MCP, and the packages of `java/dist.sh` (command line and window); skipped without JDK 21+ and Maven. `javafx` is its old name |
| `gpu` | TornadoVM profiling with the toolkit's `tornado-perf` on the machine's first TornadoVM device (MatMul example): goals quick, kernels and breakdown with profiler data, and an energy comparison; skipped without TornadoVM |

- `--stages tests,gpu` runs only some stages; `env` always runs.
- Work happens in `.ci/` (ignored by git); nothing is installed for the user.
- The report is `.ci/report.md` (and `.json`); the exit code is 1 when a stage failed.

Needs Python 3.10+ and git; JDK 21+ (`JAVA_HOME` or `java` on `PATH`) and Maven for `java` and `gpu`
(the tests' stand-in tools are small Python scripts). For `gpu`: a TornadoVM SDK (`TORNADO_SDK`, as the toolkit
uses it; `TORNADOVM_HOME` also works; or `tornado` on `PATH`).

### The toolkit's own CI on a self-hosted runner

`.github/workflows/ci.yml` runs `tools/ci.py` on a self-hosted Linux x86 runner (labels
`self-hosted, linux, x64`; ours is called *thunder*), so it uses no Actions minutes. It starts
only when asked: **Actions → CI → Run workflow**, or the label `ci` on a pull request. The report
appears on the run's summary page. Ticking *hosted* (or the label `ci-hosted`) also runs the
`java` stage (the web view library, the toolkit's build, tests and window self-test) and the Python packages' tests on
macOS, on our own Mac (labels `self-hosted, macOS, ARM64`; ours is called *macos-m4-pro*), and on GitHub's Windows and
Ubuntu machines, which are billed. The Release workflow uses the same Mac. It needs Maven, CMake and the Xcode
command-line tools on the runner's `PATH`, and a logged-in desktop session for the window. A pull request from a fork
gets GitHub's Mac instead. For the window's self-test on the
self-hosted runner, install `cmake g++ libgtk-3-dev libwebkit2gtk-4.1-dev xvfb` there.

Setting up a runner, in its folder after `config.sh`:

```bash
sudo ./svc.sh install $USER
sudo ./svc.sh start
```

The service does not read your shell profile. For the GPU stage, put what TornadoVM needs in the
runner folder's `.env` file (one `NAME=value` per line), then `sudo ./svc.sh stop && sudo ./svc.sh start`:

```
TORNADO_SDK=/path/to/tornadovm/bin/sdk
JAVA_HOME=/path/to/jdk
PATH=/path/to/tornadovm/bin/sdk/bin:/path/to/jdk/bin:/usr/local/bin:/usr/bin:/bin
```

## Validating on real hardware

Every rule in [`matrix.toml`](../java/core/src/main/resources/tornado-perf/compat/matrix.toml)
carries `verified = false` until it has been checked on a real machine;
[COMPATIBILITY.md](COMPATIBILITY.md) lists the backend names, what each tool gives on typical targets and
the rules still to confirm. This section describes how to check them and how to report the results.

### 1. Machines to cover

| # | OS | Devices | Backends to test | Tools to test |
|---|---|---|---|---|
| A | Linux | NVIDIA GPU + Intel or AMD CPU | PTX, OpenCL (GPU), OpenCL (CPU) | Nsight Systems, VTune or uProf (CPU), perf, JFR, async-profiler |
| B | Windows | NVIDIA GPU | PTX, OpenCL | Nsight Systems, JFR |
| C | Linux | Intel GPU (Arc / integrated) + Intel CPU | SPIR-V (Level Zero), OpenCL (GPU and CPU) | VTune (gpu-hotspots, hotspots), JFR |
| D | Windows | Intel GPU | SPIR-V, OpenCL | VTune, JFR |
| E | Linux | AMD GPU (RDNA) + AMD CPU | HIP, OpenCL (GPU), OpenCL (CPU, PoCL) | RGP (guided), rocprofv3, uProf, perf |
| F | Windows | AMD GPU | OpenCL | RGP (guided), uProf |
| G | macOS (Apple silicon) | Apple GPU / CPU | whatever TornadoVM supports | JFR, async-profiler; confirm vendor tools are reported as unsupported |

### 2. Prepare the machine

1. Install TornadoVM with the backends of the machine and make sure `tornado --devices` lists them.
2. Install a JDK (21 or later recommended) and the vendor tools from the table, following the
   install guidance shown in the app (System page) or `tornado-perf system`.
3. Install the toolkit: a release package (README, *Install*), or from the source tree (`java/tornado-perf`, `java/run.sh`).

### 3. Run the automatic checks

```bash
tornado-perf system
```

The hardware check runs everything below in one go and writes `hwcheck-report.md` and `.json`; it
exits with code 1 when a check fails:

```bash
TORNADO_PERF_LOCK_SCOPE=device tornado-perf hwcheck --out hwcheck-<machine> --expect cuda -- examples/matmul/MatMul.java 4096 20
```

Give a program that keeps the GPU busy for a few seconds: GPU state is sampled every 0.5 s, and a
run the sampler never sees busy fails `gpu-state` with that hint. Each TornadoVM SDK has its own
backends; on a machine with one SDK per backend (the rog: CUDA, HIP), run it once per SDK with
`--tornado-sdk`.

| Check | Passes when |
|---|---|
| `devices` | TornadoVM lists a device, and every `--expect` backend |
| `kernel-times` | Nsight Systems (CUDA, PTX) and rocprofv3 (HIP) give each task's kernel time per call within 5% of TornadoVM's profiler; Nsight Systems exports its report within 30 s |
| `gpu-state` | two runs on the NVIDIA GPU (PTX or CUDA first) were both seen busy and worked in the same state, so `diff` has nothing to say about the GPU |
| `concurrent` | runs on GPUs of two vendors at the same time each record the other (needs `TORNADO_PERF_LOCK_SCOPE=device`) |
| `matrix` | no tool/target pair contradicts the matrix (the `validate` run below); JMH without `--jmh JAR` is skipped, and perf with `kernel.perf_event_paranoid` above 1 is reported as blocked by the machine, not compared |
| `install`, `metal` | manual: the report says what to do |

`--check C` (repeatable) runs only some of them; the application options are those of `validate`.
The `validate` command below is the matrix check on its own.

```bash
tornado-perf validate --out validation-<machine>
```

By default this runs TornadoVM's bundled `MatrixMultiplication2D` example (task `s0.t0`) on every
detected device under every installed tool the matrix allows. Check that the example's module
and task names match your TornadoVM version, or pass your own application:

```bash
tornado-perf validate --out validation-<machine> --task s0.t0 -- -m tornado.examples/uk.ac.manchester.tornado.examples.compute.MatrixMultiplication2D 512
```

Add `--include-unsupported` to also try combinations the matrix rejects (to confirm that they
really fail).

The command writes `validation-report.md` and `validation-report.json`. The *Matches* column
shows whether the observed behaviour agrees with the matrix.

### 4. Manual checks

These cannot be automated and need a person at the machine:

- **RGP (machines E, F):** start the Radeon Developer Panel, connect, start a run from the app
  with the RGP tool selected, trigger a capture while kernels execute, and import the `.rgp`
  file. Record whether compute dispatches from OpenCL appear in the capture.
- **Java symbol resolution:** in each vendor report, check that Java methods appear by name
  (not as raw JIT addresses) for the JVM options the app adds (`-XX:+PreserveFramePointer`,
  `-XX:+DumpPerfMapAtExit`, the VTune Java collector).
- **TornadoVM flags:** confirm `--printBytecodes`, `--enableProfiler silent`, `--dumpProfiler`,
  `--jvm` and `--params` behave as expected with the installed TornadoVM version.
- **Device selection:** confirm `-D<graph>.<task>.device=<driver:device>` moves the task to the
  selected device (visible in the profiler output `DEVICE` field).

### Checked so far: the first hwcheck on the rog (December 2026)

RTX 5080 Laptop GPU, TornadoVM 8.2.0 CUDA, Nsight Systems 2026.1.3, `examples/matmul`.

- **Kernel times:** for small kernels TornadoVM's profiler reports more kernel time than Nsight
  Systems over the same calls: 319 against 122 µs per call at 512 (2.6×), 7.77 against 7.13 ms at
  2048 (+8.3%); at 4096 × 20 they agree, 97.77 against 97.70 ms (0.07%). rocprofv3 agreed with
  TornadoVM's HIP backend within 1% (below). The check keeps its 5% limit, so run it with a large
  problem; why small CUDA kernels differ is still open.
- **Result:** with `examples/matmul/MatMul.java 4096 20` on the CUDA SDK, devices, kernel times, GPU
  state (power cap 1.0 to 1.5 s in both runs, 1492 of 3090 MHz while busy) and the matrix pass; two
  devices at once needs both GPUs in one SDK, and the HIP SDK's rocprofv3 runs only in a container.
- **GPU state:** Dynamic Boost moved the power limit between 86 and 110 W from one run to the next;
  `diff` called those different states. A moving limit now counts only when the power cap held a
  run back. MatMul 2048 × 10 lasts 0.9 s, too short for the 0.5 s sampler to see the GPU busy.
- **perf:** Ubuntu's `kernel.perf_event_paranoid` is 4, so perf could not record: blocked by the
  machine, not a result about the matrix. JMH needs a benchmark JAR.

### Checked so far: release 0.1.0 on the rog (24 December 2026)

TornadoVM 8.3.1 CUDA and HIP, 5.2.0 OpenCL (NVIDIA and AMD) and 4.0.1 PTX: every tool and target pair agreed with the
matrix ([reports](releases/0.1.0/hwcheck-rog/)). **Warm the GPU up first:** `kernel-times` compares two launches, and on a cold
laptop the first runs faster (13 to 25% off); repeated on the warm GPU, CUDA agreed within 0.5%.

### Checked so far: hwcheck on the Mac (December 2026)

M4 Pro, TornadoVM 8.2.0 Metal, `examples/matmul/MatMul.java 4096 20`: passed. The Metal device and
5 tools were found; the matrix check had 5 agree, 0 disagree (TornadoVM profiler, bytecodes,
kernels and JFR on Metal, JFR on plain Java). Kernel times, GPU state and two devices at once do
not apply (no vendor kernel tool for Metal, no NVIDIA GPU, one GPU). The manual Metal check showed
that the kernel-bound advice for the untiled kernel named only KernelContext tiling, although
simdgroup matrix operations gave the M4 Pro's MatMul more than tiling did (2.21 to 1.30 s in the
agent session): on Metal it now names them from the first step, with local memory and matrix units
as evidence.

### Checked so far: rocprofv3 with TornadoVM's HIP backend

On the rog (Ryzen AI 9 HX 370 with a Radeon 890M, gfx1150, Ubuntu 26.04), with TornadoVM 8.2.0 HIP
and rocprofv3 1.0.0 from ROCm 7.1. Ubuntu packages the HIP runtime but not rocprofv3
(`rocprofiler-sdk`), so it ran from AMD's image `rocm/dev-ubuntu-24.04:7.1-complete`, with `libdw1`
added (rocprofv3 needs it and the image lacks it):

```bash
docker run --rm --device /dev/kfd --device /dev/dri --group-add video --group-add render \
  --user "$(id -u):$(id -g)" -e XDG_DATA_HOME="$HOME/.local/share" \
  -v "$HOME/.local/share/tornadovm-perf-toolkit:$HOME/.local/share/tornadovm-perf-toolkit" \
  -v <the toolkit, TornadoVM, the JDK and the program, at the same paths> \
  <image> tornado-perf --tornado-sdk <TornadoVM HIP> run --target hip:0:0 --goal kernels ...
```

`XDG_DATA_HOME` matters: inside the image the user id belongs to its own `ubuntu` user, and Java takes
the home folder from there, so without it the session is written inside the container and lost.

Result (MatMul 1024, 20 iterations): `system` lists rocprofv3 with full support for `hip:0:0`; the
`rocprofv3` pass records `MatMul_matrixMultiplication` 20 calls, 116.0 ms in total (5.8 ms each, 98% of
GPU time), next to 1,025 short `__amd_rocclr_copyBuffer` copies; TornadoVM's own profiler measured
116.9 ms for the task. `kernel-bound` still fires, as it should: rocprofv3's kernel trace gives
kernel times, not why a kernel is slow.

### 5. Report and update the matrix

Attach both report files to a pull request that updates `matrix.toml`: set `verified = true` on
rules that matched, and fix the `status`, `captures` or `reason` of rules that did not. Then run
`mvn test -Dtornado.perf.updateFixtures=true`, which updates COMPATIBILITY.md and the recorded
answers in `parity/compat.json`, and commit them with the matrix.

## Expected results of the tests

The tests compare with expected results kept in `expected.json` and `compat.json` files (golden data) and
with the generated [COMPATIBILITY.md](COMPATIBILITY.md). When behaviour changes
on purpose, `mvn test -Dtornado.perf.updateFixtures=true` rewrites them and `git diff` shows what changed;
see [java/core/src/test/resources/parity/README.md](../java/core/src/test/resources/parity/README.md).
