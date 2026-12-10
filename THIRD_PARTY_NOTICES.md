# Third-party software

The TornadoVM Performance Toolkit is licensed under the Apache License 2.0 (see `LICENSE`).

## Bundled in the installers (`.deb`, `.rpm`, `.dmg`, `.msi`)

The installers are made with `jpackage` (`java/package.sh`, `java/package.cmd`) and contain:

| Component | License | Notes |
|---|---|---|
| Java runtime (OpenJDK, trimmed with jlink) | GPL-2.0 with Classpath Exception | The runtime of the JDK that built the installer; its legal notices are in the image's `legal/` folder |
| OpenJFX 21 (base, graphics, controls, media, web) | GPL-2.0 with Classpath Exception | The window and its WebView; javafx-web contains WebKit (LGPL-2.1 and BSD-licensed parts) and its own third-party notices |
| Jackson (core, databind, annotations, dataformat-toml) | Apache-2.0 | JSON and TOML |
| plotly.js (`plotly.js-dist-min`, through WebJars) | MIT | The charts |

The JDK and OpenJFX are under GPL-2.0 with the Classpath Exception, which allows linking them with
an application under any license; they are the platform the toolkit runs on, not part of its code.

## Used from the operating system, never bundled

| Component | License | Notes |
|---|---|---|
| GTK 3, OpenGL and the other system libraries of the `.deb`'s dependencies | Various (mostly LGPL) | Linux: installed from the distribution's packages |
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
belong to the TornadoVM project.
