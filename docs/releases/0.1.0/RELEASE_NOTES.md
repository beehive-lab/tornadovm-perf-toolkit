# TornadoVM Performance Toolkit 0.1.0

First release. The toolkit profiles Java programs that use [TornadoVM](https://github.com/beehive-lab/TornadoVM) on GPUs
and multi-core CPUs, explains where the time goes, and suggests what to change. It has a desktop window, a command line
and an API for AI agents.

## What it does

- **Finds what to accelerate** in a plain Java program, then **analyzes the TornadoVM version**: kernels, data transfers,
  launches and compilation.
- **Explains the result:** ranked findings with evidence, a concrete fix and the next step.
- **Compares:** devices, input sizes, and before/after a code change, with a statistical test that separates real changes
  from noise.
- **Combines the profilers you have:** TornadoVM's own profiler, JDK Flight Recorder, async-profiler, NVIDIA Nsight
  Systems, Intel VTune, AMD rocprofv3, AMD uProf, Radeon GPU Profiler and Linux perf. They are detected, not bundled.
- **Fits into CI:** `tornado-perf gate` fails a build when performance gets worse. Every command has `--json` output.

## For AI agents

`tornado-perf mcp` is a local MCP server. An agent can profile a program, read the findings, change the code and measure
again. It runs only programs in the folders you allow, with limits on time and number of launches.

```bash
claude mcp add tornado-perf -- tornado-perf mcp
```

See the [agent API](https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/AGENT_API.md).

## Install

You need JDK 21 or later, and TornadoVM for GPU profiling.

- **Debian, Ubuntu:** `sudo apt install ./tornado-perf_0.1.0_all.deb`
- **macOS, other Linux:** unpack `tornado-perf-0.1.0.tar.gz` and run `bin/tornado-perf system`
- **Windows:** `scoop install https://github.com/beehive-lab/tornadovm-perf-toolkit/releases/download/v0.1.0/tornado-perf.json`,
  or unpack `tornado-perf-0.1.0.zip`

`tornado-perf` is the command line and `tornadovm-perf-toolkit` opens the window. The archives are not signed. On macOS, a
`.tar.gz` downloaded with a browser may need `xattr -dr com.apple.quarantine tornado-perf-0.1.0` before the first run.

The Python packages TornadoPulse and TornadoViz (0.2.0) are attached as wheels.

## Known limits

- **Hardware coverage is partial.** 18 of the 34 rules about which profiler works with which device are not confirmed on
  real hardware yet. The [compatibility page](https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/COMPATIBILITY.md)
  marks them with `?`. Reports from your machine (`tornado-perf hwcheck`) are welcome.
- On Windows, the tests pass, but the toolkit has not been tried there with a real TornadoVM device.
- On Apple GPUs there is no vendor kernel profiler and no energy measurement.
- No finding yet says when most of the time is spent outside TornadoVM. Use the goal `java` to see the host side.

## Tested with

- macOS on an M4 Pro: TornadoVM 8.3.0 and 8.3.1 (Metal), JDK 25. The hardware check is attached.
- Linux on an RTX 5080 Laptop GPU and a Radeon 890M: TornadoVM 8.3.1 (CUDA, HIP), 5.2.0 (OpenCL) and 4.0.1 (PTX), JDK 25.
