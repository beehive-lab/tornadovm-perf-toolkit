// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * docs/COMPATIBILITY.md, made from {@link Backends} and the compatibility matrix: the backend names, what
 * each tool gives on typical targets, and the rules still to confirm on real hardware. A test keeps the
 * file in step with the matrix.
 */
public final class CompatTable {
    private CompatTable() {}

    /** A typical target: a column of the table. */
    public record Column(String label, String backend, String vendor, String deviceType, String os, String hostVendor) {
        Target target() { return new Target(backend, vendor, deviceType, label); }
    }

    public static final List<Column> COLUMNS = List.of(
            new Column("PTX, NVIDIA GPU", "ptx", "nvidia", "gpu", "linux", "amd"),
            new Column("CUDA, NVIDIA GPU", "cuda", "nvidia", "gpu", "linux", "amd"),
            new Column("OpenCL, NVIDIA GPU", "opencl", "nvidia", "gpu", "linux", "amd"),
            new Column("HIP, AMD GPU", "hip", "amd", "gpu", "linux", "amd"),
            new Column("OpenCL, AMD GPU", "opencl", "amd", "gpu", "linux", "amd"),
            new Column("SPIR-V, Intel GPU", "spirv", "intel", "gpu", "linux", "intel"),
            new Column("OpenCL, Intel GPU", "opencl", "intel", "gpu", "linux", "intel"),
            new Column("OpenCL, Intel CPU", "opencl", "intel", "cpu", "linux", "intel"),
            new Column("OpenCL, AMD CPU", "opencl", "amd", "cpu", "linux", "amd"),
            new Column("Metal, Apple GPU (macOS)", "metal", "apple", "gpu", "macos", "apple"),
            new Column("Plain Java, Intel host", "java", "other", "jvm", "linux", "intel"),
            new Column("Plain Java, AMD host", "java", "other", "jvm", "linux", "amd"));

    /** Tools in a fixed order: the built-in sources, then the external tools as Tools lists them. */
    static final List<String> TOOLS = Stream.concat(
            Stream.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr", "jmh"),
            Tools.SPECS.stream().map(Tools.Spec::id)).toList();

    private static String cell(Compat.Support s) {
        String word = switch (s.status()) {
            case "supported" -> "yes";
            case "partial" -> "partly";
            default -> "no";
        };
        return s.verified() ? word : word + " ?";
    }

    private static String filters(JsonNode rule) {
        List<String> parts = new ArrayList<>();
        for (String key : List.of("os", "backends", "vendors", "device_types", "host_vendors")) {
            JsonNode v = rule.get(key);
            if (v == null) continue;
            List<String> values = Json.strings(v);
            if (values.isEmpty() || values.contains("*")) continue;
            parts.add(key.replace('_', ' ') + " " + String.join("/", values));
        }
        return parts.isEmpty() ? "any target" : String.join(", ", parts);
    }

    private static String cellText(String s) { return s.replace("|", "\\|").strip(); }

    public static String markdown() {
        StringBuilder md = new StringBuilder();
        md.append("# Compatibility: backends and tools\n\n")
          .append("Made from `java/core/src/main/resources/tornado-perf/compat/matrix.toml` and `Backends.java` by\n")
          .append("`CompatTableTest`; do not edit by hand. After changing the matrix, run\n")
          .append("`mvn test -Dtornado.perf.updateFixtures=true` (see [DEVELOPING.md](DEVELOPING.md#expected-results-of-the-tests)).\n\n");

        md.append("## Backend names\n\n")
          .append("The toolkit names a target's backend from the `Driver:` line of `tornado --devices`.\n\n")
          .append("| Backend | Driver line contains | Runs |\n|---|---|---|\n");
        for (Backends.Backend b : Backends.ALL) {
            md.append("| `").append(b.id()).append("` | ").append(b.driver().isEmpty() ? "(no TornadoVM)" : "`" + b.driver() + "`")
              .append(" | ").append(b.runs()).append(" |\n");
        }
        md.append("\nVendors: ").append(sorted(Backends.VENDORS)).append(". Device types: ").append(sorted(Backends.DEVICE_TYPES))
          .append(". Operating systems: ").append(sorted(Backends.OS)).append(".\n\n");

        md.append("## What each tool gives on typical targets\n\n")
          .append("Linux unless the column says otherwise. `yes`: supported, `partly`: some data (see the rule), `no`: unsupported;\n")
          .append("`?`: the rule has not been confirmed on real hardware yet.\n\n")
          .append("| Tool |");
        COLUMNS.forEach(c -> md.append(' ').append(c.label()).append(" |"));
        md.append("\n|---|");
        COLUMNS.forEach(c -> md.append("---|"));
        md.append('\n');
        for (String tool : TOOLS) {
            md.append("| `").append(tool).append("` |");
            for (Column c : COLUMNS) {
                md.append(' ').append(cell(Compat.evaluate(tool, c.target(), c.os(), c.hostVendor()))).append(" |");
            }
            md.append('\n');
        }

        List<JsonNode> open = Compat.rules().stream().filter(r -> !r.path("verified").asBoolean(false)).toList();
        md.append("\n## Rules to confirm on hardware\n\n")
          .append(open.size()).append(" of ").append(Compat.rules().size())
          .append(" rules are not confirmed yet. Each needs a run on a matching machine; then set `verified = true`\n")
          .append("in the matrix, with a comment on what was checked.\n\n")
          .append("| Tool | Applies to | Status | Gives, or why not |\n|---|---|---|---|\n");
        for (JsonNode r : open) {
            String text = Json.text(r, "captures");
            String reason = Json.text(r, "reason");
            if (!reason.isEmpty()) text = text.isEmpty() ? reason : text + " " + reason;
            md.append("| `").append(Json.text(r, "tool")).append("` | ").append(filters(r)).append(" | ")
              .append(Json.text(r, "status")).append(" | ").append(cellText(text)).append(" |\n");
        }
        return md.toString();
    }

    private static String sorted(java.util.Set<String> values) {
        return String.join(", ", values.stream().sorted().map(v -> "`" + v + "`").toList());
    }
}
