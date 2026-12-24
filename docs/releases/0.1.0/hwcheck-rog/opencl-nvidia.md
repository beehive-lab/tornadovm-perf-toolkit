# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T13:39:59+00:00. Result: **failed**.

- **os**: linux 7.0.0-48-generic
- **arch**: x86_64
- **cpu**: AMD Ryzen AI 9 HX 370 w/ Radeon 890M
- **gpus**: NVIDIA GeForce RTX 5080 Laptop GPU, Advanced Micro Devices, Inc. [AMD/ATI] Strix [Radeon 880M / 890M] (rev c1)
- **tornadovm**: 5.2.0-jdk25 (opencl)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Devices and tools | pass | 1 device(s), 7 tool(s) installed. |
| Vendor kernel times agree with TornadoVM's | skip | No device with a vendor kernel tool (nsight-systems, rocprofv3) installed and supported. |
| GPU state: sampled, and the same in two runs | fail | Two runs of the same program on opencl:0:0 worked in different states: power cap 2.0 s, 2265 of 3090 MHz while busy, 80 W limit against power cap 2.0 s, 2152 of 3090 MHz while busy, 103 W limit. |
| Two devices at once: each run records the other | skip | Measurements take the machine-wide lock; set TORNADO_PERF_LOCK_SCOPE=device to check two devices at once. |
| Every tool/target pair the matrix allows | pass | 9 agree, 0 disagree, 5 not compared. |
| Install and upgrade | manual | Install the new package over the previous release (.deb: `sudo apt install ./tornado-perf_*.deb`; it must upgrade, not conflict), run `tornado-perf system` and start the window (`tornadovm-perf-toolkit`); on macOS and Windows unpack the archive, or use Homebrew or Scoop, and do the same. |
| Metal: kernels and advice | skip | No Metal target on this machine. |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
