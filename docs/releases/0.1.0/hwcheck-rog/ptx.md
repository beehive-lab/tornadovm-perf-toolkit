# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T13:42:20+00:00. Result: **failed**.

- **os**: linux 7.0.0-48-generic
- **arch**: x86_64
- **cpu**: AMD Ryzen AI 9 HX 370 w/ Radeon 890M
- **gpus**: NVIDIA GeForce RTX 5080 Laptop GPU, Advanced Micro Devices, Inc. [AMD/ATI] Strix [Radeon 880M / 890M] (rev c1)
- **tornadovm**: 4.0.1-jdk25 (ptx)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Devices and tools | pass | 1 device(s), 7 tool(s) installed. |
| Vendor kernel times agree with TornadoVM's | fail | nsight-systems on ptx:0:0: s0.t0 5.6% off (252568072 vs 239130368 ns per call) |
| Every tool/target pair the matrix allows | pass | 9 agree, 0 disagree, 5 not compared. |

## Kernel times per call

| Tool | Target | Task | TornadoVM (ns) | Vendor tool (ns) | Difference |
|---|---|---|---|---|---|
| nsight-systems | ptx:0:0 | s0.t0 | 239130368 | 252568072 | 5.6% |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
