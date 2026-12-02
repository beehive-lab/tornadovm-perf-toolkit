# Third-party software

The TornadoVM Performance Toolkit is licensed under the Apache License 2.0 (see `LICENSE`).
Only permissively licensed components are bundled in the installers; CI enforces this with
`tools/check_licenses.py` on every OS before packaging.

## Bundled in the installers (Windows, macOS) and installed by the Linux installer

| Component | License | Notes |
|---|---|---|
| Python runtime | PSF-2.0 | Bundled by PyInstaller (Windows, macOS) |
| pandas | BSD-3-Clause | |
| NumPy | BSD-3-Clause (some parts 0BSD, MIT, Zlib, CC0-1.0) | |
| python-dateutil | BSD-3-Clause / Apache-2.0 | pandas dependency |
| tzdata | Apache-2.0 | pandas dependency |
| Plotly (Python) and plotly.js | MIT | plotly.js is loaded from the plotly package |
| narwhals | MIT | plotly dependency |
| NetworkX | BSD-3-Clause | |
| platformdirs | MIT | |
| typing_extensions | PSF-2.0 | |
| pywebview | BSD-3-Clause | Native window using the OS web view |
| bottle | MIT | pywebview dependency; its HTTP server is **not** used (`http_server=False`) |
| proxy_tools | MIT | pywebview dependency |
| pythonnet, clr_loader, cffi, pycparser | MIT / MIT / MIT / BSD-3-Clause | Windows only (pywebview) |
| Microsoft WebView2 SDK assemblies | Microsoft WebView2 SDK license | Windows only, shipped inside pywebview. **Review the license text before the first Windows release.** |
| PyObjC | MIT | macOS only (pywebview) |
| PyInstaller bootloader | GPL-2.0 with bootloader exception | The exception allows distributing the bundled application under any license |

## Used from the operating system, never bundled

| Component | License | Notes |
|---|---|---|
| Microsoft Edge WebView2 Runtime | Microsoft | Part of Windows 10/11 |
| WKWebView | Apple | Part of macOS |
| PyGObject, WebKitGTK | LGPL-2.1+ | Linux: installed from the distribution's packages |
| JDK, TornadoVM | GPL-2.0 with Classpath Exception / Apache-2.0 and GPL-2.0-CE | Installed by the user |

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
