# Evaluation before release 0.1.0

24 December 2026, on a Mac (M4 Pro, macOS 26.7.3, JDK 25.0.2, TornadoVM 8.3.0 Metal), starting from `d77ff43` on
`main`. The programs ran with the package that `java/dist.sh` builds, not from the source tree.

**Result:** the toolkit and its agent API do their job on this Mac. CI and the Release workflow passed on
`release/0.1.0-prep` (before the fixes for TornadoVM 8.3.1), and the packages start on Ubuntu, macOS and Windows. Still open: the rules for hardware we have not
tried (last section), and the `publish` job, which runs only on a version tag.

## Why the workflows failed

| Run | Cause | Solved? |
|---|---|---|
| [Release, 13 Dec](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/49121262268) | GitHub started no job: "recent account payments have failed or your spending limit needs to be increased". No code ran. | **Proven**: the workflow [ran to the end](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/51584155343) on 24 December. |
| [CI, 15 Dec](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/49515907773) | First run of the hosted macOS and Windows `java` jobs. macOS: 3 failed tests, 1 error (tests that assumed Linux, one sensitive to timing). Windows: 7 failed, 2 errors, some of them real bugs (quoted commands, `*` in paths, a lock that outlived its process). Linux passed. | **Proven**, by pull request 25. Its last commit `c04a448` passed on [macOS and Windows](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/49530359078) and on [Linux](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/49532258042), and `main` has exactly the same files. |

The skipped jobs on that pull request are by design: each label starts only its own jobs.

The last Release run that succeeded (1 December) built other packages. The workflow was rewritten after it
(system web view, `.deb`, `.tar.gz`, `.zip`, Homebrew, Scoop), so its packaging jobs ran for the first time on 24 December (below).

## Local CI (`tools/ci.py`)

| Stage | First run | After the fixes |
|---|---|---|
| licenses | **failed**: did not recognise NumPy's license on Python 3.10 | passed (Python 3.10 and 3.12) |
| tests | passed, 17 | passed, 17 |
| java | **failed**: 1 test that depends on whether jitLLM is installed | passed: 169 tests, 0 failed, 5 skipped (Linux only) |
| gpu (Metal) | passed | passed |

The stages ran as separate commands, some at the same time. The hardware check passed: 2 passed, 0 failed, 3 skipped
(they need NVIDIA or AMD), 2 manual ([hwcheck-mac.md](hwcheck-mac.md)). The manual Metal check gave the expected advice.
The manual install check is only partly done: the unpacked archive runs, Homebrew was not tried.

Not possible on this Mac: the `.deb` (needs `dpkg-deb`), the Linux and Windows window libraries, and any NVIDIA, AMD or
Intel tool. Those ran on GitHub's machines instead (next section).

## The workflows on `release/0.1.0-prep` (24 December)

