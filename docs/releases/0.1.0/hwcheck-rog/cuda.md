# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T13:38:02+00:00. Result: **failed**.

- **os**: linux 7.0.0-48-generic
- **arch**: x86_64
- **cpu**: AMD Ryzen AI 9 HX 370 w/ Radeon 890M
- **gpus**: NVIDIA GeForce RTX 5080 Laptop GPU, Advanced Micro Devices, Inc. [AMD/ATI] Strix [Radeon 880M / 890M] (rev c1)
- **tornadovm**: 8.3.1 (cuda)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Devices and tools | pass | 1 device(s), 7 tool(s) installed. |
| Vendor kernel times agree with TornadoVM's | fail | nsight-systems on cuda:0:0: s0.t0 13.5% off (96980202 vs 85418117 ns per call) |
| GPU state: sampled, and the same in two runs | fail | Two runs of the same program on cuda:0:0 worked in different states: power cap 1.5 s, 1492 of 3090 MHz while busy, 106 W limit against power cap 0.5 s, 1492 of 3090 MHz while busy, 101 W limit. |
| Two devices at once: each run records the other | skip | Measurements take the machine-wide lock; set TORNADO_PERF_LOCK_SCOPE=device to check two devices at once. |
| Every tool/target pair the matrix allows | pass | 9 agree, 0 disagree, 5 not compared. |
| Install and upgrade | manual | Install the new package over the previous release (.deb: `sudo apt install ./tornado-perf_*.deb`; it must upgrade, not conflict), run `tornado-perf system` and start the window (`tornadovm-perf-toolkit`); on macOS and Windows unpack the archive, or use Homebrew or Scoop, and do the same. |
| Metal: kernels and advice | skip | No Metal target on this machine. |

## Kernel times per call

| Tool | Target | Task | TornadoVM (ns) | Vendor tool (ns) | Difference |
|---|---|---|---|---|---|
| nsight-systems | cuda:0:0 | s0.t0 | 85418117 | 96980202 | 13.5% |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
