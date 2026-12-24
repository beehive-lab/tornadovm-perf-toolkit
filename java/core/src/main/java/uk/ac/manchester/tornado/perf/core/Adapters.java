// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import uk.ac.manchester.tornado.perf.viz.TornadoViz;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The data sources of a run: what each adds to the launch (TornadoVM flags, JVM options) and what
 * it collects afterwards: TornadoVM profiler, bytecode log, generated kernels, JFR here; vendor profilers,
 * async-profiler and JMH results in {@link VendorAdapters}.
 */
public final class Adapters {
    private Adapters() {}

    /** One launch of a run: its folder inside the session and the target. */
    public record Context(Path sessionDir, Path runDir, Target target, String os, Map<String, Tools.Status> tools,
                          String javaHome, String jfrTool, ObjectNode options) {
        public String rel(Path p) { return sessionDir.relativize(p).toString().replace('\\', '/'); }

        String opt(String tool, String key, String fallback) { return options.path(tool).path(key).asText(fallback); }
    }

    public interface Adapter {
        String id();

        String name();

        default boolean wraps() { return false; }

        /** Capture is triggered by the user in the vendor tool. */
        default boolean manualCapture() { return false; }

        /** A command prefix: vendor profilers that launch the application themselves. */
        default List<String> wrap(Context ctx, List<String> command) { return command; }

        /** Shown before a manual capture. */
        default List<String> instructions(Context ctx) { return List.of(); }

        default List<String> tornadoFlags(Context ctx) { return List.of(); }

        default List<String> jvmOptions(Context ctx) { return List.of(); }

        default Map<String, String> env(Context ctx) { return Map.of(); }

        /** Artifacts written by this launch: {tool, kind, path, label}. */
        default List<ObjectNode> collect(Context ctx) throws IOException { return List.of(); }
    }

    static ObjectNode artifact(String tool, String kind, String path, String label) {
        ObjectNode a = Json.object();
        a.put("tool", tool).put("kind", kind).put("path", path).put("label", label);
        return a;
    }

    static String read(Path p) throws IOException { return Files.readString(p, StandardCharsets.UTF_8); }

    public static final Adapter PROFILER = new Adapter() {
        public String id() { return "tornado-profiler"; }

        public String name() { return "TornadoVM profiler"; }

        public List<String> tornadoFlags(Context ctx) {
            return List.of("--enableProfiler", "silent", "--dumpProfiler", ctx.runDir().resolve("profile.json").toString());
        }

        public List<ObjectNode> collect(Context ctx) {
            Path p = ctx.runDir().resolve("profile.json");
            return Files.isRegularFile(p) ? List.of(artifact(id(), "profile", ctx.rel(p), "TornadoVM profiler output")) : List.of();
        }
    };

    /** One "bc:" line per bytecode, which TornadoViz reads: from 8.3.1, TornadoVM prints a table by default (older ones ignore this). */
    static final String BYTECODE_STYLE = "-Dtornado.print.bytecodes.style=legacy";

    static final Pattern BYTECODE_HEADER = Pattern.compile("(?i)running\\s+bytecodes\\s+for");

    public static boolean hasBytecodes(String text) { return BYTECODE_HEADER.matcher(Devices.stripAnsi(text)).find(); }

    public static final Adapter BYTECODES = new Adapter() {
        public String id() { return "tornado-bytecodes"; }

        public String name() { return "TornadoVM bytecode log"; }

        public List<String> tornadoFlags(Context ctx) { return List.of("--printBytecodes"); }

        public List<String> jvmOptions(Context ctx) { return List.of(BYTECODE_STYLE); }

        public List<ObjectNode> collect(Context ctx) throws IOException {
            for (String name : List.of("bytecodes.log", "stdout.log")) {  // the tornado launcher prints them
                Path p = ctx.runDir().resolve(name);
                if (Files.isRegularFile(p) && hasBytecodes(read(p))) return List.of(artifact(id(), "bytecodes", ctx.rel(p), "TornadoVM bytecode log"));
            }
            return List.of();
        }
    };

