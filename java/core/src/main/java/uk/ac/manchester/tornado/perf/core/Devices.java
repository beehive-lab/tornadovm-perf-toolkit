// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Normalized names for vendors, device types and backends, and parsing of `tornado --devices`. */
public final class Devices {
    private Devices() {}

    private static final String[][] VENDORS = {
            {"nvidia", "nvidia|geforce|quadro|tesla|rtx|cuda"},
            {"amd", "\\bamd\\b|radeon|ryzen|epyc|threadripper|advanced micro devices|gfx\\d"},
            {"intel", "intel|xeon|core\\(tm\\)|\\barc\\b|iris|uhd graphics|level ?zero"},
            {"apple", "apple|\\bm[1-9]\\b"},
            {"arm", "\\barm\\b|mali|neoverse|ampere|graviton"},
    };
    private static final Pattern CPU = Pattern.compile(
            "\\bcpu\\b|core\\(tm\\)|xeon|ryzen|epyc|threadripper|pthread|graviton|neoverse|@ ?\\d+(\\.\\d+)? ?ghz");
    private static final Pattern FPGA = Pattern.compile("fpga|stratix|arria|agilex|alveo|xilinx|emulation device");
    /** Terminal colour codes (TornadoVM's Metal backend prints its runtime name in colour). */
    public static final Pattern ANSI = Pattern.compile("\\x1b\\[[0-9;?]*[ -/]*[@-~]|\\x1b[@-Z\\\\-_]");

    public static String stripAnsi(String text) { return ANSI.matcher(text == null ? "" : text).replaceAll(""); }

    public static String normalizeVendor(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        for (String[] v : VENDORS) if (Pattern.compile(v[1]).matcher(low).find()) return v[0];
        return "other";
    }

    public static String guessDeviceType(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (FPGA.matcher(low).find()) return "fpga";
        if (CPU.matcher(low).find()) return "cpu";
        return "gpu";
    }

    private static final Pattern HIP = Pattern.compile("(?<![a-z])hip");

    public static String normalizeBackend(String text) {
        String low = text.toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (low.contains("spirv")) return "spirv";
        if (low.contains("ptx")) return "ptx";
        if (low.contains("cuda")) return "cuda";  // TornadoVM's CUDA backend (Driver: CUDADriver)
        if (HIP.matcher(text.toLowerCase(Locale.ROOT)).find()) return "hip"; // TornadoVM's HIP backend (Driver: HIPDriver; not "chip")
        if (low.contains("opencl")) return "opencl";
        if (low.contains("metal")) return "metal";
        return low.isEmpty() ? "unknown" : low;
    }

    private static final Pattern DRIVER = Pattern.compile("^\\s*Driver:\\s*(.+?)\\s*$");
    private static final Pattern DEVICE = Pattern.compile("Tornado device=(\\d+:\\d+)(.*)$");
    private static final Pattern BRACKET = Pattern.compile("\\[([^\\]]+)\\]");
    private static final Pattern TYPE = Pattern.compile("(?i)Device Type:\\s*(\\w+)");

    /** Parse `tornado --devices` (whitespace and extra properties vary between versions). */
    public static List<Target> parseDevices(String output) {
        List<Target> targets = new ArrayList<>();
        String driver = "";
        Target current = null;
        boolean expectDescription = false;
        for (String line : stripAnsi(output).split("\\R")) {
            if (line.isBlank()) continue;
            Matcher m = DRIVER.matcher(line);
            if (m.matches()) {
                driver = m.group(1);
                current = null;
                expectDescription = false;
                continue;
            }
            m = DEVICE.matcher(line);
            if (m.find()) {
                current = new Target(normalizeBackend(driver), "other", "gpu", "");
                current.deviceId = m.group(1);
                current.isDefault = m.group(2).toUpperCase(Locale.ROOT).contains("DEFAULT");
                targets.add(current);
                expectDescription = true;
                continue;
            }
            if (current == null) continue;
            String stripped = line.strip();
            if (expectDescription) {
                expectDescription = false;
                String[] parts = stripped.split("--");
                for (int i = 0; i < parts.length; i++) parts[i] = parts[i].strip();
                if (parts.length > 0 && !parts[0].isEmpty() && !normalizeBackend(parts[0]).equals("unknown")) {
                    current.backend = normalizeBackend(parts[0]);
                }
                String name = parts.length > 0 ? parts[parts.length - 1] : stripped;
                String runtime = "";
                Matcher b = BRACKET.matcher(stripped);
                if (b.find()) runtime = b.group(1);
                else if (parts.length >= 3) runtime = parts[1];
                else if (stripped.toLowerCase(Locale.ROOT).replace(" ", "").contains("levelzero")) runtime = "LevelZero";
                name = name.replaceFirst("(?i)^SPIRV\\s+(LevelZero|OpenCL)\\s*-\\s*", "").strip();
                current.name = name;
                current.runtime = runtime;
                current.vendor = normalizeVendor(name + " " + runtime);
                current.deviceType = guessDeviceType(name);
                if (current.vendor.equals("other")) current.vendor = normalizeVendor(runtime);
                continue;
            }
            Matcher t = TYPE.matcher(stripped);
            if (t.lookingAt()) {
                switch (t.group(1).toLowerCase(Locale.ROOT)) {
                    case "cpu" -> current.deviceType = "cpu";
                    case "gpu" -> current.deviceType = "gpu";
                    case "accelerator" -> current.deviceType = "accelerator";
                    case "fpga" -> current.deviceType = "fpga";
                    default -> { }
                }
            }
        }
        return targets;
    }

    /** {@code tornado.backends=opencl-backend,ptx-backend} -> [opencl, ptx]. */
    public static List<String> parseBackendFile(String text) {
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).contains("backend")) {
                TreeSet<String> out = new TreeSet<>();
                for (String v : line.substring(eq + 1).split(",")) {
                    if (!v.isBlank()) out.add(normalizeBackend(v.replace("-backend", "")));
                }
                return new ArrayList<>(out);
            }
        }
        return List.of();
    }

    public static String parseVersion(String output) {
        Matcher m = Pattern.compile("(?i)version\\s*[=:]?\\s*v?(\\d+\\.\\d+(?:\\.\\d+)?[\\w.-]*)").matcher(output);
        if (m.find()) return m.group(1);
        m = Pattern.compile("(\\d+\\.\\d+\\.\\d+[\\w.-]*)").matcher(output);
        return m.find() ? m.group(1) : "";
    }
}
