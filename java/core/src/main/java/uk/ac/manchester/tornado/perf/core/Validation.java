// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Phase 0 validation kit: run every (tool, target) combination the matrix allows on this machine with a small
 * TornadoVM application and record what actually works.
 */
public final class Validation {
    static final Set<String> DEVICE_LEVEL = Set.of("nsight-systems", "vtune", "rocprofv3");

    private Validation() {}

    /** TornadoVM's bundled examples (verify the class and task names for the installed version). */
    public static RunConfig defaultApp() {
        RunConfig c = new RunConfig();
        c.name = "validation";
        c.mode = "module";
        c.module = "tornado.examples/uk.ac.manchester.tornado.examples.compute.MatrixMultiplication2D";
        c.appArgs = new ArrayList<>(List.of("512"));
        c.deviceTasks = new ArrayList<>(List.of("s0.t0"));
        c.timeoutS = 900;
        return c;
    }

    /** null: not comparable (not run, skipped, manual). */
    static Boolean agrees(String expected, String observed) {
        if (Set.of("not-run", "skipped", "manual", "blocked").contains(observed)) return null;
        return switch (expected) {
            case "supported" -> observed.equals("works");
            case "partial" -> observed.equals("works") || observed.equals("no-device-data");
            default -> observed.equals("fails");
        };
    }

    /** Why this machine keeps the tool from recording at all, or null: perf with kernel.perf_event_paranoid above 1. */
    static String blockedBy(Environment env, String tool) {
        Tools.Status st = env.tools.get(tool);
        if (st == null) return null;
        for (String note : st.notes) if (tool.equals("perf") && note.startsWith("kernel.perf_event_paranoid=")) return note;
        return null;
    }

    public static ObjectNode validate(Environment env, SessionStore store, RunConfig config, List<String> tools, boolean includeUnsupported,
                                      Consumer<String> progress) throws IOException {
        if (config == null) config = defaultApp();
        ObjectNode report = Json.object();
        report.put("created", OffsetDateTime.now(ZoneOffset.UTC).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME).replace("Z", "+00:00"));
        ObjectNode machine = report.putObject("machine");
        List<String> gpus = env.hardware.gpus().stream().map(Probes.Gpu::name).toList();
        List<String> installed = new ArrayList<>();
        env.tools.values().forEach(t -> { if (t.installed) installed.add((t.id + " " + t.version).strip()); });
        machine.put("os", env.hardware.os() + " " + env.hardware.osRelease()).put("arch", env.hardware.arch()).put("cpu", env.hardware.cpuModel())
                .put("gpus", gpus.isEmpty() ? "none" : String.join(", ", gpus))
                .put("tornadovm", env.tornado.version + " (" + String.join(", ", env.tornado.backends) + ")")
                .put("jdk", env.jdk.vendor() + " " + env.jdk.version()).put("java", Runtime.version().toString())
                .put("tools", String.join(", ", installed));
        ArrayNode checks = report.putArray("checks");
        Runner runner = new Runner(store);
        if (tools == null || tools.isEmpty()) {
            tools = Adapters.ALL.keySet().stream().filter(t -> env.tools.get(t) != null && env.tools.get(t).installed).toList();
        }
        for (Target target : env.targets()) {
            for (String tool : tools) {
                Adapters.Adapter adapter = Adapters.ALL.get(tool);
                if (adapter == null) throw new IllegalArgumentException("Unknown tool " + PyFormat.repr(tool));
                Compat.Support support = Compat.evaluate(tool, target, env.hardware.os(), env.hardware.cpuVendor());
                ObjectNode check = checks.addObject();
                check.put("tool", tool).put("target", target.label()).put("expected", support.status())
                        .put("verified_in_matrix", support.verified()).put("observed", "not-run").put("session", "").put("detail", "");
                if (adapter.manualCapture()) {
                    check.put("observed", "manual").put("detail", "Guided capture: validate by hand (docs/DEVELOPING.md).");
                    continue;
                }
                if (support.status().equals("unsupported") && !includeUnsupported) {
                    check.put("observed", "skipped").put("detail", support.reason());
                    continue;
                }
                if (tool.equals("jmh") && !config.mode.equals("jmh")) {
                    check.put("observed", "skipped").put("detail", "JMH needs a benchmark JAR (--jmh JAR).");
                    continue;
                }
                String blocked = blockedBy(env, tool);
                if (blocked != null) {  // the machine's setting, not the tool, decides: not a result about the matrix
                    check.put("observed", "blocked").put("detail", blocked);
                    continue;
                }
                progress.accept("[validate] " + tool + " on " + target.label() + " ...");
                Session session;
                try {
                    List<String> runTools = target.backend.equals("java") || tool.equals("tornado-profiler") ? List.of(tool)
                            : adapter.wraps() ? List.of(tool) : List.of("tornado-profiler", tool);
                    session = runner.start(env, config, target, runTools, true);
                } catch (IllegalArgumentException e) {
                    check.put("observed", "fails").put("detail", String.valueOf(e.getMessage()));
                    continue;
                }
                check.put("session", session.id());
                JsonNode summary = session.summaries().path(tool);
                boolean own = false;
                for (JsonNode a : session.artifacts()) if (Json.text(a, "tool").equals(tool)) own = true;
                if (!session.status().equals(Session.COMPLETED) || !own) {
                    check.put("observed", "fails").put("detail", session.message().isEmpty() ? "no output produced" : session.message());
                } else if (DEVICE_LEVEL.contains(tool) && (!summary.path("kernels").isArray() || summary.path("kernels").isEmpty())) {
                    check.put("observed", "no-device-data").put("detail", String.join("; ", Json.strings(summary.path("notes"))));
                } else {
                    check.put("observed", "works");
                }
                progress.accept("[validate]   -> " + check.get("observed").asText());
            }
        }
        return report;
    }

    public static String toMarkdown(JsonNode report) {
        List<String> lines = new ArrayList<>(List.of("# TornadoVM Performance Toolkit — validation report", "", "Created: " + report.path("created").asText(), ""));
        report.path("machine").fields().forEachRemaining(e -> lines.add("- **" + e.getKey() + "**: " + e.getValue().asText()));
        lines.addAll(List.of("", "| Tool | Target | Matrix says | Observed | Matches | Detail |", "|---|---|---|---|---|---|"));
        for (JsonNode c : report.path("checks")) {
            Boolean match = agrees(c.path("expected").asText(), c.path("observed").asText());
            String detail = c.path("detail").asText().replace("|", "/");
            lines.add("| " + c.path("tool").asText() + " | " + c.path("target").asText() + " | " + c.path("expected").asText()
                    + (c.path("verified_in_matrix").asBoolean() ? "" : " (unverified)") + " | " + c.path("observed").asText() + " | "
                    + (match == null ? "❔" : match ? "✅" : "❌") + " | " + detail.substring(0, Math.min(160, detail.length())) + " |");
        }
        lines.addAll(List.of("", "Send this file (and validation-report.json) with the matrix update so rules can be marked "
                + "`verified = true` or corrected."));
        return String.join("\n", lines) + "\n";
    }

    /** Writes validation-report.json and validation-report.md; returns {json, md}. */
    public static Path[] writeReport(JsonNode report, Path folder) throws IOException {
        Files.createDirectories(folder);
        Path json = folder.resolve("validation-report.json"), md = folder.resolve("validation-report.md");
        Files.writeString(json, Json.pretty(report));
        Files.writeString(md, toMarkdown(report));
        return new Path[]{json, md};
    }
}
