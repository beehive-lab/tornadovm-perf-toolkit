<h1 align="left">
  <img src="docs/pulse-logo.png" alt="TornadoVMPulse Logo" width="64" style="vertical-align: middle; margin-right: 15px;">
 TornadoVMPulse
</h1>
TornadoVMPulse is an interactive  profilling tool for visualizing and analyzing profiling data from <a href="https://tornadovm.readthedocs.io/en/latest/profiler.html">TornadoVM</a>. It provides deep insights into kernel execution, data transfer, memory, and power usage, with a modern, user-friendly interface.
<br>
<br>    

<p align="center">
  <img src="docs/main.png" alt="TornadoVMPulse Main Screenshot" width="1240"/>
</p>

---

## Features

- **Upload and Analyze Logs:** Supports TornadoVM profiler logs in JSON, log, or CSV format.
- **Automatic Conversion:** Raw logs are automatically converted to CSV for analysis.
- **Interactive Visualizations:**
  - Task Time Distribution (color-coded by task graph)
  - Memory Usage
  - Power Usage
  - Copy-In/Copy-Out Analysis
  - Total Execution Time Analysis (table, stacked bar, and sunburst chart)
  - Task Graph Analysis (per-task breakdown for a selected task graph)
- **Time units:** Report times in ns, µs, ms or seconds.
- **Downloadable Results:** Download generated CSVs after processing.
- **Modern UI:** Custom logo, collapsible info panels, and beautiful charts.

---

## Usage

TornadoVMPulse is part of the [TornadoVM Performance Toolkit](../../README.md). The desktop
application includes it; it can also be used on its own as a library or command-line tool.

1. **Install:**
   ```bash
   pip install ./packages/tornadovm-pulse
   ```

2. **Produce a profiler log** with TornadoVM:
   ```bash
   tornado --enableProfiler silent --dumpProfiler prof.json -cp app.jar com.example.Main
   ```

3. **Analyze it from the command line:**
   ```bash
   tornadovm-pulse prof.json --csv prof.csv --html report.html --unit ms
   ```
   The HTML report is self-contained (Plotly.js inlined) and opens offline in any browser.

4. **Or from Python:**
   ```python
   from tornadovm_pulse import ProfileData, charts
   profile = ProfileData.from_file("prof.json")
   profile.totals()
   charts.all_figures(profile)["breakdown_sunburst"].show()
   ```

---

## Visualizations & Metrics

### Task Time Distribution

- Bar chart showing the sum of kernel execution times for each task, color-coded by task graph.
- Pie chart for overall distribution.

**Example: Task Time Distribution as a Pie Chart (proportion of total kernel time per task):**
![Task Time Distribution Pie Chart](docs/task-time-distro.png)

**Example: Task Time Distribution as a Bar Chart (kernel time per task, color-coded by task graph):**
![Task Time Distribution Bar Chart](docs/task-time.png)

### Memory Usage
- Bar chart of total and average memory usage (copy-in bytes) for each task graph.

### Power Usage
- Bar chart of average power usage for each task graph.

### Copy-In/Copy-Out Analysis
- Table and bar chart showing time and number of data transfer operations, and their contribution to total execution time.

### Total Execution Time Analysis

- Table breaking down total execution time by task graph and action (kernel, dispatch, copy-in, copy-out), with percentages.
- Stacked bar chart for visual comparison.
- **Sunburst chart:** Hierarchical breakdown of total execution time by task graph and component, with interactive tooltips.

**Example Table, Stacked Bar, and Sunburst Chart:**
![Total Execution Time Analysis](docs/total-exec-time.png)

### Task Graph Analysis
- Dropdown to select a specific task graph.
- Stacked bar chart showing how time is spent (kernel, copy-in, copy-out, dispatch) for each task in the selected graph.
- Memory usage per task (if available).

### Summary Statistics
- Statistical summary of the selected metrics.

### Raw Data
- View the raw input data as a DataFrame.

---

## About the TornadoVM Profiler

- [Official Documentation](https://tornadovm.readthedocs.io/en/latest/profiler.html)
- Enable the profiler with `--enableProfiler console` or `silent` or via the `ExecutionPlan` API.
- Profiler output includes kernel, dispatch, copy-in/out, and power metrics.
- Supported power metrics: NVIDIA NVML (OpenCL/PTX) and oneAPI Level Zero SYSMAN (SPIRV).
- Save profiler output with `--dumpProfiler <FILENAME>`.

---

## Acknowledgments

This work is partially funded by the following EU & UKRI grants (most recent first):

- EU Horizon Europe & UKRI [AERO 101092850](https://aero-project.eu/).
- EU Horizon Europe & UKRI [P2CODE 101093069](https://p2code-project.eu/).
- EU Horizon Europe & UKRI [ENCRYPT 101070670](https://encrypt-project.eu).
- EU Horizon Europe & UKRI [TANGO 101070052](https://tango-project.eu).

-----------

## License

[![License: Apache 2](https://img.shields.io/badge/License-Apache%202.0-red.svg)](https://github.com/beehive-lab/TornadoVMPulse/blob/main/LICENSE)

---