    /** OpenCL C, PTX, SPIR-V, CUDA and HIP C ([extern "C"] __global__ [__launch_bounds__(...)] void) and Metal (kernel void). */
    static final Pattern KERNEL_MARKERS = Pattern.compile("(?i)__kernel\\s+void|__global__\\s+(__launch_bounds__\\s*\\([^)]*\\)\\s+)?void|"
            + "\\.entry\\s+\\w+|OpEntryPoint|#pragma OPENCL|(?<!\\w)kernel\\s+void");
    /**
     * Local (on-chip) memory arrays, as KernelContext's allocate*LocalArray generates them, for TornadoVM's backends: OpenCL C
     * (__local float v0[256];), CUDA and HIP C (__shared__ float v0[256];), PTX (.shared .align 4 .b8 v0[1024];) and Metal
     * (threadgroup float v0[256];). Array declarations only: every TornadoVM kernel carries a local-memory region (_local_region)
     * in its signature or as a shared buffer, and Metal helpers take threadgroup pointers.
     */
    static final Pattern LOCAL_MEMORY = Pattern.compile("\\b(__local|threadgroup|__shared__)\\s+(volatile\\s+)?\\w+\\s+(?!_local_region\\b)\\w+\\s*\\[|"
            + "\\.shared\\s+(\\.align\\s+\\d+\\s+)?\\.\\w+\\s+(?!_local_region\\b)[\\w$%]+\\s*\\[");
    /** The device's matrix units: Metal simdgroup matrices (and TornadoVM's tc_simdgroup_* helpers), CUDA wmma / mma (C and PTX), HIP MFMA / WMMA. */
    static final Pattern MATRIX_UNITS = Pattern.compile("\\bsimdgroup_(float|half|bfloat)\\d+x\\d+\\b|\\bsimdgroup_multiply(_accumulate)?\\b|"
            + "\\btc_simdgroup_\\w+\\s*\\(|\\bwmma[.:]|\\bmma\\.sync\\b|\\bmma_sync\\b|\\b__builtin_amdgcn_(mfma|wmma)\\w*|\\brocwmma::");

    /** Matrix operations in a kernel's body: from the first kernel declaration on (TornadoVM may put helpers using them before it). */
    static boolean usesMatrixUnits(String text) {
        Matcher m = KERNEL_MARKERS.matcher(text);
        int from = 0;
        while (m.find()) {
            if (!m.group().toLowerCase(java.util.Locale.ROOT).startsWith("#pragma")) {
                from = m.start();
                break;
            }
        }
        return MATRIX_UNITS.matcher(text.substring(from)).find();
    }
    static final Pattern FP64 = Pattern.compile("\\bdouble\\d*\\b|\\.f64\\b|OpTypeFloat 64");
    /** TornadoVM's own helper functions, which it puts before kernels whatever they compute: one-line definitions
     *  (static __device__ ... tc_isnan(double x) { ... } in its HIP and CUDA C), and the #ifndef TC_... guard around them. They
     *  mention double for every kernel, so fp64 skips them. */
    static final Pattern HELPER_DEFINITION = Pattern.compile("^\\s*static\\b[^;{(]*\\btc_\\w+\\s*\\(");
    static final Pattern HELPER_GUARD = Pattern.compile("^\\s*#\\s*ifndef\\s+TC_\\w+");
    static final Pattern PP_IF = Pattern.compile("^\\s*#\\s*if"), PP_ENDIF = Pattern.compile("^\\s*#\\s*endif");

    /** The lines of generated code that are the program's, without TornadoVM's helper definitions. */
    static List<String> kernelCodeLines(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        for (String line : text.split("\\R")) {
            if (depth > 0) { // inside a TornadoVM helper guard: nested #if ... #endif kept in step
                if (PP_IF.matcher(line).find()) depth++;
                else if (PP_ENDIF.matcher(line).find()) depth--;
                continue;
            }
            if (HELPER_GUARD.matcher(line).find()) {
                depth = 1;
                continue;
            }
            if (!HELPER_DEFINITION.matcher(line).find()) out.add(line);
        }
        return out;
    }

    public static final Adapter KERNELS = new Adapter() {
        public String id() { return "tornado-kernels"; }

        public String name() { return "TornadoVM generated kernels"; }

        public List<String> tornadoFlags(Context ctx) { return List.of("--printKernel"); }

        public List<ObjectNode> collect(Context ctx) throws IOException {
            for (String name : List.of("kernels.txt", "stdout.log")) {
                Path p = ctx.runDir().resolve(name);
                if (Files.isRegularFile(p) && KERNEL_MARKERS.matcher(read(p)).find()) {
                    return List.of(artifact(id(), "kernels", ctx.rel(p), "Generated kernel code"));
                }
            }
            return List.of();
        }
    };

