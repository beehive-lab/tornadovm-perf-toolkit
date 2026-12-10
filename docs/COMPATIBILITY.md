# Compatibility: backends and tools

Made from `java/core/src/main/resources/tornado-perf/compat/matrix.toml` and `Backends.java` by
`CompatTableTest`; do not edit by hand. After changing the matrix, run
`mvn test -Dtornado.perf.updateFixtures=true` (see [DEVELOPING.md](DEVELOPING.md#expected-results-of-the-tests)).

## Backend names

The toolkit names a target's backend from the `Driver:` line of `tornado --devices`.

| Backend | Driver line contains | Runs |
|---|---|---|
| `opencl` | `OpenCL` | OpenCL C on any OpenCL device (GPUs, CPUs, FPGAs) |
| `ptx` | `PTX` | PTX, NVIDIA GPUs |
| `cuda` | `CUDA` | CUDA, NVIDIA GPUs (TornadoVM's newer CUDA backend) |
| `hip` | `HIP` | HIP, AMD GPUs (ROCm) |
| `spirv` | `SPIR-V` | SPIR-V, mainly Intel GPUs and CPUs |
| `metal` | `Metal` | Metal, Apple GPUs (macOS) |
| `java` | (no TornadoVM) | plain Java on the JVM, without TornadoVM (the baseline) |

Vendors: `amd`, `apple`, `arm`, `intel`, `nvidia`, `other`. Device types: `accelerator`, `cpu`, `fpga`, `gpu`, `jvm`. Operating systems: `linux`, `macos`, `windows`.

## What each tool gives on typical targets

Linux unless the column says otherwise. `yes`: supported, `partly`: some data (see the rule), `no`: unsupported;
`?`: the rule has not been confirmed on real hardware yet.

| Tool | PTX, NVIDIA GPU | CUDA, NVIDIA GPU | OpenCL, NVIDIA GPU | HIP, AMD GPU | OpenCL, AMD GPU | SPIR-V, Intel GPU | OpenCL, Intel GPU | OpenCL, Intel CPU | OpenCL, AMD CPU | Metal, Apple GPU (macOS) | Plain Java, Intel host | Plain Java, AMD host |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| `tornado-profiler` | yes | yes | yes | yes | yes | yes | yes | yes | yes | yes | no | no |
| `tornado-bytecodes` | yes | yes | yes | yes | yes | yes | yes | yes | yes | yes | no | no |
| `tornado-kernels` | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | no | no |
| `jfr` | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? |
| `jmh` | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? |
| `nsight-systems` | yes ? | yes ? | partly ? | no | no | no | no | partly ? | partly ? | no | partly ? | partly ? |
| `vtune` | partly ? | partly ? | partly ? | partly ? | partly ? | yes ? | yes ? | yes ? | partly ? | no | yes ? | partly ? |
| `rgp` | no | no | no | no ? | partly ? | no | no | no | no | no | no | no |
| `rocprofv3` | no | no | no | yes | partly ? | no | no | no | no | no | no | no |
| `uprof` | partly ? | partly ? | partly ? | partly ? | partly ? | partly ? | partly ? | partly ? | yes ? | no | partly ? | yes ? |
| `async-profiler` | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? | yes ? |
| `perf` | partly ? | partly ? | partly ? | partly ? | partly ? | partly ? | partly ? | yes ? | yes ? | no | yes ? | yes ? |

## Rules to confirm on hardware

21 of 34 rules are not confirmed yet. Each needs a run on a matching machine; then set `verified = true`
in the matrix, with a comment on what was checked.

| Tool | Applies to | Status | Gives, or why not |
|---|---|---|---|
| `tornado-kernels` | any target | supported | The OpenCL C / PTX / CUDA C / HIP C / SPIR-V / Metal code TornadoVM generates for each task (--printKernel). |
| `jmh` | any target | supported | JMH benchmark scores; in JMH mode the benchmark JVMs get the TornadoVM flags. |
| `jfr` | any target | supported | Java host side: hot methods, JIT compilation, GC, allocation, threads. |
| `async-profiler` | os linux/macos | supported | Java host side: CPU / wall-clock / allocation flame graphs with Java and native frames. |
| `nsight-systems` | backends ptx/cuda, vendors nvidia | supported | CUDA kernel and memory-copy timeline, CUDA API calls, OS runtime, CPU sampling of the JVM. |
| `nsight-systems` | backends opencl, vendors nvidia | partial | CPU sampling and OS runtime of the JVM. OpenCL kernels on NVIDIA GPUs are not traced by Nsight Systems; use the PTX backend for kernel-level data. |
| `nsight-systems` | any target | partial | CPU sampling and OS runtime of the JVM and of the CPU OpenCL runtime threads. No device-level data for CPU execution. |
| `vtune` | backends spirv/opencl, vendors intel, device types gpu | supported | GPU Compute/Media Hotspots: kernel time, EU occupancy, memory bandwidth, host-device transfers. |
| `vtune` | backends spirv/opencl, vendors intel, device types cpu | supported | Hotspots and Threading for OpenCL CPU kernels and the JVM (hardware event-based sampling). |
| `vtune` | backends spirv/opencl, vendors amd, device types cpu | partial | User-mode sampling hotspots for OpenCL CPU kernels and the JVM. Hardware event-based sampling is not available on AMD CPUs. |
| `vtune` | backends java, host vendors intel | supported | Hotspots and Threading of the plain-Java run. |
| `vtune` | any target | partial | Host-side hotspots of the JVM and the TornadoVM runtime. VTune has no device-level data for this device; only the host side is profiled. |
| `rgp` | backends opencl, vendors amd, device types gpu | partial | Wavefront occupancy, barriers and instruction timing of captured dispatches (RDNA GPUs). Captures are triggered from the Radeon Developer Panel (no headless capture); compute/OpenCL support depends on the driver version. |
| `rgp` | backends hip | unsupported | Not checked with TornadoVM's HIP backend yet: Radeon GPU Profiler captures through the Radeon Developer Panel; use rocprofv3 for HIP kernels. |
| `rocprofv3` | os linux, backends opencl, vendors amd, device types gpu | partial | Kernel dispatch trace and per-kernel statistics through the ROCm HSA runtime. Works when the AMD OpenCL runtime is ROCm-based; not with legacy OpenCL drivers. |
| `uprof` | vendors amd, device types cpu | supported | Time-based and IBS sampling of OpenCL CPU kernels and the JVM; per-core and NUMA metrics. |
| `uprof` | vendors intel, device types cpu | partial | Time-based sampling of OpenCL CPU kernels and the JVM. Only time-based sampling is available on Intel CPUs. |
| `uprof` | backends java, host vendors amd | supported | Time-based and IBS sampling of the plain-Java run. |
| `uprof` | any target | partial | Host-side time-based sampling of the JVM. uProf has no device-level data for this device. |
| `perf` | device types cpu/jvm | supported | CPU sampling with call stacks of OpenCL CPU kernels and the JVM (JIT frames via perf map). |
| `perf` | any target | partial | Host-side CPU sampling of the JVM. perf has no device-level data for GPUs. |
