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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * The hardware check: one command that runs the real tools on this machine and writes a report (hwcheck-report.json and
 * .md). It is run per release on the machines that have the GPUs (docs/DEVELOPING.md); the tests run it against the
 * stand-in tools. Each check passes, fails, is skipped (with the reason), or is manual (with what to do).
 */
public final class HwCheck {
    private HwCheck() {}

    public static final int VERSION = 1;
    /** Vendor kernel times must agree with TornadoVM's profiler within this fraction (per call). */
    public static final double KERNEL_TOLERANCE = 0.05;
    /** Vendor tools whose kernel times are compared with TornadoVM's. */
    static final List<String> KERNEL_TOOLS = ToolInfo.ids(ToolInfo::crossCheck);
    /** Nsight Systems must export its report within this many seconds (osrt tracing once made it take minutes). */
    public static final double EXPORT_LIMIT_S = 30;

    /** The checks, in the order they run; {@code matrix} runs every allowed tool/target pair and takes longest. */
    public static final Map<String, String> CHECKS = new LinkedHashMap<>();
    static {
        CHECKS.put("devices", "Devices and tools");
        CHECKS.put("kernel-times", "Vendor kernel times agree with TornadoVM's");
        CHECKS.put("gpu-state", "GPU state: sampled, and the same in two runs");
        CHECKS.put("concurrent", "Two devices at once: each run records the other");
        CHECKS.put("matrix", "Every tool/target pair the matrix allows");
        CHECKS.put("install", "Install and upgrade");
        CHECKS.put("metal", "Metal: kernels and advice");
    }

    public record Options(List<String> checks, List<String> expect, RunConfig app, boolean includeUnsupported) {}

