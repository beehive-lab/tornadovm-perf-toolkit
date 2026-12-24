# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T13:39:38+00:00. Result: **passed**.

- **os**: linux 7.0.0-48-generic
- **arch**: x86_64
- **cpu**: AMD Ryzen AI 9 HX 370 w/ Radeon 890M
- **gpus**: NVIDIA Corporation Device 2c59 (rev a1), Advanced Micro Devices, Inc. [AMD/ATI] Device 150e (rev c1)
- **tornadovm**: 8.3.1 (hip)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Devices and tools | pass | 1 device(s), 6 tool(s) installed. |
| Vendor kernel times agree with TornadoVM's | pass | 1 run(s) within 5% per call. |
| GPU state: sampled, and the same in two runs | skip | No NVIDIA GPU. |
| Two devices at once: each run records the other | skip | Measurements take the machine-wide lock; set TORNADO_PERF_LOCK_SCOPE=device to check two devices at once. |
| Every tool/target pair the matrix allows | pass | 6 agree, 0 disagree, 6 not compared. |
| Install and upgrade | manual | Install the new package over the previous release (.deb: `sudo apt install ./tornado-perf_*.deb`; it must upgrade, not conflict), run `tornado-perf system` and start the window (`tornadovm-perf-toolkit`); on macOS and Windows unpack the archive, or use Homebrew or Scoop, and do the same. |
| Metal: kernels and advice | skip | No Metal target on this machine. |

## Kernel times per call

| Tool | Target | Task | TornadoVM (ns) | Vendor tool (ns) | Difference |
|---|---|---|---|---|---|
| rocprofv3 | hip:0:0 | s0.t0 | 53325142 | 52000685 | 2.5% |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
