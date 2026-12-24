// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Vendor profilers that launch the application (Nsight Systems, VTune, uProf, perf, rocprofv3), the guided capture
 * of the Radeon GPU Profiler, async-profiler and JMH results. The
 * command lines follow the vendors' documented CLIs; exports try the current report names first, then older ones.
 */
public final class VendorAdapters {
    private VendorAdapters() {}

    // -- helpers ---------------------------------------------------------------------------------------------------

    /** One CSV row: the header's columns in order (null for missing cells); extra cells are dropped, as csv.DictReader keys them under None. */
    public static List<Map<String, String>> readCsvRows(String text) {
        String[] lines = text.split("\\r?\\n", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (count(lines[i], ',') >= 2 && !lines[i].startsWith("#")) {
                start = i;
                break;
            }
        }
        List<Map<String, String>> rows = new ArrayList<>();
        if (start < 0) return rows;
        StringBuilder rest = new StringBuilder();
        for (int i = start; i < lines.length; i++) rest.append(lines[i]).append('\n');
        List<List<String>> records = parseCsv(rest.toString());
        if (records.isEmpty()) return rows;
        List<String> header = records.get(0);
        for (int r = 1; r < records.size(); r++) {
            List<String> rec = records.get(r);
            if (rec.isEmpty()) continue;  // blank lines are skipped
            Map<String, String> row = new LinkedHashMap<>();
            for (int c = 0; c < header.size(); c++) row.put(header.get(c), c < rec.size() ? rec.get(c) : null);
            rows.add(row);
        }
        return rows;
    }

