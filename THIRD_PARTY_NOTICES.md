# Third-party software

The TornadoVM Performance Toolkit is licensed under the Apache License 2.0 (see `LICENSE` and `NOTICE`).
Only permissively licensed software is distributed with it; `tools/check_java_licenses.py` (the Java packages)
and `tools/check_licenses.py` (the Python packages) check this, and CI runs both.

## The command-line packages (`tornado-perf-<version>.tar.gz`, `.zip`, `.deb`, Homebrew, Scoop)

| Component | Version | License | Notes |
|---|---|---|---|
| The toolkit (`tornado-perf-cli`, `-core`, `-pulse`, `-viz`) | | Apache-2.0 | |
| Jackson (core, databind, annotations, dataformat-toml) | 2.18.2 | Apache-2.0 | JSON and TOML. Each jar keeps its `META-INF/LICENSE` and `NOTICE` |
| FastDoubleParser (inside jackson-core) | | MIT, with parts under BSL-1.0, MIT and BSD-2-Clause | Notices in `META-INF/` of `jackson-core-2.18.2.jar` |
| plotly.js (`plotly.js-dist-min`, through WebJars) | 4.3.1 | MIT | The charts of HTML reports; license below and in the jar |

No Java runtime is included: `tornado-perf` runs on the JDK 21+ that the user installs (for example Temurin,
or the JDK that TornadoVM uses), under that JDK's own license.

## Local desktop builds (`java/package.sh`, `package.cmd`; not released)

Until the desktop app moves to the operating system's web view (see `docs/history/PLAN-2026-12.md`), local
jpackage builds of it contain a Java runtime (OpenJDK, GPL-2.0 with the Classpath Exception; notices in the
image's `legal/` folder) and OpenJFX (GPL-2.0 with the Classpath Exception), whose `javafx-web` and `javafx-media`
jars contain WebKit (LGPL-2.1 and BSD parts), GStreamer (LGPL-2.0+), ICU (Unicode license) and libxml2/libxslt
(MIT). Releases do not include them; the window runs from the source tree, where Maven downloads JavaFX.

## Used from the operating system or the user's machine, never bundled

| Component | License | Notes |
|---|---|---|
| The JDK | GPL-2.0 with the Classpath Exception (OpenJDK builds) | Installed by the user |
| TornadoVM | Apache-2.0 and GPL-2.0-CE | Installed by the user |

## The Python packages (TornadoPulse, TornadoViz)

`packages/tornadovm-pulse` and `packages/tornadoviz` are published as wheels; their dependencies
(pandas, NumPy, Plotly and others) are installed by pip, not bundled. `tools/check_licenses.py`
checks that they are permissively licensed, and CI runs it.

## External profiling tools

NVIDIA Nsight Systems, Intel VTune Profiler, AMD Radeon GPU Profiler, AMD rocprofv3, AMD uProf,
async-profiler and Linux perf are **not distributed** with the toolkit. They are detected on the
user's machine and started as separate programs; users install them from their vendors under the
vendors' licenses.

## Imported code

`packages/tornadovm-pulse` (TornadoVMPulse) and `packages/tornadoviz` (TornadoViz) were imported
with their full history from `beehive-lab/TornadoVMPulse` and `beehive-lab/tornadoviz`, both
Apache-2.0. Their `LICENSE` and `CITATION.cff` files are kept in place.

## Icon

The application icon (`packaging/icons/icon.svg`) combines the TornadoVM mark, redrawn as a
vector from the logo in the TornadoVM repository, with a stopwatch. The TornadoVM name and mark
belong to the TornadoVM project (see `NOTICE`).

## plotly.js license

```
MIT License

Copyright (c) 2016-2024 Plotly Technologies Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```
