# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T11:11:14+00:00. Result: **passed**.

- **os**: macos 26.7.3
- **arch**: arm64
- **cpu**: Apple M4 Pro
- **gpus**: Apple M4 Pro
- **tornadovm**: 8.3.0 (metal)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Devices and tools | pass | 1 device(s), 5 tool(s) installed. |
| Vendor kernel times agree with TornadoVM's | skip | No device with a vendor kernel tool (nsight-systems, rocprofv3) installed and supported. |
| GPU state: sampled, and the same in two runs | skip | No NVIDIA GPU. |
| Two devices at once: each run records the other | skip | Measurements take the machine-wide lock; set TORNADO_PERF_LOCK_SCOPE=device to check two devices at once. |
| Every tool/target pair the matrix allows | pass | 5 agree, 0 disagree, 5 not compared. |
| Install and upgrade | manual | Install the new package over the previous release (.deb: `sudo apt install ./tornado-perf_*.deb`; it must upgrade, not conflict), run `tornado-perf system` and start the window (`tornadovm-perf-toolkit`); on macOS and Windows unpack the archive, or use Homebrew or Scoop, and do the same. |
| Metal: kernels and advice | manual | Profile examples/matmul on the Metal target with goal kernels (tornado-perf --json run --target metal:0:0 --goal kernels -- examples/matmul/MatMul.java 4096 20): the kernel-bound finding must show local memory and matrix units as recorded (false for this kernel) and point to KernelContext tiling, then simdgroup matrix operations. |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