    public static ObjectNode run(Environment env, SessionStore store, Options o, Consumer<String> progress) throws IOException {
        RunConfig app = o.app() == null ? Validation.defaultApp() : o.app();
        List<String> wanted = o.checks() == null || o.checks().isEmpty() ? List.copyOf(CHECKS.keySet()) : o.checks();
        for (String c : wanted) if (!CHECKS.containsKey(c)) throw new IllegalArgumentException("Unknown check " + PyFormat.repr(c));
        ObjectNode report = Json.object();
        report.put("hwcheck", VERSION);
        report.put("created", OffsetDateTime.now(ZoneOffset.UTC).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME).replace("Z", "+00:00"));
        report.set("machine", machine(env));
        ArrayNode checks = report.putArray("checks");
        Runner runner = new Runner(store);
        for (String id : CHECKS.keySet()) {
            if (!wanted.contains(id)) continue;
            progress.accept("[hwcheck] " + CHECKS.get(id) + " ...");
            ObjectNode c = check(id);
            switch (id) {
                case "devices" -> devices(env, o.expect(), c);
                case "kernel-times" -> kernelTimes(env, runner, app, c);
                case "gpu-state" -> gpuState(env, runner, app, c);
                case "concurrent" -> concurrent(env, runner, app, c);
                case "matrix" -> matrix(env, store, app, o.includeUnsupported(), c, progress);
                case "install" -> manual(c, "Install the new package over the previous release (.deb: `sudo apt install ./tornado-perf_*.deb`; "
                        + "it must upgrade, not conflict), run `tornado-perf system` and start the window (`tornadovm-perf-toolkit`); "
                        + "on macOS and Windows unpack the archive, or use Homebrew or Scoop, and do the same.");
                case "metal" -> {
                    if (env.targets().stream().noneMatch(t -> t.backend.equals("metal"))) skip(c, "No Metal target on this machine.");
                    else manual(c, "Profile examples/matmul on the Metal target with goal kernels (tornado-perf --json run --target metal:0:0 "
                            + "--goal kernels -- examples/matmul/MatMul.java 4096 20): the kernel-bound finding must show local memory "
                            + "and matrix units as recorded (false for this kernel) and point to KernelContext tiling, then simdgroup "
                            + "matrix operations.");
                }
                default -> throw new IllegalStateException(id);
            }
            progress.accept("[hwcheck]   -> " + c.get("status").asText() + (c.path("detail").asText().isEmpty() ? "" : ": " + c.get("detail").asText()));
            checks.add(c);
        }
        ObjectNode counts = report.putObject("counts");
        for (String s : List.of("pass", "fail", "skip", "manual")) counts.put(s, 0);
        for (JsonNode c : checks) counts.put(c.get("status").asText(), counts.get(c.get("status").asText()).asInt() + 1);
        report.put("passed", counts.get("fail").asInt() == 0);
        return report;
    }

    static ObjectNode machine(Environment env) {
        ObjectNode m = Json.object();
        List<String> gpus = env.hardware.gpus().stream().map(Probes.Gpu::name).toList();
        m.put("os", env.hardware.os() + " " + env.hardware.osRelease()).put("arch", env.hardware.arch()).put("cpu", env.hardware.cpuModel())
                .put("gpus", gpus.isEmpty() ? "none" : String.join(", ", gpus))
                .put("tornadovm", env.tornado.version + " (" + String.join(", ", env.tornado.backends) + ")")
                .put("jdk", env.jdk.vendor() + " " + env.jdk.version()).put("lock_scope", MeasureLock.lockScope());
        return m;
    }

    static ObjectNode check(String id) {
        ObjectNode c = Json.object();
        c.put("id", id).put("title", CHECKS.get(id)).put("status", "pass").put("detail", "");
        c.putArray("sessions");
        c.putObject("data");
        return c;
    }

    static void fail(ObjectNode c, String detail) { c.put("status", "fail").put("detail", detail); }
    static void skip(ObjectNode c, String detail) { c.put("status", "skip").put("detail", detail); }
    static void manual(ObjectNode c, String detail) { c.put("status", "manual").put("detail", detail); }

    static List<Target> devices(Environment env) {
        return env.targets().stream().filter(t -> !t.backend.equals("java")).toList();
    }

    /** Pass when TornadoVM lists at least one device, and every expected backend (e.g. cuda, hip) is among them. */
    static void devices(Environment env, List<String> expect, ObjectNode c) {
        ObjectNode data = (ObjectNode) c.get("data");
        ArrayNode targets = data.putArray("targets");
        devices(env).forEach(t -> targets.add(t.key() + " " + t.name));
        ArrayNode tools = data.putArray("tools");
        env.tools.values().forEach(t -> { if (t.installed) tools.add((t.id + " " + t.version).strip()); });
        if (targets.isEmpty()) {
            fail(c, "TornadoVM lists no device" + (env.tornado.found ? "." : " (TornadoVM not found)."));
            return;
        }
        List<String> missing = new ArrayList<>();
        for (String b : expect == null ? List.<String>of() : expect) {
            if (devices(env).stream().noneMatch(t -> t.backend.equals(b.toLowerCase(Locale.ROOT)))) missing.add(b);
        }
        if (!missing.isEmpty()) fail(c, "Expected backends not found: " + String.join(", ", missing) + ".");
        else c.put("detail", targets.size() + " device(s), " + tools.size() + " tool(s) installed.");
    }

    /**
     * Per task, the vendor tool's mean kernel time per call against TornadoVM's (its kernel time over its executions).
     * Returns the comparison rows; {@code ok} is false when a task is off by more than the tolerance.
     */
    static ArrayNode compareKernelTimes(Session s, String tool) {
        ArrayNode rows = Json.array();
        int executions = s.summaries().path("tornado-profiler").path("executions").asInt(0);
        ObjectNode corr = Correlation.correlate(s);
        for (JsonNode r : corr.path("rows")) {
            double calls = 0, vendorNs = 0;
            for (JsonNode k : r.path("device_kernels")) {
                if (!k.path("tool").asText().equals(tool)) continue;
                vendorNs += k.path("time_ns").asDouble();
                calls += k.path("calls").asDouble(0);
            }
            if (calls == 0 || executions == 0) continue;
            double tornadoPerCall = r.path("tornado_kernel_ns").asDouble() / executions, vendorPerCall = vendorNs / calls;
            double diff = tornadoPerCall == 0 ? 1 : Math.abs(vendorPerCall - tornadoPerCall) / tornadoPerCall;
            ObjectNode row = rows.addObject();
            row.put("task", r.path("task").asText()).put("tornado_ns_per_call", tornadoPerCall).put("vendor_ns_per_call", vendorPerCall)
                    .put("difference", Math.round(diff * 10000) / 10000.0).put("ok", diff <= KERNEL_TOLERANCE);
        }
        return rows;
    }

    static void kernelTimes(Environment env, Runner runner, RunConfig app, ObjectNode c) {
        ArrayNode runs = ((ObjectNode) c.get("data")).putArray("runs");
        List<String> problems = new ArrayList<>();
        for (Target t : devices(env)) {
            for (String tool : KERNEL_TOOLS) {
                Tools.Status st = env.tools.get(tool);
                if (st == null || !st.installed) continue;
                if (!Compat.evaluate(tool, t, env.hardware.os(), env.hardware.cpuVendor()).status().equals("supported")) continue;
                ObjectNode run = runs.addObject();
                run.put("tool", tool).put("target", t.key());
                Session s;
                try {
                    s = runner.start(env, app, t, List.of("tornado-profiler", tool), true);
                } catch (IllegalArgumentException | IOException e) {
                    run.put("error", String.valueOf(e.getMessage()));
                    problems.add(tool + " on " + t.key() + ": " + e.getMessage());
                    continue;
                }
                ((ArrayNode) c.get("sessions")).add(s.id());
                run.put("session", s.id());
                if (!s.status().equals(Session.COMPLETED)) {
                    run.put("error", s.message());
                    problems.add(tool + " on " + t.key() + ": the run " + s.status() + (s.message().isEmpty() ? "" : " (" + s.message() + ")"));
                    continue;
                }
                ArrayNode rows = compareKernelTimes(s, tool);
                run.set("tasks", rows);
                for (JsonNode a : s.artifacts()) {
                    if (!Json.text(a, "tool").equals(tool) || !a.has("export_s")) continue;
                    double export = a.get("export_s").asDouble();
                    run.put("export_s", export);
                    if (export > EXPORT_LIMIT_S) {
                        problems.add(String.format(Locale.ROOT, "%s on %s: the export took %.1f s (limit %.0f s)", tool, t.key(), export, EXPORT_LIMIT_S));
                    }
                }
                if (rows.isEmpty()) problems.add(tool + " on " + t.key() + ": no kernel matched TornadoVM's tasks");
                for (JsonNode r : rows) {
                    if (!r.get("ok").asBoolean()) {
                        problems.add(String.format(Locale.ROOT, "%s on %s: %s %.1f%% off (%.0f vs %.0f ns per call)", tool, t.key(),
                                r.get("task").asText(), r.get("difference").asDouble() * 100, r.get("vendor_ns_per_call").asDouble(),
                                r.get("tornado_ns_per_call").asDouble()));
                    }
                }
            }
        }
        if (runs.isEmpty()) skip(c, "No device with a vendor kernel tool (" + String.join(", ", KERNEL_TOOLS) + ") installed and supported.");
        else if (!problems.isEmpty()) fail(c, String.join("; ", problems));
        else c.put("detail", runs.size() + " run(s) within " + Math.round(KERNEL_TOLERANCE * 100) + "% per call.");
    }

    /**
     * Two runs on the first NVIDIA GPU: each must have GPU samples (taken while it ran), and the two must have worked in the same
     * state, so diff raises no GPU note between runs that only differ by chance.
     */
    static void gpuState(Environment env, Runner runner, RunConfig app, ObjectNode c) {
        List<Target> nvidia = devices(env).stream().filter(t -> t.deviceType.equals("gpu") && GpuState.isNvidia(t.toJson())).toList();
        Target gpu = nvidia.stream().filter(t -> List.of("ptx", "cuda").contains(t.backend)).findFirst()
                .orElse(nvidia.isEmpty() ? null : nvidia.get(0));  // CUDA's own backends first
        if (gpu == null) {
            skip(c, "No NVIDIA GPU.");
            return;
        }
        ArrayNode runs = ((ObjectNode) c.get("data")).putArray("runs");
        List<JsonNode> states = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Session s;
            try {
                s = runner.start(env, app, gpu, List.of("tornado-profiler"), true);
            } catch (IllegalArgumentException | IOException e) {
                fail(c, "The run on " + gpu.key() + " failed to start: " + e.getMessage());
                return;
            }
            ((ArrayNode) c.get("sessions")).add(s.id());
            JsonNode environment = s.json().path("environment");
            ObjectNode cond = GpuState.condition(environment);
            int samples = environment.path("gpu").path("sampled").path("samples").asInt(0);
            ObjectNode run = runs.addObject();
            run.put("session", s.id()).put("status", s.status()).put("samples", samples);
            if (cond != null) {
                run.set("state", cond);
                run.put("described", GpuState.describe(cond));
            }
            if (!s.status().equals(Session.COMPLETED)) {
                fail(c, "The run on " + gpu.key() + " " + s.status() + (s.message().isEmpty() ? "." : ": " + s.message()));
                return;
            }
            if (cond == null) {
                skip(c, "nvidia-smi gave no GPU state for " + gpu.key() + ".");
                return;
            }
            if (samples == 0) {
                fail(c, "No GPU samples were taken during the run on " + gpu.key() + ".");
                return;
            }
            if (cond.path("busy_s").asDouble(0) < GpuState.THROTTLED_S) {
                fail(c, "The GPU was not seen busy during the run on " + gpu.key() + " (" + samples + " samples, "
                        + PyFormat.fixed(environment.path("gpu").path("sampled").path("interval_s").asDouble(), 1)
                        + " s apart): give a program that keeps the GPU busy for a few seconds, e.g. -- examples/matmul/MatMul.java 4096 20.");
                return;
            }
            states.add(cond);
        }
        if (GpuState.statesDiffer(states.get(0), states.get(1))) {
            fail(c, "Two runs of the same program on " + gpu.key() + " worked in different states: " + GpuState.describe(states.get(0))
                    + " against " + GpuState.describe(states.get(1)) + ".");
        } else {
            c.put("detail", gpu.key() + ": " + GpuState.describe(states.get(0)) + "; the same in both runs.");
        }
    }

    /** Two runs on two devices at the same time: each must record the other (per-device locks). */
    static void concurrent(Environment env, Runner runner, RunConfig app, ObjectNode c) {
        if (!MeasureLock.lockScope().equals("device")) {
            skip(c, "Measurements take the machine-wide lock; set TORNADO_PERF_LOCK_SCOPE=device to check two devices at once.");
            return;
        }
        List<Target> gpus = new ArrayList<>();
        for (Target t : devices(env)) {
            if (t.deviceType.equals("gpu") && gpus.stream().noneMatch(g -> g.vendor.equals(t.vendor))) gpus.add(t);
        }
        if (gpus.size() < 2) {
            skip(c, "Needs GPUs of two vendors (found " + gpus.size() + ").");
            return;
        }
        List<Target> pair = gpus.subList(0, 2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Session> sessions = new ArrayList<>();
        try {
            List<Future<Session>> futures = new ArrayList<>();
            for (Target t : pair) futures.add(pool.submit(() -> runner.start(env, app, t, List.of("tornado-profiler"), true)));
            for (Future<Session> f : futures) sessions.add(f.get());
        } catch (Exception e) {
            fail(c, "A run failed to start: " + e.getMessage());
            return;
        } finally {
            pool.shutdownNow();
        }
        List<String> problems = new ArrayList<>();
        ArrayNode runs = ((ObjectNode) c.get("data")).putArray("runs");
        for (int i = 0; i < 2; i++) {
            Session s = sessions.get(i), other = sessions.get(1 - i);
            ((ArrayNode) c.get("sessions")).add(s.id());
            boolean sees = false;
            for (JsonNode k : s.json().path("environment").path("concurrent")) {
                if (k.path("session").asText().equals(other.id())) sees = true;
            }
            runs.addObject().put("target", pair.get(i).key()).put("session", s.id()).put("status", s.status()).put("records_other", sees);
            if (!s.status().equals(Session.COMPLETED)) problems.add(pair.get(i).key() + ": the run " + s.status());
            else if (!sees) problems.add(pair.get(i).key() + " did not record the run on " + pair.get(1 - i).key());
        }
        if (!problems.isEmpty()) fail(c, String.join("; ", problems));
        else c.put("detail", pair.get(0).key() + " and " + pair.get(1).key() + " each recorded the other.");
    }

    /** The validation pass: pass when no observed result contradicts the matrix. */
    static void matrix(Environment env, SessionStore store, RunConfig app, boolean includeUnsupported, ObjectNode c,
                       Consumer<String> progress) throws IOException {
        ObjectNode v = Validation.validate(env, store, app, null, includeUnsupported, progress);
        int agree = 0, disagree = 0, other = 0;
        List<String> wrong = new ArrayList<>();
        java.util.Set<String> blocked = new java.util.TreeSet<>();
        for (JsonNode k : v.path("checks")) {
            if (k.path("observed").asText().equals("blocked")) blocked.add(k.path("tool").asText() + ": " + k.path("detail").asText());
            if (!k.path("session").asText().isEmpty()) ((ArrayNode) c.get("sessions")).add(k.path("session").asText());
            Boolean a = Validation.agrees(k.path("expected").asText(), k.path("observed").asText());
            if (a == null) other++;
            else if (a) agree++;
            else {
                disagree++;
                wrong.add(k.path("tool").asText() + " on " + k.path("target").asText() + ": matrix " + k.path("expected").asText()
                        + ", observed " + k.path("observed").asText());
            }
        }
        ((ObjectNode) c.get("data")).set("checks", v.path("checks"));
        String counts = agree + " agree, " + disagree + " disagree, " + other + " not compared"
                + (blocked.isEmpty() ? "" : " (blocked by this machine: " + String.join("; ", blocked) + ")");
        if (agree + disagree == 0) skip(c, "Nothing to compare (" + counts + ").");
        else if (disagree > 0) fail(c, counts + ": " + String.join("; ", wrong));
        else c.put("detail", counts + ".");
    }

    public static String toMarkdown(JsonNode report) {
        List<String> lines = new ArrayList<>(List.of("# TornadoVM Performance Toolkit: hardware check", "",
                "Created: " + report.path("created").asText() + ". Result: **" + (report.path("passed").asBoolean() ? "passed" : "failed") + "**.", ""));
        report.path("machine").fields().forEachRemaining(e -> lines.add("- **" + e.getKey() + "**: " + e.getValue().asText()));
        lines.addAll(List.of("", "| Check | Result | Detail |", "|---|---|---|"));
        for (JsonNode c : report.path("checks")) {
            lines.add("| " + c.path("title").asText() + " | " + c.path("status").asText() + " | "
                    + c.path("detail").asText().replace("|", "/").replace("\n", " ") + " |");
        }
        for (JsonNode c : report.path("checks")) {
            JsonNode runs = c.path("data").path("runs");
            if (!c.path("id").asText().equals("kernel-times") || runs.isEmpty()) continue;
            lines.addAll(List.of("", "## Kernel times per call", "", "| Tool | Target | Task | TornadoVM (ns) | Vendor tool (ns) | Difference |",
                    "|---|---|---|---|---|---|"));
            for (JsonNode r : runs) {
                for (JsonNode t : r.path("tasks")) {
                    lines.add(String.format(Locale.ROOT, "| %s | %s | %s | %.0f | %.0f | %.1f%% |", r.path("tool").asText(), r.path("target").asText(),
                            t.path("task").asText(), t.path("tornado_ns_per_call").asDouble(), t.path("vendor_ns_per_call").asDouble(),
                            t.path("difference").asDouble() * 100));
                }
            }
        }
        lines.addAll(List.of("", "Attach this file and hwcheck-report.json to the release; a failed check names what to look at."));
        return String.join("\n", lines) + "\n";
    }

    /** Writes hwcheck-report.json and hwcheck-report.md; returns {json, md}. */
    public static Path[] writeReport(JsonNode report, Path folder) throws IOException {
        Files.createDirectories(folder);
        Path json = folder.resolve("hwcheck-report.json"), md = folder.resolve("hwcheck-report.md");
        Files.writeString(json, Json.pretty(report));
        Files.writeString(md, toMarkdown(report));
        return new Path[]{json, md};
    }
}
