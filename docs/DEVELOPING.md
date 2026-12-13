# Developing the toolkit

The toolkit is the Java/JavaFX application in `java/` (its design is in [java/README.md](../java/README.md));
TornadoPulse and TornadoViz are also Python packages in `packages/`.

1. [Build, test and package](#build-test-and-package)
2. [Local CI on your own machines](#local-ci-on-your-own-machines-toolscipy)
3. [Validating on real hardware](#validating-on-real-hardware)
4. [Expected results of the tests](#expected-results-of-the-tests)

## Build, test and package

The toolkit is built from `java/` with JDK 21 or later and Maven. `jpackage` (part of the JDK) makes
the installers, each with its own trimmed Java runtime, so users need no JDK. It builds for the OS it
runs on: build on macOS, Linux and Windows to get all three.

### Build and test

```bash
cd java
mvn package                 # build and test (on Linux without a display: xvfb-run -a mvn package)
./run.sh --self-test        # load the UI, call the bridge, print {"ok": true, ...}
```

The tests' stand-in TornadoVM launcher, `nvidia-smi`, `nsys`, `rocprofv3` and applications are small Python 3
scripts in `java/testdata`; without Python those tests are skipped.

### Command-line packages

```bash
java/dist.sh                # java/target/dist: tornado-perf-<v>.tar.gz, .zip, tornado-perf_<v>_all.deb,
                            # tornado-perf.rb (Homebrew formula), tornado-perf.json (Scoop manifest)
python3 tools/check_java_licenses.py   # every shipped jar permissively licensed
```

The packages hold the `cli` module and its runtime jars (the toolkit, Jackson, Plotly.js), `LICENSE`, `NOTICE`,
`THIRD_PARTY_NOTICES.md`, and the launchers `bin/tornado-perf` (POSIX shell) and `bin/tornado-perf.cmd`, which find
the user's JDK (`TORNADO_PERF_JAVA_HOME`, `JAVA_HOME`, `java` on the `PATH`), check it is 21 or later, and with
`--json` report a missing one as the contract error `java-missing`. No Java runtime is included. The `.deb` needs
`dpkg-deb` (Debian, Ubuntu); it installs into `/usr/share/tornado-perf`, puts `tornado-perf` on the PATH through
`update-alternatives` and recommends a JDK 21 package. `TPK_VERSION` sets the version, `TPK_MAINTAINER` the `.deb`
maintainer. The archives are reproducible for a commit (file dates from the commit).

### Installers

| OS | Command | Result in `java/target/dist` | Needs |
|---|---|---|---|
| Linux | `./package.sh installer` | `tornadovm-performance-toolkit_0.1.0-<count>.git<commit>_amd64.deb` (`TYPE_LINUX=rpm ./package.sh installer` for `.rpm`) | `fakeroot` (`rpm-build` for `.rpm`) |
| macOS | `./package.sh installer` | `TornadoVM Performance Toolkit-0.1.0.dmg` | Xcode command-line tools |
| Windows | `package.cmd installer` | `TornadoVM Performance Toolkit-0.1.0.msi` | the WiX Toolset on `PATH` |

Without `installer`, the same scripts build an app image (a folder with the app and its runtime). The
app image and every installer have two launchers: the window, and `tornado-perf` (the command line; in
`bin/` on Linux, `Contents/MacOS/` on macOS, next to the app's `.exe` on Windows).

- **Linux:** the `.deb` uses the control file and scripts in `java/jpackage/linux`: portable
  dependencies, `tornado-perf` on the PATH through `update-alternatives`, and it installs on servers
  without a desktop. Its release is `<commit count>.git<commit>`, so a newer build installs as an
  upgrade; build from a full clone (a shallow one counts fewer commits). `RELEASE=` sets another.
- **macOS:** jpackage refuses a version that starts with 0 there, so `package.sh` builds the app with
  a stand-in version and writes the real one into `Info.plist`, then signs the app ad hoc. Developer ID
  signing and notarization are not wired up yet: on another Mac, open it the first time with
  right-click → Open.
- **Windows:** the `.msi` adds a Start-menu entry and asks about a desktop shortcut.

The icons are in `packaging/` (`packaging/icons/make_icons.py` makes them from `icon.svg`).

### In CI

`.github/workflows/release.yml` builds the `.deb`, both `.dmg` (`-arm64` for Apple silicon, `-x86_64`
for Intel) and the `.msi`, each with its own Java runtime, and the TornadoPulse and TornadoViz wheels.
Before keeping an installer it installs it (`.deb`, `.msi`) or opens it (`.dmg`) and runs its
`tornado-perf`. It signs the `.msi` when the `WINDOWS_CERTIFICATE_PFX` and
`WINDOWS_CERTIFICATE_PASSWORD` secrets exist; the macOS app is signed ad hoc (no Developer ID or
notarization yet, so macOS asks before opening it the first time). It runs on a version tag
(`v1.2.3`: installers of version 1.2.3 and a draft GitHub release with them and `SHA256SUMS`), with
**Actions → Release → Run workflow**, or the label `installers` on a pull request (no release).

### Before a release

1. `python3 tools/ci.py` on Linux, and the `javafx` stage on macOS and Windows (CI with "hosted").
2. `tornado-perf hwcheck` on the machines that have the GPUs (the ROG for CUDA and HIP, the Mac for Metal; see
   [Validating on real hardware](#validating-on-real-hardware)); attach `hwcheck-report.md` to the release.
3. Tag and push: `git tag v1.2.3 && git push origin v1.2.3`. Tags are `v<major>.<minor>.<patch>`
   (installers need numbers only); the workflow refuses others.
4. Review the draft release on GitHub (installers, wheels, `SHA256SUMS`, notes) and publish it.

The installers take their version from the tag (`TPK_VERSION`; `java/package.sh` and `package.cmd`
use it when set, else the Maven version, `0.1.0`). The `.deb` adds the commit count and commit
(`1.2.3-412.git0c5a0f7`), so a newer build installs as an upgrade; the `.msi` has a fixed upgrade
code, so a newer one replaces the installed one.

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
| `javafx` | the toolkit (`java/`): Maven build and its tests, its `tornado-perf` (Java profiling of a plain Java program, expecting *Candidate for TornadoVM*; with TornadoVM, the MatMul example on the first device and a comparison with plain Java), the window's `--self-test` (under `xvfb-run` on Linux without a display), the agent loop of `examples/agent` over MCP, and the jpackage app image with both launchers; skipped without JDK 21+ and Maven |
| `gpu` | TornadoVM profiling with the toolkit's `tornado-perf` on the machine's first TornadoVM device (MatMul example): goals quick, kernels and breakdown with profiler data, and an energy comparison; skipped without TornadoVM |

- `--stages tests,gpu` runs only some stages; `env` always runs.
- Work happens in `.ci/` (ignored by git); nothing is installed for the user.
- The report is `.ci/report.md` (and `.json`); the exit code is 1 when a stage failed.

Needs Python 3.10+ and git; JDK 21+ (`JAVA_HOME` or `java` on `PATH`) and Maven for `javafx` and `gpu`
(the tests' stand-in tools are small Python scripts). For `gpu`: a TornadoVM SDK (`TORNADOVM_HOME` or
`tornado` on `PATH`).

### The toolkit's own CI on a self-hosted runner

`.github/workflows/ci.yml` runs `tools/ci.py` on a self-hosted Linux x86 runner (labels
`self-hosted, linux, x64`; ours is called *thunder*), so it uses no Actions minutes. It starts
only when asked: **Actions → CI → Run workflow**, or the label `ci` on a pull request. The report
appears on the run's summary page. Ticking *hosted* (or the label `ci-hosted`) also runs the
billed jobs on GitHub's macOS and Windows machines: the `javafx` stage there (the toolkit's build,
tests, window self-test and app image) and the Python packages' tests on several Pythons.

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
3. Install the toolkit: the release `.deb`, `.dmg` or `.msi`, or build it (`java/package.sh installer`; see [Installers](#installers)).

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