    static JsonNode kernelsSummary(Path dir, List<JsonNode> arts) {
        ObjectNode out = Json.object();
        JsonNode art = arts.stream().filter(a -> Json.text(a, "kind").equals("kernels")).findFirst().orElse(null);
        if (art == null) {
            out.putArray("notes").add("No generated kernel code found in the output (--printKernel).");
            return out;
        }
        String text;
        try {
            text = read(dir.resolve(Json.text(art, "path")));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        List<String> fp64 = new ArrayList<>();
        for (String l : kernelCodeLines(text)) if (FP64.matcher(l).find() && !l.stripLeading().startsWith("#pragma")) fp64.add(l.strip());
        int kernels = 0;
        Matcher m = KERNEL_MARKERS.matcher(text);
        while (m.find()) kernels++;
        out.putObject("metrics").put("kernels", kernels).put("fp64_lines", fp64.size());
        out.put("fp64", !fp64.isEmpty());
        out.set("fp64_examples", Json.toArray(fp64.subList(0, Math.min(5, fp64.size()))));
        out.put("local_memory", LOCAL_MEMORY.matcher(text).find());
        out.put("matrix_units", usesMatrixUnits(text));
        return out;
    }

    public static final Adapter JFR = new Adapter() {
        public String id() { return "jfr"; }

        public String name() { return "JDK Flight Recorder"; }

        public List<String> jvmOptions(Context ctx) {
            return List.of("-XX:StartFlightRecording=filename=" + ctx.runDir().resolve("recording.jfr") + ",settings="
                    + ctx.opt(id(), "settings", "profile") + ",dumponexit=true");
        }

        public List<ObjectNode> collect(Context ctx) throws IOException {
            Path rec = ctx.runDir().resolve("recording.jfr");
            if (!Files.isRegularFile(rec)) return List.of();
            List<ObjectNode> out = new ArrayList<>(List.of(artifact(id(), "jfr", ctx.rel(rec), "JFR recording")));
            if (!ctx.jfrTool().isEmpty()) {
                Command.Result r = Command.run(List.of(ctx.jfrTool(), "print", "--json", "--stack-depth", "64", "--events",
                        "jdk.ExecutionSample,jdk.NativeMethodSample,jdk.GarbageCollection,jdk.Compilation", rec.toString()),
                        Duration.ofMinutes(10), null, null);
                if (r.ok()) {
                    try {
                        Path summary = ctx.runDir().resolve("jfr-summary.json");
                        Files.writeString(summary, Json.compact(Jfr.summarize(Json.parse(r.stdout()))));
                        out.add(artifact(id(), "export", ctx.rel(summary), "JFR summary"));
                    } catch (IllegalArgumentException ignored) {
                        Log.swallowed(ignored);
                        // not JSON: keep the recording only
                    }
                }
            }
            return out;
        }
    };

    static JsonNode jfrSummary(Path dir, List<JsonNode> arts) {
        JsonNode export = arts.stream().filter(a -> Json.text(a, "kind").equals("export")).findFirst().orElse(null);
        if (export == null) {
            ObjectNode o = Json.object();
            o.putArray("notes").add("JFR recording saved; the `jfr` tool was not found to summarize it.");
            return o;
        }
        try {
            return Json.read(dir.resolve(Json.text(export, "path")));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static final Map<String, Adapter> ALL = new LinkedHashMap<>();

    static {
        for (Adapter a : List.of(PROFILER, BYTECODES, KERNELS, JFR)) ALL.put(a.id(), a);
        VendorAdapters.register(ALL);
        SessionStore.SUMMARIZERS.putIfAbsent("tornado-kernels", Adapters::kernelsSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("jfr", Adapters::jfrSummary);
        SessionStore.SUMMARIZERS.putIfAbsent("tornado-bytecodes", Adapters::bytecodesSummary);
        Summaries.register();
    }

    /** Bytecode log: TornadoViz's metrics, the tasks, objects copied again in every execution. */
    static JsonNode bytecodesSummary(Path dir, List<JsonNode> arts) {
        ObjectNode out = Json.object();
        JsonNode art = arts.stream().filter(a -> Json.text(a, "kind").equals("bytecodes")).findFirst().orElse(null);
        if (art == null) {
            out.putArray("notes").add("No bytecode log found in the application output.");
            return out;
        }
        TornadoViz v;
        try {
            v = TornadoViz.load(read(dir.resolve(Json.text(art, "path"))));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        out.set("metrics", Json.MAPPER.valueToTree(v.summaryMetrics()));
        out.set("tasks", Json.MAPPER.valueToTree(v.allTasks()));
        out.set("repeated_transfers", Json.MAPPER.valueToTree(v.repeatedTransfers(10)));
        return out;
    }

    /** Make sure the summarizers are registered (class initialization). */
    public static void init() {}

    /** JFR samples: busy (running Java), native (e.g. waiting for the GPU driver) and idle; GC and JIT. */
    static final class Jfr {
        static final Pattern IDLE = Pattern.compile("(KQueue\\.poll|EPoll\\.wait|EPoll\\.epollWait|WEPoll\\.wait|Net\\.poll|Net\\.accept|"
                + "ServerSocket.*accept|NioSocketImpl\\.(accept|park|timedRead)|SocketDispatcher\\.read|Unsafe\\.park|LockSupport\\.park|"
                + "Object\\.wait|Thread\\.sleep|Thread\\.yield|FileDispatcherImpl\\.read0|ReferenceQueue\\.remove|Selector.*select)");
        static final List<String> JDK = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.", "jdk/", "java/", "sun/", "com/sun/");
        static final Pattern ISO = Pattern.compile("PT(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?");

        static double ms(JsonNode v) {
            if (v == null) return 0;
            if (v.isNumber()) return v.asDouble() / 1e6;
            Matcher m = ISO.matcher(v.asText().strip());
            if (!m.matches()) return 0;
            double h = m.group(1) == null ? 0 : Double.parseDouble(m.group(1)), mi = m.group(2) == null ? 0 : Double.parseDouble(m.group(2)),
                    s = m.group(3) == null ? 0 : Double.parseDouble(m.group(3));
            return (h * 3600 + mi * 60 + s) * 1000;
        }

        static String frame(JsonNode f) {
            JsonNode method = f.path("method");
            String owner = method.path("type").path("name").asText("").replace('/', '.');
            String name = method.path("name").asText("?");
            return owner.isEmpty() ? name : owner + "." + name;
        }

        /** TornadoVM's array types and math: called by the application's loops, which are what takes the time. */
        static final List<String> TORNADO_TYPES = List.of("uk.ac.manchester.tornado.api.types.", "uk.ac.manchester.tornado.api.math.");

        static boolean isApp(String name) {
            return JDK.stream().noneMatch(name::startsWith) && TORNADO_TYPES.stream().noneMatch(name::startsWith);
        }

        static ObjectNode summarize(JsonNode data) {
            Map<String, Integer> busy = new LinkedHashMap<>(), app = new LinkedHashMap<>(), nat = new LinkedHashMap<>();
            int idle = 0, gcCount = 0, jitCount = 0;
            double gcMs = 0, jitMs = 0;
            for (JsonNode e : data.path("recording").path("events")) {
                String kind = e.path("type").asText();
                JsonNode values = e.path("values");
                if (kind.equals("jdk.ExecutionSample") || kind.equals("jdk.NativeMethodSample")) {
                    JsonNode frames = values.path("stackTrace").path("frames");
                    if (!frames.isArray() || frames.isEmpty()) continue;
                    List<String> names = new ArrayList<>();
                    frames.forEach(f -> names.add(frame(f)));
                    boolean waiting = IDLE.matcher(names.get(0)).find() || (kind.equals("jdk.NativeMethodSample")
                            && names.subList(0, Math.min(3, names.size())).stream().anyMatch(n -> IDLE.matcher(n).find()));
                    if (waiting) {
                        idle++;
                        continue;
                    }
                    (kind.equals("jdk.ExecutionSample") ? busy : nat).merge(names.get(0), 1, Integer::sum);
                    names.stream().filter(Jfr::isApp).findFirst().ifPresent(n -> app.merge(n, 1, Integer::sum));
                } else if (kind.equals("jdk.GarbageCollection")) {
                    gcMs += ms(values.get("duration"));
                    gcCount++;
                } else if (kind.equals("jdk.Compilation")) {
                    jitMs += ms(values.get("duration"));
                    jitCount++;
                }
            }
            int nBusy = busy.values().stream().mapToInt(Integer::intValue).sum(), nNative = nat.values().stream().mapToInt(Integer::intValue).sum();
            int total = nBusy + nNative + idle;
            ObjectNode out = Json.object();
            out.set("hot_methods", table(busy, nBusy));
            out.set("native_methods", table(nat, nNative));
            out.set("app_methods", table(app, nBusy + nNative));
            ObjectNode m = out.putObject("metrics");
            m.put("samples", total).put("busy_samples", nBusy).put("native_samples", nNative).put("idle_samples", idle);
            if (total > 0) m.put("idle_share", (double) idle / total); else m.putNull("idle_share");
            m.put("gc_time_ms", gcMs).put("gc_count", gcCount).put("jit_time_ms", jitMs).put("jit_compilations", jitCount)
                    .put("execution_samples", nBusy + nNative);
            return out;
        }

        static ArrayNode table(Map<String, Integer> counter, int denom) {
            ArrayNode a = Json.array();
            counter.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(25).forEach(e ->
                    a.addObject().put("method", e.getKey()).put("samples", e.getValue()).put("share", (double) e.getValue() / (denom == 0 ? 1 : denom)));
            return a;
        }
    }
}