    private static int count(String s, char ch) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ch) n++;
        return n;
    }

    /** RFC 4180 records as Python's csv module reads them (quotes, doubled quotes, newlines in quotes). */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> out = new ArrayList<>();
        List<String> rec = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false, any = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
                any = true;
            } else if (c == ',') {
                rec.add(cell.toString());
                cell.setLength(0);
                any = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                if (any || cell.length() > 0) rec.add(cell.toString());
                out.add(rec);
                rec = new ArrayList<>();
                cell.setLength(0);
                any = false;
            } else {
                cell.append(c);
                any = true;
            }
        }
        if (any || cell.length() > 0) {
            rec.add(cell.toString());
            out.add(rec);
        }
        return out;
    }

    /** The first present column, matching case-insensitively and ignoring unit suffixes. */
    public static String pick(Map<String, String> row, String... names) {
        Map<String, String> lowered = new LinkedHashMap<>();
        row.forEach((k, v) -> { if (k != null && !k.isEmpty()) lowered.put(k.toLowerCase().strip(), v); });
        for (String name : names) {
            name = name.toLowerCase();
            if (lowered.containsKey(name)) return lowered.get(name);
            for (Map.Entry<String, String> e : lowered.entrySet()) if (e.getKey().startsWith(name)) return e.getValue();
        }
        return "";
    }

    private static final Pattern PY_FLOAT = Pattern.compile("[+-]?(\\d[\\d_]*\\.?\\d*([eE][+-]?\\d+)?|\\.\\d+([eE][+-]?\\d+)?|nan|inf|infinity)",
            Pattern.CASE_INSENSITIVE);

    /** float(str(value).replace(",", "").replace("%", "").strip()), else the default. */
    public static double toFloat(String value, double dflt) {
        if (value == null) return dflt;
        String s = value.replace(",", "").replace("%", "").strip();
        if (!PY_FLOAT.matcher(s).matches()) return dflt;
        String lower = s.toLowerCase();
        if (lower.endsWith("nan")) return Double.NaN;
        if (lower.endsWith("inf") || lower.endsWith("infinity")) return lower.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        return Double.parseDouble(s.replace("_", ""));
    }

    static double toFloat(String value) { return toFloat(value, 0.0); }

    /** Kernels with name, total time and calls, plus every other numeric column as "metrics". */
    static ArrayNode kernelsFromRows(List<Map<String, String>> rows, String[] nameCols, String[] timeCols, String[] callsCols) {
        List<ObjectNode> kernels = new ArrayList<>();
        for (Map<String, String> row : rows) {
            String name = pick(row, nameCols);
            if (name == null || name.isEmpty()) continue;
            ObjectNode k = Json.object();
            k.put("name", name).put("time_ns", toFloat(pick(row, timeCols))).put("calls", (long) toFloat(pick(row, callsCols)));
            ObjectNode metrics = k.putObject("metrics");
            row.forEach((key, value) -> {
                if (key == null || key.isEmpty() || value == null || value.isEmpty()) return;
                double n = toFloat(value, Double.NaN);
                if (!Double.isNaN(n)) metrics.put(key.strip(), n);
            });
            kernels.add(k);
        }
        kernels.sort(Comparator.comparingDouble(k -> -k.get("time_ns").asDouble()));
        ArrayNode out = Json.array();
        kernels.forEach(out::add);
        return out;
    }

    static Command.Result runExport(List<String> cmd) {
        return Command.run(cmd, Duration.ofSeconds(600), null, null);
    }

    static String text(Path p) {
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Path.glob(pattern) in one folder, sorted. */
    static List<Path> glob(Path dir, String pattern) {
        if (!Files.isDirectory(dir)) return List.of();
        PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> m.matches(p.getFileName())).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Path.rglob(pattern), sorted. */
    static List<Path> rglob(Path dir, String pattern) {
        if (!Files.isDirectory(dir)) return List.of();
        PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> !p.equals(dir) && m.matches(p.getFileName())).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    static String toolPath(Adapters.Context ctx, String id, String fallback) {
        Tools.Status s = ctx.tools() == null ? null : ctx.tools().get(id);
        return s != null && s.path != null && !s.path.isEmpty() ? s.path : fallback;
    }

    static List<String> concat(List<String> head, List<String> tail) {
        List<String> out = new ArrayList<>(head);
        out.addAll(tail);
        return out;
    }

    private static JsonNode first(List<JsonNode> arts, Predicate<JsonNode> p) {
        return arts.stream().filter(p).findFirst().orElse(null);
    }

    private static boolean kind(JsonNode a, String k) { return Json.text(a, "kind").equals(k); }

    private static ObjectNode notes(String note) {
        ObjectNode o = Json.object();
        o.putArray("notes").add(note);
        return o;
    }

    // -- vendor profilers --------------------------------------------------------------------------------------------

    public static final Adapters.Adapter NSIGHT_SYSTEMS = new Adapters.Adapter() {
        public String id() { return "nsight-systems"; }

        public String name() { return "NVIDIA Nsight Systems"; }

        public boolean wraps() { return true; }

        public List<String> wrap(Adapters.Context ctx, List<String> command) {
            // CUDA kernels and copies are what the toolkit reads. OS runtime tracing (osrt) records every call of every JVM thread:
            // on an RTX 5080 it made nsys take 44 s instead of 7 s for one launch, and minutes more to export. Ask for it with the
            // trace option.
            // nsys for Windows has no osrt.
            String host = ctx.os().equals("windows") ? "none" : "osrt";
            String trace = ctx.target().backend.equals("ptx") || ctx.target().backend.equals("cuda") ? "cuda,nvtx" : host;
            // --wait=primary: stop when the JVM exits. The default (all) also waits for every process it started; a helper the JVM
            // or the GPU runtime leaves behind then keeps nsys waiting forever.
            return concat(List.of(toolPath(ctx, id(), "nsys"), "profile", "--force-overwrite=true", "--wait=primary", "-t", ctx.opt(id(), "trace", trace),
                    "-o", ctx.runDir().resolve("nsys").toString()), command);
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            List<Path> reps = glob(ctx.runDir(), "nsys*.nsys-rep");
            if (reps.isEmpty()) reps = glob(ctx.runDir(), "nsys*.qdrep");
            if (reps.isEmpty()) return List.of();
            Path rep = reps.get(0);
            List<ObjectNode> arts = new ArrayList<>(List.of(Adapters.artifact(id(), "report", ctx.rel(rep), "Nsight Systems report")));
            String nsys = toolPath(ctx, id(), "nsys");
            String[][] names = {{"cuda_gpu_kern_sum", "gpukernsum"}, {"cuda_gpu_mem_time_sum", "gpumemtimesum"}};
            // One call for both reports: converting the report to SQLite is the slow part (minutes for a long run), so it is
            // done once; older Nsight versions name the reports differently: a second call with those names reuses the SQLite file.
            // The report artifact records how long the export took (export_s; the hardware check limits it).
            long started = System.nanoTime();
            for (int column = 0; column < 2; column++) {
                List<String[]> missing = new ArrayList<>();
                for (String[] pair : names) {
                    boolean have = arts.stream().anyMatch(a -> Json.text(a, "label").equals(pair[0]));
                    if (!have) missing.add(pair);
                }
                if (missing.isEmpty()) break;
                List<String> cmd = new ArrayList<>(List.of(nsys, "stats", "--force-export=" + (column == 0 ? "true" : "false")));
                for (String[] pair : missing) cmd.addAll(List.of("--report", pair[column]));
                cmd.addAll(List.of("--format", "csv", "--output", ctx.runDir().resolve("nsys-stats").toString(), rep.toString()));
                runExport(cmd);
                for (String[] pair : missing) {
                    List<Path> found = glob(ctx.runDir(), "nsys-stats*" + pair[column] + "*.csv");
                    if (!found.isEmpty()) arts.add(Adapters.artifact(id(), "export", ctx.rel(found.get(0)), pair[0]));
                }
            }
            arts.get(0).put("export_s", Math.round((System.nanoTime() - started) / 1e8) / 10.0);
            return arts;
        }
    };

    static JsonNode nsightSummary(Path dir, List<JsonNode> arts) {
        ObjectNode out = Json.object();
        ArrayNode kernels = out.putArray("kernels");
        ObjectNode metrics = out.putObject("metrics");
        for (JsonNode art : arts) {
            if (!kind(art, "export")) continue;
            List<Map<String, String>> rows = readCsvRows(text(dir.resolve(Json.text(art, "path"))));
            if (Json.text(art, "label").equals("cuda_gpu_kern_sum")) {
                kernels.removeAll();
                kernels.addAll(kernelsFromRows(rows, new String[]{"name"}, new String[]{"total time"}, new String[]{"instances", "count"}));
            } else {
                for (Map<String, String> row : rows) metrics.put(pick(row, "operation", "name") + " (ns)", toFloat(pick(row, "total time")));
            }
        }
        if (kernels.isEmpty()) out.putArray("notes").add("No CUDA kernels in the report (OpenCL/CPU targets are not kernel-traced).");
        return out;
    }

    static String vtuneAnalysis(Adapters.Context ctx) {
        Target t = ctx.target();
        String dflt = t.deviceType.equals("gpu") && t.vendor.equals("intel") ? "gpu-hotspots" : "hotspots";
        return ctx.opt("vtune", "analysis", dflt);
    }

    public static final Adapters.Adapter VTUNE = new Adapters.Adapter() {
        public String id() { return "vtune"; }

        public String name() { return "Intel VTune Profiler"; }

        public boolean wraps() { return true; }

        public List<String> wrap(Adapters.Context ctx, List<String> command) {
            return concat(List.of(toolPath(ctx, id(), "vtune"), "-collect", vtuneAnalysis(ctx), "-r", ctx.runDir().resolve("vtune").toString(), "--"),
                    command);
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            Path result = ctx.runDir().resolve("vtune");
            if (!Files.isDirectory(result)) return List.of();
            List<ObjectNode> arts = new ArrayList<>(List.of(Adapters.artifact(id(), "report", ctx.rel(result), "VTune result")));
            String vtune = toolPath(ctx, id(), "vtune");
            Map<String, List<String>> exports = new LinkedHashMap<>();
            exports.put("hotspots", List.of("-report", "hotspots"));
            if (vtuneAnalysis(ctx).equals("gpu-hotspots")) exports.put("gpu", List.of("-report", "hotspots", "-group-by", "computing-task"));
            exports.forEach((label, args) -> {
                Path out = ctx.runDir().resolve("vtune-" + label + ".csv");
                runExport(concat(concat(List.of(vtune), args), List.of("-r", result.toString(), "-format", "csv", "-csv-delimiter", "comma",
                        "-report-output", out.toString())));
                if (Files.isRegularFile(out)) arts.add(Adapters.artifact(id(), "export", ctx.rel(out), label));
            });
            return arts;
        }
    };

    static JsonNode vtuneSummary(Path dir, List<JsonNode> arts) {
        ObjectNode out = Json.object();
        out.putArray("kernels");
        out.putArray("hot_methods");
        for (JsonNode art : arts) {
            if (!kind(art, "export")) continue;
            List<Map<String, String>> rows = readCsvRows(text(dir.resolve(Json.text(art, "path"))));
            if (Json.text(art, "label").equals("gpu")) {
                ArrayNode k = kernelsFromRows(rows, new String[]{"computing task"},
                        new String[]{"computing task:total time", "total time", "gpu time"}, new String[]{"computing task:instance count", "instance count"});
                k.forEach(x -> ((ObjectNode) x).put("time_ns", x.get("time_ns").asDouble() * 1e9));
                out.set("kernels", k);
            } else {
                double total = 0;
                for (Map<String, String> r : rows) total += toFloat(pick(r, "cpu time"));
                if (total == 0) total = 1;
                ArrayNode hot = Json.array();
                for (Map<String, String> r : rows.subList(0, Math.min(25, rows.size()))) {
                    double t = toFloat(pick(r, "cpu time"));
                    hot.addObject().put("method", pick(r, "function")).put("seconds", t).put("share", t / total);
                }
                out.set("hot_methods", hot);
            }
        }
        return out;
    }

    public static final Adapters.Adapter UPROF = new Adapters.Adapter() {
        public String id() { return "uprof"; }

        public String name() { return "AMD uProf"; }

        public boolean wraps() { return true; }

        public List<String> wrap(Adapters.Context ctx, List<String> command) {
            return concat(List.of(toolPath(ctx, id(), "AMDuProfCLI"), "collect", "--config", ctx.opt(id(), "config", "tbp"), "-o",
                    ctx.runDir().resolve("uprof").toString()), command);
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            Path base = ctx.runDir().resolve("uprof");
            List<Path> sessions = glob(base, "*").stream().filter(Files::isDirectory).toList();
            if (sessions.isEmpty()) return List.of();
            Path session = sessions.get(sessions.size() - 1);
            List<ObjectNode> arts = new ArrayList<>(List.of(Adapters.artifact(id(), "report", ctx.rel(session), "uProf session")));
            runExport(List.of(toolPath(ctx, id(), "AMDuProfCLI"), "report", "-i", session.toString()));
            List<Path> reports = rglob(session, "report.csv");
            if (!reports.isEmpty()) arts.add(Adapters.artifact(id(), "export", ctx.rel(reports.get(0)), "report"));
            return arts;
        }
    };

    static JsonNode uprofSummary(Path dir, List<JsonNode> arts) {
        JsonNode art = first(arts, a -> kind(a, "export"));
        if (art == null) return notes("uProf report not generated.");
        String[] lines = text(dir.resolve(Json.text(art, "path"))).split("\\r?\\n", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].toUpperCase().startsWith("FUNCTION")) {
                start = i;
                break;
            }
        }
        if (start < 0) return notes("No hot-function table in the uProf report.");
        List<String> block = new ArrayList<>();
        for (int i = start; i < lines.length; i++) {
            if (lines[i].strip().isEmpty()) break;
            block.add(lines[i]);
        }
        List<Map<String, String>> rows = readCsvRows(String.join("\n", block));
        List<ObjectNode> hot = new ArrayList<>();
        double total = 0;
        for (Map<String, String> r : rows.subList(0, Math.min(25, rows.size()))) {
            List<String> values = new ArrayList<>(r.values());
            double samples = r.size() > 1 ? toFloat(values.get(1)) : 0;
            hot.add(Json.object().put("method", pick(r, "function")).put("samples", samples));
            total += samples;
        }
        if (total == 0) total = 1;
        ObjectNode out = Json.object();
        ArrayNode h = out.putArray("hot_methods");
        for (ObjectNode x : hot) h.add(x.put("share", x.get("samples").asDouble() / total));
        return out;
    }

    public static final Adapters.Adapter PERF = new Adapters.Adapter() {
        public String id() { return "perf"; }

        public String name() { return "Linux perf"; }

        public boolean wraps() { return true; }

        public List<String> jvmOptions(Adapters.Context ctx) {
            // Frame pointers for Java stacks and a perf map so JIT-compiled methods get names.
            return List.of("-XX:+PreserveFramePointer", "-XX:+UnlockDiagnosticVMOptions", "-XX:+DumpPerfMapAtExit");
        }

        public List<String> wrap(Adapters.Context ctx, List<String> command) {
            return concat(List.of(toolPath(ctx, id(), "perf"), "record", "-g", "-o", ctx.runDir().resolve("perf.data").toString(), "--"), command);
        }

        public List<ObjectNode> collect(Adapters.Context ctx) throws IOException {
            Path data = ctx.runDir().resolve("perf.data");
            if (!Files.isRegularFile(data)) return List.of();
            Command.Result r = runExport(List.of(toolPath(ctx, id(), "perf"), "report", "-i", data.toString(), "--stdio", "--no-children",
                    "--sort", "symbol"));
            Path report = ctx.runDir().resolve("perf-report.txt");
            Files.writeString(report, r.stdout());
            return List.of(Adapters.artifact(id(), "report", ctx.rel(data), "perf.data"), Adapters.artifact(id(), "export", ctx.rel(report), "perf report"));
        }
    };

    /** Overhead and symbol; newer perf versions append the columns IPC and [IPC Coverage] ("-      -" without branch records). */
    static final Pattern PERF_LINE = Pattern.compile("\\s*(\\d+(?:\\.\\d+)?)%\\s+\\[[.k]\\]\\s+(.+?)(?:\\s+-\\s+-|\\s+[\\d.]+\\s+\\[\\s*[\\d.]+%\\])?\\s*$");

    static JsonNode perfSummary(Path dir, List<JsonNode> arts) {
        JsonNode art = first(arts, a -> kind(a, "export"));
        ObjectNode out = Json.object();
        if (art == null) return out;
        ArrayNode hot = out.putArray("hot_methods");
        for (String line : text(dir.resolve(Json.text(art, "path"))).split("\\r?\\n|\\r")) {
            Matcher m = PERF_LINE.matcher(line);
            if (m.matches() && hot.size() < 25) hot.addObject().put("method", m.group(2).strip()).put("share", Double.parseDouble(m.group(1)) / 100);
        }
        return out;
    }

    public static final Adapters.Adapter ROCPROF = new Adapters.Adapter() {
        public String id() { return "rocprofv3"; }

        public String name() { return "AMD rocprofv3"; }

        public boolean wraps() { return true; }

        public List<String> wrap(Adapters.Context ctx, List<String> command) {
            return concat(List.of(toolPath(ctx, id(), "rocprofv3"), "--kernel-trace", "--stats", "--output-format", "csv", "-d",
                    ctx.runDir().resolve("rocprof").toString(), "-o", "run", "--"), command);
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            Path base = ctx.runDir().resolve("rocprof");
            List<ObjectNode> arts = new ArrayList<>();
            if (!Files.isDirectory(base)) return arts;
            arts.add(Adapters.artifact(id(), "report", ctx.rel(base), "rocprofv3 output"));
            List<Path> stats = rglob(base, "*kernel_stats.csv");
            if (!stats.isEmpty()) arts.add(Adapters.artifact(id(), "export", ctx.rel(stats.get(0)), "kernel_stats"));
            return arts;
        }
    };

    static JsonNode rocprofSummary(Path dir, List<JsonNode> arts) {
        JsonNode art = first(arts, a -> kind(a, "export"));
        if (art == null) return notes("No kernel statistics (is the OpenCL runtime ROCm-based?).");
        ObjectNode out = Json.object();
        out.set("kernels", kernelsFromRows(readCsvRows(text(dir.resolve(Json.text(art, "path")))), new String[]{"name", "kernel_name"},
                new String[]{"totaldurationns", "total_duration"}, new String[]{"calls"}));
        return out;
    }

    /** Guided capture: the user triggers the capture in the Radeon Developer Panel during the run. */
    public static final Adapters.Adapter RGP = new Adapters.Adapter() {
        public String id() { return "rgp"; }

        public String name() { return "AMD Radeon GPU Profiler"; }

        public boolean manualCapture() { return true; }

        public List<String> instructions(Adapters.Context ctx) {
            return List.of("Start the Radeon Developer Panel (button below) and connect to the local machine.",
                    "Enable profiling for the Java process when it appears in the panel.",
                    "Start the run here, then press 'Capture profile' in the panel while kernels execute.",
                    "When the run ends, import the .rgp file into this session (Import artifact).");
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            return glob(ctx.runDir(), "*.rgp").stream().map(p -> Adapters.artifact(id(), "report", ctx.rel(p), "RGP capture")).toList();
        }
    };

    static JsonNode rgpSummary(Path dir, List<JsonNode> arts) {
        long captures = arts.stream().filter(a -> kind(a, "report")).count();
        return notes(captures + " RGP capture(s); open them in Radeon GPU Profiler for analysis.");
    }

    // -- JVM tools ---------------------------------------------------------------------------------------------------

    /** async-profiler collapsed stacks ("frame;frame;leaf count"): leaf (self) time per method. */
    public static ObjectNode summarizeCollapsed(String text, int top) {
        Map<String, Long> leaves = new LinkedHashMap<>();
        for (String line : text.split("\\r?\\n|\\r")) {
            int sp = line.lastIndexOf(' ');
            String stack = sp < 0 ? "" : line.substring(0, sp), count = sp < 0 ? line : line.substring(sp + 1);
            if (!stack.isEmpty() && !count.isEmpty() && count.chars().allMatch(Character::isDigit)) {
                leaves.merge(stack.substring(stack.lastIndexOf(';') + 1), Long.parseLong(count), Long::sum);
            }
        }
        long sum = leaves.values().stream().mapToLong(Long::longValue).sum();
        double total = sum == 0 ? 1 : sum;
        ObjectNode out = Json.object();
        ArrayNode hot = out.putArray("hot_methods");
        leaves.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(top)
                .forEach(e -> hot.addObject().put("method", e.getKey()).put("samples", e.getValue()).put("share", e.getValue() / total));
        out.putObject("metrics").put("samples", sum);
        return out;
    }

    static String asyncProfilerLib(Adapters.Context ctx) {
        Tools.Status s = ctx.tools() == null ? null : ctx.tools().get("async-profiler");
        if (s != null) for (String note : s.notes) if (note.startsWith("agent: ")) return note.substring("agent: ".length());
        return "";
    }

    public static final Adapters.Adapter ASYNC_PROFILER = new Adapters.Adapter() {
        public String id() { return "async-profiler"; }

        public String name() { return "async-profiler"; }

        public List<String> jvmOptions(Adapters.Context ctx) {
            String lib = asyncProfilerLib(ctx);
            if (lib.isEmpty()) return List.of();
            String event = ctx.opt(id(), "event", "cpu");
            Path out = ctx.runDir().resolve("async-profiler.collapsed");
            return List.of("-agentpath:" + lib + "=start,event=" + event + ",collapsed,file=" + out, "-XX:+UnlockDiagnosticVMOptions",
                    "-XX:+DebugNonSafepoints");
        }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            Path out = ctx.runDir().resolve("async-profiler.collapsed");
            return Files.isRegularFile(out) ? List.of(Adapters.artifact(id(), "flamegraph", ctx.rel(out), "Collapsed stacks")) : List.of();
        }
    };

    static JsonNode asyncProfilerSummary(Path dir, List<JsonNode> arts) {
        JsonNode art = first(arts, a -> kind(a, "flamegraph"));
        if (art == null) return notes("async-profiler wrote no output (check that the agent library loaded).");
        return summarizeCollapsed(text(dir.resolve(Json.text(art, "path"))), 25);
    }

    /** Results of a JMH benchmark run (mode "jmh"): score, error and unit per benchmark. */
    public static final Adapters.Adapter JMH = new Adapters.Adapter() {
        public String id() { return "jmh"; }

        public String name() { return "JMH results"; }

        public List<ObjectNode> collect(Adapters.Context ctx) {
            Path p = ctx.runDir().resolve("jmh.json");
            return Files.isRegularFile(p) ? List.of(Adapters.artifact(id(), "report", ctx.rel(p), "JMH results")) : List.of();
        }
    };

    public static ObjectNode summarizeJmh(JsonNode data) {
        ObjectNode out = Json.object();
        ArrayNode benchmarks = out.putArray("benchmarks");
        for (JsonNode b : data) {
            JsonNode metric = b.path("primaryMetric");
            ObjectNode o = benchmarks.addObject();
            o.put("benchmark", b.path("benchmark").asText("")).put("mode", b.path("mode").asText(""));
            o.set("params", b.has("params") ? b.get("params") : Json.object());
            o.set("score", metric.has("score") ? metric.get("score") : Json.MAPPER.nullNode());
            o.set("error", metric.has("scoreError") ? metric.get("scoreError") : Json.MAPPER.nullNode());
            o.put("unit", metric.path("scoreUnit").asText(""));
            o.set("forks", b.has("forks") ? b.get("forks") : Json.MAPPER.nullNode());
            o.set("threads", b.has("threads") ? b.get("threads") : Json.MAPPER.nullNode());
        }
        out.putObject("metrics").put("benchmarks", benchmarks.size());
        return out;
    }

    static JsonNode jmhSummary(Path dir, List<JsonNode> arts) {
        JsonNode art = first(arts, a -> kind(a, "report"));
        if (art == null) return notes("JMH wrote no results (check the benchmark pattern and the output log).");
        try {
            return summarizeJmh(Json.read(dir.resolve(Json.text(art, "path"))));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static final List<Adapters.Adapter> ALL = List.of(ASYNC_PROFILER, JMH, NSIGHT_SYSTEMS, VTUNE, UPROF, PERF, ROCPROF, RGP);

    static void register(Map<String, Adapters.Adapter> adapters) {
        for (Adapters.Adapter a : ALL) adapters.put(a.id(), a);
        SessionStore.SUMMARIZERS.putIfAbsent("nsight-systems", VendorAdapters::nsightSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("vtune", VendorAdapters::vtuneSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("uprof", VendorAdapters::uprofSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("perf", VendorAdapters::perfSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("rocprofv3", VendorAdapters::rocprofSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("rgp", VendorAdapters::rgpSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("async-profiler", VendorAdapters::asyncProfilerSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("jmh", VendorAdapters::jmhSummary);
    }
}
