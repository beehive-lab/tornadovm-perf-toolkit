# Phase 0 — Validating the compatibility matrix on real hardware

Every rule in [`matrix.toml`](../java/core/src/main/resources/tornado-perf/compat/matrix.toml)
carries `verified = false` until it has been checked on a real machine. This page describes how
to check them and how to report the results.

## 1. Machines to cover

| # | OS | Devices | Backends to test | Tools to test |
|---|---|---|---|---|
| A | Linux | NVIDIA GPU + Intel or AMD CPU | PTX, OpenCL (GPU), OpenCL (CPU) | Nsight Systems, VTune or uProf (CPU), perf, JFR, async-profiler |
| B | Windows | NVIDIA GPU | PTX, OpenCL | Nsight Systems, JFR |
| C | Linux | Intel GPU (Arc / integrated) + Intel CPU | SPIR-V (Level Zero), OpenCL (GPU and CPU) | VTune (gpu-hotspots, hotspots), JFR |
| D | Windows | Intel GPU | SPIR-V, OpenCL | VTune, JFR |
| E | Linux | AMD GPU (RDNA) + AMD CPU | HIP, OpenCL (GPU), OpenCL (CPU, PoCL) | RGP (guided), rocprofv3, uProf, perf |
| F | Windows | AMD GPU | OpenCL | RGP (guided), uProf |
| G | macOS (Apple silicon) | Apple GPU / CPU | whatever TornadoVM supports | JFR, async-profiler; confirm vendor tools are reported as unsupported |

## 2. Prepare the machine

1. Install TornadoVM with the backends of the machine and make sure `tornado --devices` lists them.
2. Install a JDK (21 or later recommended) and the vendor tools from the table, following the
   install guidance shown in the app (System page) or `tornado-perf system`.
3. Install the toolkit: the release `.deb`, `.dmg` or `.msi`, or build it (`java/package.sh installer`; see docs/BUILDING.md).

## 3. Run the automatic checks

```bash
tornado-perf system
```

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

## 4. Manual checks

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

## Checked so far: rocprofv3 with TornadoVM's HIP backend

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

## 5. Report and update the matrix

Attach both report files to a pull request that updates `matrix.toml`: set `verified = true` on
rules that matched, and fix the `status`, `captures` or `reason` of rules that did not.
