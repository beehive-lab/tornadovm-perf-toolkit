// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The names the toolkit uses for backends, vendors, device types and operating systems: the values
 * of a {@link Target} and of the filters in the compatibility matrix. docs/COMPATIBILITY.md is made
 * from this table and the matrix ({@link CompatTable}).
 */
public final class Backends {
    private Backends() {}

    /** One backend: its id, the text that names it in the Driver: lines of {@code tornado --devices}, and what it runs. */
    public record Backend(String id, String driver, String runs) {}

    public static final List<Backend> ALL = List.of(
            new Backend("opencl", "OpenCL", "OpenCL C on any OpenCL device (GPUs, CPUs, FPGAs)"),
            new Backend("ptx", "PTX", "PTX, NVIDIA GPUs"),
            new Backend("cuda", "CUDA", "CUDA, NVIDIA GPUs (TornadoVM's newer CUDA backend)"),
            new Backend("hip", "HIP", "HIP, AMD GPUs (ROCm)"),
            new Backend("spirv", "SPIR-V", "SPIR-V, mainly Intel GPUs and CPUs"),
            new Backend("metal", "Metal", "Metal, Apple GPUs (macOS)"),
            new Backend("java", "", "plain Java on the JVM, without TornadoVM (the baseline)"));

    public static final Set<String> IDS = ALL.stream().map(Backend::id).collect(Collectors.toUnmodifiableSet());
    public static final Set<String> VENDORS = Set.of("nvidia", "amd", "intel", "apple", "arm", "other");
    public static final Set<String> DEVICE_TYPES = Set.of("gpu", "cpu", "fpga", "accelerator", "jvm");
    public static final Set<String> OS = Set.of("linux", "windows", "macos");

    /** The allowed values of each filter of a matrix rule. */
    public static final Map<String, Set<String>> FILTER_VALUES = Map.of(
            "os", OS, "backends", IDS, "vendors", VENDORS, "device_types", DEVICE_TYPES, "host_vendors", VENDORS);
}
