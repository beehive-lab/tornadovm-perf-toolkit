# TornadoVM Performance Toolkit: hardware check

Created: 2026-12-24T13:38:58+00:00. Result: **passed**.

- **os**: linux 7.0.0-48-generic
- **arch**: x86_64
- **cpu**: AMD Ryzen AI 9 HX 370 w/ Radeon 890M
- **gpus**: NVIDIA GeForce RTX 5080 Laptop GPU, Advanced Micro Devices, Inc. [AMD/ATI] Strix [Radeon 880M / 890M] (rev c1)
- **tornadovm**: 8.3.1 (cuda)
- **jdk**: OpenJDK 25.0.2
- **lock_scope**: machine

| Check | Result | Detail |
|---|---|---|
| Vendor kernel times agree with TornadoVM's | pass | 1 run(s) within 5% per call. |

## Kernel times per call

| Tool | Target | Task | TornadoVM (ns) | Vendor tool (ns) | Difference |
|---|---|---|---|---|---|
| nsight-systems | cuda:0:0 | s0.t0 | 97374827 | 96955547 | 0.4% |

Attach this file and hwcheck-report.json to the release; a failed check names what to look at.