| Workflow | Result |
|---|---|
| [CI](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/51582312153), `c2ac2f2` | Passed: Linux with an NVIDIA GPU (thunder, CUDA), macOS with Metal (our M4 Pro), Windows and Ubuntu (no GPU). 169 Java and 17 Python tests, 0 failed. The window was not tested on thunder: GTK and WebKitGTK development packages are missing there. |
| [Release](https://github.com/beehive-lab/tornadovm-perf-toolkit/actions/runs/51584155343), `ab5420e` | Passed: the `.deb` (install, command line, window, removal), the `.tar.gz` on macOS and the `.zip` on Windows (command line and window). `publish` was skipped, since there is no tag. |

It took four attempts:

- GitHub had no Mac free, so the macOS jobs now run on our own M4 Pro.
- The check after removing the `.deb` was wrong; the package leaves nothing behind.
- **Real bug, fixed:** `tornado-perf.cmd` could not read the Java version, so neither the command line nor the window
  started from the Windows package. The workflow now also checks the message for a missing JDK.

Not tested: the Homebrew formula and the Scoop manifest, and the Windows shortcut that opens the window.

## Hardware checks on the ROG (24 December)

Ubuntu 26.04, RTX 5080 Laptop GPU and Radeon 890M, JDK 25. The first pass, with the package from the Release run, found
problems 10 to 12 below. These are the results after the fixes ([reports](hwcheck-rog/)):

| TornadoVM | Tools and rules | Kernel times against the vendor's tool |
|---|---|---|
| 8.3.1 CUDA | 9 agree, 0 disagree | Nsight Systems: 13.5% off on a cold GPU, 0.4% and 0.5% off in two repeats |
| 8.3.1 HIP, in a ROCm 7.1 container | 6 agree, 0 disagree | `rocprofv3`: 2.5% off |
| 5.2.0 OpenCL on NVIDIA | 9 agree, 0 disagree | not traced by Nsight Systems, as the rule says |
| 5.2.0 OpenCL on AMD, in the container | 6 agree, 0 disagree | `rocprofv3` recorded the kernels |
| 4.0.1 PTX | 9 agree, 0 disagree | Nsight Systems: 5.6% off (limit 5%), run once |

The CUDA, OpenCL (NVIDIA) and PTX reports still say "failed". The reasons are the kernel times above and the check that two
runs find the GPU in the same state: the laptop moves its power limit between runs (106 W and 101 W). The matrix check
passed everywhere. On this Mac, TornadoVM 8.3.1 (Metal) passes too: 5 agree, 0 disagree.

## Real programs

**MatMul** (`examples/matmul`):

- 4096 × 20: the kernel takes 98% of the TornadoVM time. The advice is tiling, then Metal's matrix units, which is right.
- 1024 × 50, inputs copied once instead of every time: copy-in −86%, wall time −2.1%. The toolkit correctly says this is
  not distinguishable from noise (p = 0.064).
- Sweep: the GPU beats plain Java at size 1024 (0.48 s against 9.44 s), and loses at 64 and 256.

**KMeans** (from `beehive-lab/tornadovm-examples`), a program no agent had tried with the toolkit.

## Agent API: can an agent decide what to change?

**Yes.** An AI agent drove `tornado-perf mcp` through a small script client on KMeans:

1. The first profile failed. The program's output named the cause: `KMeans.INIT_VALUE`, a static field that is not
   final, at `KMeans.java:153`. The agent made it `final`, and the kernel ran on the GPU.
2. With 8 million points, TornadoVM accounted for only 0.28 s of the 3.31 s. The goal `java` named `calculateCentroid`,
   a loop on the host (62% of samples).
3. The agent computed the centroids in parallel. **3.31 s → 1.84 s (−44%, p = 0.002)**, with an identical digest of the
   whole result.

| | |
|---|---|
| **Worked** | Ready-made next actions; the statistical before/after verdict; errors with codes, valid values and often the corrected call; refusal of programs outside the allowed folder; `busy` while another profile runs; `cancel` and closing the server left no program running |
| **Confusing** | See the smaller problems below: 2, 3 and 5 |
| **Missing** | A finding for time spent outside TornadoVM (problem 1). In step 2 the agent chose the goal `java` on its own; the findings pointed only to the first-run cost |

Not tested: an MCP host with the server registered in it, remote hosts, and other AI agents.

## Fixed on this branch

1. `tornado-perf run … -- MatMul.java` in the program's own folder crashed (also `.class` files, `hwcheck`, the agent API).
2. With `--json`, a bug in the toolkit printed a stack trace and no JSON. It is now an error document (`internal`).
3. The finding for a kernel that does not compile left out TornadoVM's reason and source line.
4. After repairing a failed program, the first suggested action compared with the failed run again, for ever.
5. `diff` said that kernel and copy times got "100% better" when one of the runs had not recorded them.
6. Java profiles named TornadoVM's array types instead of the program's own loop.
7. The license check failed on Python 3.10.
8. One contract test failed on machines with jitLLM installed.
9. `hwcheck` told people to open a `.dmg` that no longer exists.

10. **TornadoVM 8.3.1**, the newest release, prints its bytecode log as a table by default. The toolkit found no bytecodes, so
    TornadoViz and the findings about repeated copies were missing. It now asks for the earlier layout, and TornadoViz
    explains what to do with a log in the new one.
11. `.java` files were compiled without debug information. TornadoVM 5.2.0 needs it, and ran the kernel on the CPU instead.
12. With recent `perf` versions, the names of hot methods contained two extra columns.

## Smaller problems, not fixed

1. No finding says that most of the time is outside TornadoVM (KMeans: 92%).
2. A run is compared with the previous run of the same program even when its arguments differ: 4 against 8 million points
   was reported as "regressed by 86.3%", without mentioning the arguments.
3. A TornadoVM run that failed, or that used the goal `java`, gets the finding "Candidate for TornadoVM" with advice to
   port code that is already ported.
4. `output_tail` in agent results contains terminal colour codes.
5. The agent tool `findings` takes `sources` as one string, although the name suggests a list; the error gives no example.
6. The energy goal gives no numbers on Metal, and the comparison does not say why.
7. The user guide says MatMul reports *Data transfers dominate*. On Apple silicon it does not (shared memory).
8. GitHub warns that `setup-java@v4` and Node.js 20 actions are deprecated.
9. The release builds a Homebrew formula, but there is no tap for it yet (`beehive-lab/homebrew-tornadovm` was not found on
   GitHub). The README no longer offers `brew install`.

10. For the plain-Java target, `hwcheck` and `validate` start the given program without TornadoVM's flags. A program that
    uses TornadoVM, such as `MatMul.java`, still runs on the GPU there.
11. `hwcheck` can fail on a cold laptop GPU: its kernel-time check compares two launches, and the first one runs faster.

## Rules still to confirm

[COMPATIBILITY.md](../../COMPATIBILITY.md) lists 18 of 34 rules as not confirmed; the ROG confirmed 3. A rule was marked as
confirmed only when everything it names was run. `APP` is a program that keeps the device busy for a few seconds, for
example `examples/matmul/MatMul.java 4096 20`.

| Hardware | Rules | Worked so far | Command for the rest |
|---|---|---|---|
| Any machine (4) | `jfr` | CUDA, PTX, OpenCL, HIP, Metal, plain Java; not SPIR-V | `tornado-perf validate --out validation-any --tool jfr --tool tornado-kernels -- APP` on an Intel GPU |
| | `tornado-kernels` | CUDA, PTX, OpenCL, HIP, Metal; not SPIR-V | the same |
| | `async-profiler` | not installed on either machine | `tornado-perf validate --out validation-async --tool async-profiler -- APP` |
| | `jmh` | needs a benchmark JAR | `tornado-perf validate --out validation-jmh --tool jmh --jmh benchmarks.jar` |
| Any CPU, OpenCL (2) | `nsight-systems`, host side only | plain-Java target | `tornado-perf validate --out validation-cpu --tool nsight-systems --tool perf -- APP`, with an OpenCL CPU device |
| | `perf` on a CPU | plain-Java target | the same |
| Linux, any GPU (1) | `perf`, host side only | CUDA, PTX, OpenCL, HIP (NVIDIA and AMD) | `tornado-perf validate --out validation-perf --tool perf -- APP` on an Intel GPU |
| AMD GPU or CPU (6) | `uprof` on an AMD CPU, on plain Java, host side only; `vtune` on an AMD CPU | neither tool is installed on the ROG | `tornado-perf validate --out validation-amd --tool uprof --tool vtune -- APP` |
| | `rgp` on OpenCL and on HIP | | By hand, with the Radeon Developer Panel ([manual checks](../../DEVELOPING.md#4-manual-checks)) |
| Intel GPU and CPU (5) | `vtune` on an Intel GPU, an Intel CPU, plain Java, host side only; `uprof` on an Intel CPU | | `tornado-perf validate --out validation-intel --tool vtune --tool uprof -- APP` |
