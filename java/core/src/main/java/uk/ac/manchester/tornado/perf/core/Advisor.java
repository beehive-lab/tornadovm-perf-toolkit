// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The optimization advisor: the measurements of a session as ranked, explained findings, each with
 * its evidence, the share of time at stake, a fix and a Java snippet (the JSON TornadoInsight reads; see
 * docs/CLI_CONTRACT.md).
 */
public final class Advisor {
    private Advisor() {}

    public static final String DOCS = "https://tornadovm.readthedocs.io/en/latest/";

    public static final Map<String, Double> THRESHOLDS = Map.ofEntries(
            Map.entry("transfer_share", 0.40), Map.entry("dispatch_share", 0.20), Map.entry("tiny_kernel_ns", 20_000.0),
            Map.entry("small_problem_kernel_share", 0.10), Map.entry("kernel_bound_share", 0.80), Map.entry("first_to_warm", 5.0),
            Map.entry("compile_executions_ratio", 0.5), Map.entry("gc_share", 0.10), Map.entry("candidate_share", 0.10),
            Map.entry("noise_cv", 0.10), Map.entry("low_occupancy_pct", 50.0), Map.entry("high_idle_pct", 40.0),
            Map.entry("memory_bound_pct", 70.0), Map.entry("energy_gap", 0.15));

    /** GPUs with full-rate FP64 (data-centre parts); elsewhere double precision is slow or emulated. */
    static final Pattern STRONG_FP64 = Pattern.compile("(?i)\\b(A100|H100|H200|B100|B200|V100|P100|GH200|MI\\d{2,3}|Tesla|Max \\d{4}|Ponte Vecchio)\\b");
    static final List<String> DEVICE_KERNEL_TOOLS = ToolInfo.kernelTimeTools();
    static final String KERNEL_PROFILER_NOTE = " A profiler that measures each kernel's occupancy, stalls and memory bandwidth (Nsight Compute "
            + "on NVIDIA GPUs) says which limit the kernel hits; Nsight Systems and rocprofv3's kernel trace record only kernel times.";

    /** A vendor metric that findings 8-10 read: occupancy, idle/stall share, memory bandwidth. */
    static boolean explainsKernel(String metric) {
        String low = metric.toLowerCase(java.util.Locale.ROOT);
        return low.contains("occupancy") || ((low.contains("idle") || low.contains("stall") || low.contains("bandwidth") || low.contains("memory bound"))
                && metric.contains("%"));
    }
    static final Map<String, Integer> SEVERITY = Map.of("high", 0, "medium", 1, "low", 2, "info", 3);
    /** TornadoVM messages when a task cannot be compiled and runs as plain Java. */
    static final Pattern BAILOUT = Pattern.compile("(?i)bail(ing)?[ -]?out|falling back to (the )?(sequential|java)|running (the )?sequential (implementation|code)");

    /** Which goal a finding leads to next ("Run next" with the same target). */
    static final Map<String, String[]> NEXT_GOAL = Map.ofEntries(
            Map.entry("not-accelerated", new String[]{"breakdown", "See what TornadoVM executed"}),
            Map.entry("problem-too-small", new String[]{"size", "Find the input size where the GPU pays off"}),
            Map.entry("transfers-dominate", new String[]{"breakdown", "See every transfer and allocation"}),
            Map.entry("repeated-transfers", new String[]{"breakdown", "See the transfers per execution"}),
            Map.entry("plan-rebuilt", new String[]{"breakdown", "See where compilation happens"}),
            Map.entry("dispatch-overhead", new String[]{"kernels", "Look at the kernels"}),
            Map.entry("kernel-bound", new String[]{"kernels", "Look at the generated kernel"}),
            Map.entry("wrong-default-device", new String[]{"devices", "Compare all devices"}),
            Map.entry("java-faster", new String[]{"size", "Find the crossover input size"}),
            Map.entry("fp64-on-gpu", new String[]{"kernels", "Look at the generated kernels"}),
            Map.entry("low-occupancy", new String[]{"kernels", "Look at the kernels again after a change"}),
            Map.entry("device-idle", new String[]{"kernels", "Look at the kernels again after a change"}),
            Map.entry("memory-bound", new String[]{"kernels", "Look at the kernels again after a change"}),
            Map.entry("gc-pressure", new String[]{"java", "Look at the Java side"}),
            Map.entry("idle-recording", new String[]{"java", "Record again while the app is busy"}),
            Map.entry("energy", new String[]{"energy", "Compare energy on all devices"}),
            Map.entry("acceleration-candidate", new String[]{"quick", "After porting: profile the TornadoVM version"}));

    public static final class Finding {
        final String id, title, severity;
        final Double impactShare;
        final String explanation, fix;
        final Map<String, Object> evidence = new LinkedHashMap<>();
        String snippet = "", docs = DOCS;
        List<Map<String, String>> tasks = new ArrayList<>();
        Map<String, String> tryIt, next;

        Finding(String id, String title, String severity, Double impactShare, String explanation, String fix) {
            this.id = id;
            this.title = title;
            this.severity = severity;
            this.impactShare = impactShare;
            this.explanation = explanation;
            this.fix = fix;
        }

        Finding ev(String k, Object v) { evidence.put(k, v); return this; }
        Finding evIf(boolean when, String k, Object v) { if (when) evidence.put(k, v); return this; }
        Finding snippet(String s) { snippet = s; return this; }
        Finding docs(String d) { docs = d; return this; }
        Finding tasks(List<Map<String, String>> t) { tasks = t; return this; }
        Finding tryIt(String kind, String description) { tryIt = new LinkedHashMap<>(Map.of("kind", kind)); tryIt.put("description", description); return this; }

        public String id() { return id; }

        /** Compact description for an LLM-assisted code transformation (TornadoInsight). */
        public String promptContext() {
            List<String> lines = new ArrayList<>(List.of("Performance finding: " + title + ".", explanation));
            if (!evidence.isEmpty()) {
                List<String> parts = new ArrayList<>();
                evidence.forEach((k, v) -> parts.add(k + " = " + (v instanceof Double d ? PyFormat.g(d, 3) : v instanceof String s ? s : PyFormat.repr(v))));
                lines.add("Evidence: " + String.join("; ", parts) + ".");
            }
            TreeSet<String> methods = new TreeSet<>();
            tasks.forEach(t -> { String m = t.getOrDefault("method", ""); if (!m.isEmpty()) methods.add(m); });
            if (!methods.isEmpty()) lines.add("Affected Java methods: " + String.join(", ", methods) + ".");
            lines.add("Suggested change: " + fix);
            if (!snippet.isEmpty()) lines.add("Example (TornadoVM API):\n" + snippet);
            lines.add("Keep the program's results unchanged; the change will be verified by re-running and comparing before/after.");
            return String.join("\n", lines);
        }

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("id", id).put("title", title).put("severity", severity);
            if (impactShare == null) o.putNull("impact_share"); else o.put("impact_share", impactShare);
            o.put("explanation", explanation).put("fix", fix);
            o.set("evidence", Json.MAPPER.valueToTree(evidence));
            o.put("snippet", snippet).put("docs", docs);
            o.set("tasks", Json.MAPPER.valueToTree(tasks));
            if (tryIt == null) o.putNull("try_it"); else o.set("try_it", Json.MAPPER.valueToTree(tryIt));
            if (next == null) o.putNull("next"); else o.set("next", Json.MAPPER.valueToTree(next));
            o.put("prompt_context", promptContext());
            return o;
        }
    }

    static double num(JsonNode n, String f) { JsonNode v = n == null ? null : n.get(f); return v != null && v.isNumber() ? v.asDouble() : 0.0; }

    /** A JSON number as Python had it: int or float. */
    static Object pyNum(JsonNode n, String f) {
        JsonNode v = n == null ? null : n.get(f);
        if (v == null || v.isNull()) return 0.0;
        return v.isIntegralNumber() ? (Object) v.asLong() : (Object) v.asDouble();
    }

    static String readLogs(SessionStore store, Session s) {
        if (store == null) return "";
        Path base = store.path(s.id());
        List<Path> files = new ArrayList<>();
        try (Stream<Path> d = Files.list(base)) {
            for (Path p : d.sorted().toList()) {
                if (p.getFileName().toString().startsWith("pass-") && Files.isRegularFile(p.resolve("stdout.log"))) files.add(p.resolve("stdout.log"));
            }
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // no folder
        }
        Path imported = base.resolve("imported");
        if (Files.isDirectory(imported)) {
            try (Stream<Path> d = Files.list(imported)) {
                d.filter(p -> p.toString().endsWith(".log")).sorted().forEach(files::add);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // unreadable
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Path p : files) {
            try {
                String t = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                if (sb.length() > 0) sb.append('\n');
                sb.append(t.length() > 2_000_000 ? t.substring(t.length() - 2_000_000) : t);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // unreadable
            }
        }
        return sb.toString();
    }

    static boolean has(JsonNode n, String f) { return n != null && n.has(f) && !n.get(f).isNull(); }

    /** What every rule reads: the run's profiler summary, its steady-state time, the thresholds. */
    static final class Ctx {
        final Map<String, Double> th;
        final Session session;
        final SessionStore store;
        final List<Session> siblings;
        final JsonNode pulse, totals, kernels, target, jfr;
        final List<Map<String, String>> taskRefs = new ArrayList<>();
        final double tgTotal, first, warm, excess, tg, transfer, kernel, dispatch;
        final int executions;

        Ctx(Session session, SessionStore store, List<Session> siblings, Map<String, Double> overrides) {
            this.session = session;
            this.store = store;
            this.siblings = siblings;
            th = new LinkedHashMap<>(THRESHOLDS);
            if (overrides != null) th.putAll(overrides);
            pulse = session.summaries().path("tornado-profiler");
            totals = pulse.path("metrics");
            kernels = pulse.path("kernels");
            kernels.forEach(k -> taskRefs.add(ref(Json.text(k, "name"), Json.text(k, "method"), Json.text(k, "device"))));
            tgTotal = num(totals, "task_graph_time");
            // shares on steady-state time: the first execution's one-time excess would hide where the time goes
            double f = 0, w = 0;
            for (JsonNode r : pulse.path("first_vs_warm")) {
                f += num(r, "first");
                if (r.path("executions").asInt(0) > 1) w += num(r, "warm_mean");
            }
            first = f;
            warm = w;
            excess = warm > 0 ? Math.max(first - warm, 0) : 0;
            tg = tgTotal - excess > 0 ? tgTotal - excess : tgTotal;
            target = session.target();
            transfer = num(totals, "copy_in_time") + num(totals, "copy_out_time");
            kernel = num(totals, "kernel_time");
            dispatch = num(totals, "dispatch_time");
            executions = Math.max(pulse.path("executions").asInt(0), 1);
            jfr = session.summaries().path("jfr").path("metrics");
        }
    }

    /** A rule: adds its finding (or none) for one run. */
    interface Rule {
        void apply(Ctx ctx, List<Finding> findings);
    }

    /** The rules in the order their findings are listed (then sorted by severity and impact, stable). */
    static final List<Rule> RULES = List.of(Advisor::notAccelerated, Advisor::problemTooSmall, Advisor::transfersDominate, Advisor::firstRunCost, Advisor::planRebuilt, Advisor::dispatchOverhead, Advisor::kernelBound, Advisor::repeatedTransfers, Advisor::comparisons, Advisor::fp64, Advisor::vendorKernelMetrics, Advisor::gcPressure, Advisor::accelerationCandidate, Advisor::attachRecording, Advisor::measurementNoise);

    /** Findings for one run; siblings are runs of the same app on other targets. */
    public static List<Finding> advise(Session session, SessionStore store, List<Session> siblings, Map<String, Double> overrides) {
        Ctx ctx = new Ctx(session, store, siblings, overrides);
        List<Finding> findings = new ArrayList<>();
        for (Rule r : RULES) r.apply(ctx, findings);
        for (Finding f : findings) {
            String[] next = NEXT_GOAL.get(f.id);
            if (next != null) {
                f.next = new LinkedHashMap<>();
                f.next.put("goal", next[0]);
                f.next.put("label", next[1]);
            }
        }
        // stable, like Python's sorted
        findings.sort(Comparator.comparingInt((Finding f) -> SEVERITY.get(f.severity)).thenComparingDouble(f -> -(f.impactShare == null ? 0 : f.impactShare)));
        return findings;
    }

    /** 1. Not running on the accelerator: TornadoVM fell back to Java, or recorded no kernel. */
    static void notAccelerated(Ctx ctx, List<Finding> findings) {
        Session session = ctx.session;
        SessionStore store = ctx.store;
        JsonNode kernels = ctx.kernels;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        JsonNode target = ctx.target;
        // 1. not running on the accelerator
        List<String> bailouts = new ArrayList<>();
        String[] log = Devices.stripAnsi(readLogs(store, session)).split("\n", -1);
        for (int i = 0; i < log.length; i++) if (BAILOUT.matcher(log[i]).find()) bailouts.add(withReason(log, i));
        String backend = Json.text(target, "backend");
        boolean noKernels = !backend.isEmpty() && !backend.equals("java") && session.tools().contains("tornado-profiler")
                && session.status().equals(Session.COMPLETED) && kernels.isEmpty();
        if (!bailouts.isEmpty() || noKernels) {
            findings.add(new Finding("not-accelerated", "Code is not running on the accelerator", "high", 1.0,
                    "TornadoVM could not compile one or more tasks for the device and executed them as plain Java, or the profiler "
                            + "recorded no kernel at all. Every other number is then meaningless.",
                    "Check the reported reason. Common causes: unsupported Java constructs in the task (objects, exceptions, "
                            + "recursion, unsupported library calls), or a missing @Parallel annotation. TornadoInsight's static checks "
                            + "point to the line.")
                    .ev("messages", bailouts.isEmpty() ? List.of("no kernels recorded by the TornadoVM profiler") : bailouts.subList(0, Math.min(5, bailouts.size())))
                    .tasks(taskRefs).docs(DOCS + "programming.html"));
        }
    }

    /**
     * A bailout line with the reason TornadoVM prints below it: "Reason: ..." and its indented details (the source line,
     * a hint), up to the stack trace, whose frames start with a tab.
     */
    static String withReason(String[] log, int at) {
        StringBuilder message = new StringBuilder(log[at].strip());
        if (at + 1 < log.length && log[at + 1].startsWith("Reason:")) {
            message.append(' ').append(log[at + 1].strip());
            for (int i = at + 2; i < Math.min(log.length, at + 6) && log[i].startsWith("  "); i++) {
                if (!log[i].strip().startsWith("in ")) message.append("; ").append(log[i].strip());  // "in <JVM signature>": repeats the method
            }
        }
        return message.toString();
    }

    /** 2. Problem too small for the GPU. */
    static void problemTooSmall(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        JsonNode totals = ctx.totals;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tg = ctx.tg;
        JsonNode target = ctx.target;
        double transfer = ctx.transfer;
        double kernel = ctx.kernel;
        double dispatch = ctx.dispatch;
        int executions = ctx.executions;
        // 2. problem too small for the GPU
        if ("gpu".equals(Json.text(target, "device_type")) && kernel / tg < th.get("small_problem_kernel_share") && transfer + dispatch > kernel) {
            findings.add(new Finding("problem-too-small", "Problem too small for the GPU", "high", (transfer + dispatch) / tg,
                    "The GPU computes for only a small part of the time; the rest is spent moving data and launching kernels. At "
                            + "this input size the overheads outweigh the GPU's throughput.",
                    "Run on the multi-core CPU, give each execution more work (larger inputs or batching several items per "
                            + "execution), or keep data on the device across executions.")
                    .ev("kernel share", kernel / tg).ev("transfer + dispatch share", (transfer + dispatch) / tg)
                    .ev("bytes copied in", has(totals, "copy_in_bytes") ? pyNum(totals, "copy_in_bytes") : (Object) 0.0).ev("executions", executions)
                    .tasks(taskRefs).tryIt("compare-devices", "Compare with the multi-core CPU and plain Java"));
        }
    }

    /** 3. Data transfers dominate. */
    static void transfersDominate(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        JsonNode totals = ctx.totals;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tg = ctx.tg;
        double transfer = ctx.transfer;
        // 3. transfers dominate
        if (transfer / tg > th.get("transfer_share")) {
            findings.add(new Finding("transfers-dominate", "Data transfers dominate", "high", transfer / tg,
                    "Copying data between host and device takes " + PyFormat.pct0(transfer / tg) + " of the steady-state TornadoVM time ("
                            + PyFormat.ms(transfer) + " of " + PyFormat.ms(tg) + ", first-run compilation excluded).",
                    "Copy read-only inputs once with DataTransferMode.FIRST_EXECUTION, copy results back only when needed with "
                            + "DataTransferMode.UNDER_DEMAND, and keep intermediate buffers on the device.")
                    .ev("copy-in", PyFormat.ms(num(totals, "copy_in_time"))).ev("copy-out", PyFormat.ms(num(totals, "copy_out_time"))).ev("share", transfer / tg)
                    .snippet("TaskGraph tg = new TaskGraph(\"s0\")\n"
                            + "    .transferToDevice(DataTransferMode.FIRST_EXECUTION, a, b) // read-only: copy once\n"
                            + "    .task(\"t0\", Kernels::compute, a, b, c)\n"
                            + "    .transferToHost(DataTransferMode.UNDER_DEMAND, c);         // copy back on demand\n"
                            + "TornadoExecutionResult result = plan.execute();\n"
                            + "result.transferToHost(c); // only when the host needs c")
                    .tasks(taskRefs).docs(DOCS + "programming.html"));
        }
    }

    /** 5. The first execution (compilation) is much slower than the warm ones. */
    static void firstRunCost(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        JsonNode totals = ctx.totals;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tgTotal = ctx.tgTotal;
        double first = ctx.first;
        double warm = ctx.warm;
        double excess = ctx.excess;
        // 5. first-run compilation cost
        if (warm > 0 && first / warm > th.get("first_to_warm")) {
            String explanation = tgTotal != 0 ? "The first execution takes " + PyFormat.fixed(first / warm, 0) + "x longer than a warm execution: it "
                    + "includes the JIT compilation of the kernels and the first data transfers. This happens in every run of the program "
                    + "(each run is a new JVM that compiles again), so re-running, or warm-up launches of the whole program, do not change "
                    + "it. With few executions, this one-time cost dominates: here " + PyFormat.pct0(excess / tgTotal) + " of the TornadoVM time." : "";
            findings.add(new Finding("first-run-cost", "First execution is much slower than later ones", "medium",
                    tgTotal != 0 ? excess / tgTotal : null, explanation,
                    "In your program: execute the plan once before you start timing (warm-up), then time only the later executions; "
                            + "or execute it more times (e.g. a larger iteration count) so the one-time cost is spread out. To see the steady "
                            + "state of this run now: TornadoPulse → First vs warm.")
                    .ev("first execution", PyFormat.ms(first)).ev("warm execution (mean)", PyFormat.ms(warm)).ev("ratio", first / warm)
                    .ev("compilation", PyFormat.ms(num(totals, "compile_time")))
                    .snippet("TornadoExecutionPlan plan = new TornadoExecutionPlan(taskGraph.snapshot());\n"
                            + "plan.execute();                       // warm-up: compiles the kernels, not timed\n"
                            + "long start = System.nanoTime();\n"
                            + "for (int i = 0; i < iterations; i++) {\n"
                            + "    plan.execute();                   // steady state\n"
                            + "}\n"
                            + "long perExecution = (System.nanoTime() - start) / iterations;")
                    .tasks(taskRefs));
        }
    }

    /** 6. The execution plan is rebuilt: kernels compiled again and again. */
    static void planRebuilt(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        JsonNode pulse = ctx.pulse;
        JsonNode totals = ctx.totals;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tgTotal = ctx.tgTotal;
        int executions = ctx.executions;
        // 6. execution plan rebuilt
        int compileExecs = pulse.path("compile_executions").asInt(0);
        if (executions > 2 && (double) compileExecs / executions > th.get("compile_executions_ratio")) {
            findings.add(new Finding("plan-rebuilt", "Kernels are compiled again and again", "high",
                    tgTotal != 0 ? num(totals, "compile_time") / tgTotal : null,
                    "Compilation time appears in " + compileExecs + " of " + executions + " executions. This usually means a new "
                            + "TaskGraph or TornadoExecutionPlan is created inside a loop.",
                    "Create the TaskGraph and the TornadoExecutionPlan once, outside the loop, and call execute() repeatedly.")
                    .ev("executions with compilation", compileExecs).ev("executions", executions)
                    .ev("compilation time", PyFormat.ms(num(totals, "compile_time")))
                    .snippet("ImmutableTaskGraph itg = taskGraph.snapshot();\n"
                            + "try (TornadoExecutionPlan plan = new TornadoExecutionPlan(itg)) {\n"
                            + "    for (int i = 0; i < iterations; i++) {\n"
                            + "        plan.execute(); // compiled once, executed many times\n"
                            + "    }\n"
                            + "}")
                    .tasks(taskRefs).docs(DOCS + "programming.html"));
        }
    }

    /** 7. Many tiny kernels: launch overhead. */
    static void dispatchOverhead(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        JsonNode kernels = ctx.kernels;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tg = ctx.tg;
        double dispatch = ctx.dispatch;
        int executions = ctx.executions;
        // 7. many tiny kernels / dispatch overhead
        List<JsonNode> tiny = new ArrayList<>();
        for (JsonNode k : kernels) if (num(k, "time_ns") / executions < th.get("tiny_kernel_ns")) tiny.add(k);
        if (dispatch / tg > th.get("dispatch_share") || (kernels.size() > 1 && tiny.size() == kernels.size())) {
            Set<String> tinyNames = new HashSet<>();
            List<String> tinyList = new ArrayList<>();
            tiny.forEach(k -> { tinyNames.add(Json.text(k, "name")); tinyList.add(Json.text(k, "name")); });
            List<Map<String, String>> refs = taskRefs.stream().filter(t -> tinyNames.contains(t.get("task"))).toList();
            findings.add(new Finding("dispatch-overhead", "Many small kernels: launch overhead", "medium", dispatch / tg,
                    "Launching kernels takes " + PyFormat.pct0(dispatch / tg) + " of the TornadoVM time and " + tiny.size() + " of "
                            + kernels.size() + " kernels run for less than " + PyFormat.fixed(th.get("tiny_kernel_ns") / 1000, 0) + " µs per execution.",
                    "Merge small tasks into fewer kernels, or give each kernel more work.")
                    .ev("dispatch share", dispatch / tg).ev("tiny kernels", tinyList.subList(0, Math.min(10, tinyList.size())))
                    .tasks(refs.isEmpty() ? taskRefs : new ArrayList<>(refs)));
        }
    }

    /** 7b. The kernel itself takes the time (no vendor kernel profile says why). */
    static void kernelBound(Ctx ctx, List<Finding> findings) {
        if (ctx.tg <= 0) return;
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        double tg = ctx.tg;
        JsonNode target = ctx.target;
        double kernel = ctx.kernel;
        int executions = ctx.executions;
        // 7b. the kernel itself takes the time (no vendor kernel profile to say why)
        // Vendor metrics that explain a kernel (occupancy, stalls, bandwidth) give their own findings (8-10); a vendor
        // profile with kernel times only (Nsight Systems, rocprofv3's kernel trace) does not.
        boolean vendor = false;
        String timed = "";
        for (String tool : DEVICE_KERNEL_TOOLS) {
            JsonNode vk = session.summaries().path(tool).path("kernels");
            if (!vk.isArray() || vk.isEmpty()) continue;
            if (timed.isEmpty()) timed = tool;
            for (JsonNode k : vk) {
                var names = k.path("metrics").fieldNames();
                while (names.hasNext()) if (explainsKernel(names.next())) vendor = true;
            }
        }
        String timedName = ToolInfo.shortName(timed);
        String timedNote = timed.isEmpty() ? "" : " " + timedName + " recorded the kernel times, not why they are long.";
        boolean tiled = session.summaries().path("tornado-kernels").path("local_memory").asBoolean(false);
        // Without the generated code (goal quick, breakdown: no tornado-kernels) local memory is not known.
        boolean recorded = session.summaries().path("tornado-kernels").has("local_memory");
        boolean matrix = session.summaries().path("tornado-kernels").path("matrix_units").asBoolean(false);
        boolean kernelBound = "gpu".equals(Json.text(target, "device_type")) && kernel / tg >= th.get("kernel_bound_share") && !vendor;
        // Metal: TornadoVM's KernelContext exposes the GPU's simdgroup matrix operations; on an M4 Pro they took a tiled MatMul
        // from 2.21 to 1.30 s, more than tiling itself gave, so they are named from the first step on.
        boolean metalMatrix = recorded && !matrix && "metal".equals(Json.text(target, "backend"));
        if (kernelBound && tiled) {
            findings.add(new Finding("kernel-bound", "The kernel itself takes most of the time", "medium", kernel / tg,
                    "The kernels compute for " + PyFormat.pct0(kernel / tg) + " of the steady-state TornadoVM time (" + PyFormat.ms(kernel)
                            + " of " + PyFormat.ms(tg) + "); transfers, launches and compilation are small. The generated kernel already "
                            + "uses local memory (KernelContext)" + (matrix ? " and the device's matrix units" : "")
                            + ", so the next gains come from how much work each thread does with what it loads." + timedNote,
                    (matrix
                            ? "Compute more outputs per thread (e.g. a 2x2 or 4x4 block of results kept in registers; with matrix units, more "
                                    + "accumulator tiles per thread group) so each value loaded feeds more operations; step through more of the "
                                    + "shared dimension per tile so there are fewer barriers; sweep the tile and work-group size."
                            : "Compute more outputs per thread (e.g. a 2x2 or 4x4 block of results kept in registers) so each value loaded feeds "
                                    + "more operations; step through more of the shared dimension per tile so there are fewer barriers; use the "
                                    + "device's matrix units where TornadoVM exposes them (KernelContext simdgroup operations on Metal); sweep the "
                                    + "tile and work-group size.")
                            + KERNEL_PROFILER_NOTE)
                    .ev("kernel share", kernel / tg).ev("kernel time", PyFormat.ms(kernel)).ev("executions", executions).ev("local memory", true)
                    .ev("matrix units", matrix).evIf(!timed.isEmpty(), "kernel times from", timedName)
                    .snippet("// Each thread computes a 2x2 block of c: every value read from the tiles\n"
                            + "// is used twice as often (row0/row1, col0/col1 from the thread's indices)\n"
                            + "float s00 = 0, s01 = 0, s10 = 0, s11 = 0;\n"
                            + "for (int k = 0; k < TILE; k++) {\n"
                            + "    float a0 = ta[r0 * TILE + k], a1 = ta[r1 * TILE + k];\n"
                            + "    float b0 = tb[k * TILE + c0], b1 = tb[k * TILE + c1];\n"
                            + "    s00 += a0 * b0; s01 += a0 * b1; s10 += a1 * b0; s11 += a1 * b1;\n"
                            + "}")
                    .tasks(taskRefs).docs(DOCS + "programming.html"));
        } else if (kernelBound) {
            findings.add(new Finding("kernel-bound", "The kernel itself takes most of the time", "medium", kernel / tg,
                    "The kernels compute for " + PyFormat.pct0(kernel / tg) + " of the steady-state TornadoVM time (" + PyFormat.ms(kernel)
                            + " of " + PyFormat.ms(tg) + "); transfers, launches and compilation are small. A faster run now needs a faster "
                            + "kernel: how it uses the device's memory and threads, not how the program calls it."
                            + (recorded ? "" : " The generated kernel was not recorded in this run, so whether it already uses local memory "
                                    + "is not known (goal kernels records it).") + timedNote,
                    (recorded
                            ? "Reuse data from local (on-chip) memory instead of reading global memory again: tile the computation with the "
                                    + "KernelContext API."
                            : "If the kernel does not use local memory yet, reuse data from local (on-chip) memory instead of reading global "
                                    + "memory again: tile the computation with the KernelContext API. If it already does, compute more outputs per "
                                    + "thread (e.g. a 2x2 or 4x4 block of results kept in registers) and step through more of the shared dimension "
                                    + "per tile.")
                            + (metalMatrix ? " Then use the GPU's matrix units, which the generated kernel does not use yet: KernelContext "
                                    + "simdgroup matrix operations on Metal (8x8 tiles multiplied in hardware)." : "")
                            + " Also check that neighbouring threads access neighbouring elements, tune the work-group size, and use float "
                            + "instead of double." + KERNEL_PROFILER_NOTE)
                    .ev("kernel share", kernel / tg).ev("kernel time", PyFormat.ms(kernel)).ev("executions", executions)
                    .evIf(!recorded, "generated kernel", "not recorded")
                    .evIf(recorded, "local memory", false).evIf(recorded, "matrix units", matrix)
                    .evIf(!timed.isEmpty(), "kernel times from", timedName)
                    .snippet("// KernelContext: each work-group copies a TILE x TILE block of a and b into local\n"
                            + "// memory once and reuses it TILE times (TILE: a static final int; n a multiple of it)\n"
                            + "float[] ta = context.allocateFloatLocalArray(TILE * TILE);\n"
                            + "float[] tb = context.allocateFloatLocalArray(TILE * TILE);\n"
                            + "int row = context.globalIdx, col = context.globalIdy;\n"
                            + "int lr = context.localIdx, lc = context.localIdy;\n"
                            + "float sum = 0.0f;\n"
                            + "for (int t = 0; t < n; t += TILE) {\n"
                            + "    ta[lr * TILE + lc] = a.get(row * n + t + lc);\n"
                            + "    tb[lr * TILE + lc] = b.get((t + lr) * n + col);\n"
                            + "    context.localBarrier();\n"
                            + "    for (int k = 0; k < TILE; k++) {\n"
                            + "        sum += ta[lr * TILE + k] * tb[k * TILE + lc];\n"
                            + "    }\n"
                            + "    context.localBarrier();\n"
                            + "}\n"
                            + "c.set(row * n + col, sum);")
                    .tasks(taskRefs).docs(DOCS + "programming.html"));
        }
    }

    /** 4. The same data is copied in every execution (bytecode log). */
    static void repeatedTransfers(Ctx ctx, List<Finding> findings) {
        Session session = ctx.session;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        // 4. redundant transfers (bytecode log)
        JsonNode repeated = session.summaries().path("tornado-bytecodes").path("repeated_transfers");
        if (repeated.isArray() && !repeated.isEmpty()) {
            List<String> objects = new ArrayList<>();
            for (int i = 0; i < Math.min(5, repeated.size()); i++) {
                JsonNode r = repeated.get(i);
                objects.add(Json.text(r, "object") + " in " + Json.text(r, "graph") + ": " + r.path("transfers").asText() + " transfers");
            }
            findings.add(new Finding("repeated-transfers", "The same data is copied to the device in every execution", "medium", null,
                    "These objects are transferred host-to-device every time the task graph runs. If they do not change between "
                            + "executions, copying them once is enough.",
                    "Use DataTransferMode.FIRST_EXECUTION for inputs that do not change, or keep the data on the device between task "
                            + "graphs (persist on device / consume from device).")
                    .ev("objects", objects).tasks(taskRefs).docs(DOCS + "programming.html"));
        }
    }

    /** 12. Wrong default device; 16. energy; plain Java faster (runs on several targets). */
    static void comparisons(Ctx ctx, List<Finding> findings) {
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        List<Session> siblings = ctx.siblings;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        // 12. wrong default device; 16. energy; plain Java faster (comparisons)
        List<Session> all = new ArrayList<>(List.of(session));
        if (siblings != null) all.addAll(siblings);
        List<Session> timed = all.stream().filter(s -> s.wallTime() != null && s.wallTime() != 0 && s.status().equals(Session.COMPLETED)).toList();
        List<Session> accel = timed.stream().filter(s -> !List.of("", "java").contains(Json.text(s.target(), "backend"))).toList();
        if (accel.size() > 1) {
            Session best = accel.stream().min(Comparator.comparingDouble(Session::wallTime)).get();
            Session def = accel.stream().filter(s -> s.target().path("is_default").asBoolean(false)).findFirst().orElse(null);
            if (def != null && !best.id().equals(def.id()) && best.wallTime() < 0.9 * def.wallTime()) {
                String id = Json.text(best.target(), "device_id");
                findings.add(new Finding("wrong-default-device", "The default device is not the fastest", "medium", 1 - best.wallTime() / def.wallTime(),
                        Json.text(best.target(), "label") + " is " + PyFormat.fixed(def.wallTime() / best.wallTime(), 1) + "x faster than the default device "
                                + Json.text(def.target(), "label") + ".",
                        "Select device " + id + " in the execution plan, or pass -D<graph>.<task>.device=" + id + " when launching.")
                        .ev("fastest", Json.text(best.target(), "label") + ": " + PyFormat.fixed(best.wallTime(), 3) + " s")
                        .ev("default", Json.text(def.target(), "label") + ": " + PyFormat.fixed(def.wallTime(), 3) + " s")
                        .snippet("TornadoDevice device = TornadoExecutionPlan.getDevice(" + (best.target().has("device_id") ? id : "0:0").replace(":", ", ") + ");\n"
                                + "plan.withDevice(device);")
                        .tasks(taskRefs));
            }
        }
        List<Session> withEnergy = accel.stream().filter(s -> num(s.summaries().path("tornado-profiler").path("metrics"), "energy_j") != 0).toList();
        if (withEnergy.size() > 1) {
            java.util.function.ToDoubleFunction<Session> energy = x -> num(x.summaries().path("tornado-profiler").path("metrics"), "energy_j");
            Session fastest = accel.stream().min(Comparator.comparingDouble(Session::wallTime)).get();
            Session greenest = withEnergy.stream().min(Comparator.comparingDouble(energy)).get();
            if (withEnergy.contains(fastest) && !greenest.id().equals(fastest.id())
                    && energy.applyAsDouble(greenest) < (1 - th.get("energy_gap")) * energy.applyAsDouble(fastest)) {
                findings.add(new Finding("energy", "The fastest device is not the most energy-efficient", "info", null,
                        Json.text(greenest.target(), "label") + " uses " + PyFormat.fixed(energy.applyAsDouble(greenest), 2) + " J against "
                                + PyFormat.fixed(energy.applyAsDouble(fastest), 2) + " J on the fastest device " + Json.text(fastest.target(), "label")
                                + " (estimate: the reported power x device time, i.e. kernels, transfers and dispatch; one-time compilation excluded).",
                        "Prefer the energy-efficient device for batch work where time is less critical.")
                        .ev("fastest", Json.text(fastest.target(), "label") + ": " + PyFormat.fixed(energy.applyAsDouble(fastest), 2) + " J, "
                                + PyFormat.fixed(fastest.wallTime(), 3) + " s")
                        .ev("most efficient", Json.text(greenest.target(), "label") + ": " + PyFormat.fixed(energy.applyAsDouble(greenest), 2) + " J, "
                                + PyFormat.fixed(greenest.wallTime(), 3) + " s"));
            }
        }
        Session baseline = timed.stream().filter(s -> Json.text(s.target(), "backend").equals("java")).findFirst().orElse(null);
        if (baseline != null && !accel.isEmpty() && accel.stream().allMatch(s -> s.wallTime() >= baseline.wallTime())) {
            findings.add(new Finding("java-faster", "Plain Java is faster than every accelerated run", "high", null,
                    "No device beats the plain-Java run. Usually the input is too small, the run too short (compilation dominates), or "
                            + "transfers dominate.",
                    "Check the first-run and transfer findings; try larger inputs and measure steady state.")
                    .ev("plain Java", PyFormat.fixed(baseline.wallTime(), 3) + " s")
                    .ev("fastest accelerated", PyFormat.fixed(accel.stream().mapToDouble(Session::wallTime).min().getAsDouble(), 3) + " s")
                    .tryIt("size-sweep", "Sweep input sizes to find the crossover point"));
        }
    }

    /** 11. Double precision on a GPU with weak FP64. */
    static void fp64(Ctx ctx, List<Finding> findings) {
        Session session = ctx.session;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        JsonNode target = ctx.target;
        // 11. double precision on a GPU with weak FP64
        JsonNode gen = session.summaries().path("tornado-kernels");
        if (gen.path("fp64").asBoolean(false) && "gpu".equals(Json.text(target, "device_type"))) {
            boolean strong = STRONG_FP64.matcher(Json.text(target, "name")).find();
            List<String> examples = Json.strings(gen.get("fp64_examples"));
            findings.add(new Finding("fp64-on-gpu", "Kernels use double precision" + (strong ? "" : " on a GPU with slow FP64"),
                    strong ? "info" : "medium", null,
                    strong ? "This device has full-rate double precision, so doubles are fine if you need them."
                            : "Consumer and integrated GPUs run double-precision arithmetic at a small fraction of the single-precision rate "
                            + "(some Intel GPUs emulate it). Kernels using double can be many times slower than with float.",
                    "Use float (FloatArray) or half precision where the accuracy is sufficient; keep double only where it is required.")
                    .ev("device", Json.text(target, "name")).ev("double-precision lines", gen.path("metrics").path("fp64_lines").asLong(0))
                    .ev("examples", examples.subList(0, Math.min(3, examples.size())))
                    .snippet("// before: DoubleArray a, b; double sum\nFloatArray a = new FloatArray(n), b = new FloatArray(n);\nfloat sum = 0.0f;")
                    .tasks(taskRefs));
        }
    }

    /** 8-10. Vendor kernel metrics: occupancy, idle/stalls, memory-bound. */
    static void vendorKernelMetrics(Ctx ctx, List<Finding> findings) {
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        List<Map<String, String>> taskRefs = ctx.taskRefs;
        // 8-10. vendor kernel metrics: occupancy, idle/stalls, memory-bound
        for (String tool : DEVICE_KERNEL_TOOLS) {
            JsonNode devKernels = session.summaries().path(tool).path("kernels");
            double total = 0;
            for (JsonNode k : devKernels) total += num(k, "time_ns");
            if (total == 0) total = 1;
            for (int i = 0; i < Math.min(5, devKernels.size()); i++) {
                JsonNode k = devKernels.get(i);
                double share = num(k, "time_ns") / total;
                if (share < 0.1) continue;
                var it = k.path("metrics").fields();
                while (it.hasNext()) {
                    var e = it.next();
                    String metric = e.getKey(), low = metric.toLowerCase();
                    double value = e.getValue().asDouble();
                    String name = Json.text(k, "name");
                    if (low.contains("occupancy") && value < th.get("low_occupancy_pct")) {
                        findings.add(new Finding("low-occupancy", "Low occupancy in kernel " + name, "medium", share,
                                tool + " reports " + metric + " = " + PyFormat.fixed(value, 0) + "%: the device runs far fewer threads at once than it "
                                        + "could, so it cannot hide memory latency.",
                                "Expose more parallelism (@Parallel on more loops, larger problems) and tune the work-group size with "
                                        + "WorkerGrid/GridScheduler; sweep it with a parameter sweep.")
                                .ev("kernel", name).ev(metric, value).ev("share of device time", share)
                                .snippet("WorkerGrid grid = new WorkerGrid2D(size, size);\n"
                                        + "grid.setLocalWork(16, 16, 1);  // try 8x8, 16x16, 32x8 ...\n"
                                        + "GridScheduler scheduler = new GridScheduler(\"s0.t0\", grid);\n"
                                        + "plan.withGridScheduler(scheduler);")
                                .tasks(taskRefs).tryIt("parameter-sweep", "Sweep the work-group size"));
                        break;
                    }
                    if ((low.contains("idle") || low.contains("stall")) && metric.contains("%") && value > th.get("high_idle_pct")) {
                        findings.add(new Finding("device-idle", "Execution units idle or stalled in " + name, "medium", share,
                                tool + " reports " + metric + " = " + PyFormat.fixed(value, 0) + "%. The device spends much of the kernel waiting, usually "
                                        + "for memory or because too few threads are active.",
                                "Check memory access patterns (contiguous accesses by neighbouring threads) and the work-group size; consider "
                                        + "local memory for reused data.")
                                .ev("kernel", name).ev(metric, value).ev("share of device time", share)
                                .tasks(taskRefs).tryIt("parameter-sweep", "Sweep the work-group size"));
                        break;
                    }
                    if ((low.contains("bandwidth") || low.contains("memory bound")) && metric.contains("%") && value > th.get("memory_bound_pct")) {
                        findings.add(new Finding("memory-bound", "Kernel " + name + " is memory-bound", "medium", share,
                                tool + " reports " + metric + " = " + PyFormat.fixed(value, 0) + "%: the kernel is limited by memory bandwidth, not "
                                        + "computation.",
                                "Reuse data from local/shared memory (KernelContext API), improve the data layout (struct of arrays), use "
                                        + "smaller types (half/float) or vector types.")
                                .ev("kernel", name).ev(metric, value).ev("share of device time", share)
                                .snippet("// KernelContext: load a tile into local memory once, reuse it many times\n"
                                        + "float[] tile = context.allocateFloatLocalArray(TILE * TILE);")
                                .tasks(taskRefs).docs(DOCS + "programming.html"));
                        break;
                    }
                }
            }
        }
    }

    /** 13. Host-side GC. */
    static void gcPressure(Ctx ctx, List<Finding> findings) {
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        // 13. host-side GC
        JsonNode jfr = session.summaries().path("jfr").path("metrics");
        double gcMs = num(jfr, "gc_time_ms");
        Double wall = session.wallTime();
        if (wall != null && wall != 0 && gcMs / 1000 > th.get("gc_share") * wall) {
            List<String> hot = new ArrayList<>();
            JsonNode hm = session.summaries().path("jfr").path("hot_methods");
            for (int i = 0; i < Math.min(5, hm.size()); i++) hot.add(Json.text(hm.get(i), "method"));
            findings.add(new Finding("gc-pressure", "Garbage collection slows the host side", "medium", (gcMs / 1000) / wall,
                    "The JVM spends " + PyFormat.fixed(gcMs / 1000, 2) + " s in garbage collection (" + jfr.path("gc_count").asLong(0) + " collections).",
                    "Allocate TornadoVM arrays (FloatArray, IntArray, ...) once and reuse them; avoid boxing and allocation inside the "
                            + "execution loop.")
                    .ev("GC time", PyFormat.fixed(gcMs, 0) + " ms").ev("collections", jfr.path("gc_count").asLong(0)).ev("top host methods", hot)
                    .snippet("FloatArray input = new FloatArray(size);  // allocate once, off-heap\n"
                            + "for (int i = 0; i < iterations; i++) {\n"
                            + "    fill(input, i);                         // reuse the same buffer\n"
                            + "    plan.execute();\n"
                            + "}"));
        }
    }

    /** Java profiling: where the plain-Java program spends its time is what to accelerate. */
    static void accelerationCandidate(Ctx ctx, List<Finding> findings) {
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        // Java profiling: where the plain-Java program spends its time = what to accelerate
        if (!session.summaries().path("tornado-profiler").path("metrics").isObject() || session.summaries().path("tornado-profiler").path("metrics").isEmpty()) {
            List<JsonNode> hot = new ArrayList<>();
            for (JsonNode m : session.summaries().path("jfr").path("app_methods")) {
                if (num(m, "share") >= th.get("candidate_share") && hot.size() < 3) hot.add(m);
            }
            if (!hot.isEmpty()) {
                JsonNode top = hot.get(0);
                List<String> parts = new ArrayList<>(), evid = new ArrayList<>();
                List<Map<String, String>> tasks = new ArrayList<>();
                double sum = 0;
                for (JsonNode m : hot) {
                    parts.add(Json.text(m, "method") + " " + PyFormat.pct0(num(m, "share")));
                    evid.add(Json.text(m, "method") + ": " + PyFormat.pct1(num(m, "share")));
                    tasks.add(ref("", Json.text(m, "method"), "JVM"));
                    sum += num(m, "share");
                }
                JsonNode samples = session.summaries().path("jfr").path("metrics").get("samples");
                findings.add(new Finding("acceleration-candidate", "Candidate for TornadoVM: " + Json.text(top, "method"), "medium", sum,
                        "These methods of your code take most of the CPU time: " + String.join("; ", parts) + ". Loops over arrays in them "
                                + "(independent iterations, the same operation per element) are what TornadoVM runs on a GPU or on all CPU cores.",
                        "Move the loop body into a static method over TornadoVM arrays (FloatArray, ...), mark the parallel loop with "
                                + "@Parallel, run it in a TaskGraph, then profile the TornadoVM version (TornadoVM profiling) and compare with this run.")
                        .ev("hot methods (share of samples)", evid)
                        .ev("samples", samples == null || samples.isNull() ? null : (Object) samples.asLong())
                        .snippet("public static void compute(FloatArray in, FloatArray out) {\n"
                                + "    for (@Parallel int i = 0; i < in.getSize(); i++) {\n"
                                + "        out.set(i, f(in.get(i)));       // the body of the hot loop\n"
                                + "    }\n"
                                + "}\n"
                                + "TaskGraph tg = new TaskGraph(\"s0\")\n"
                                + "    .transferToDevice(DataTransferMode.FIRST_EXECUTION, in)\n"
                                + "    .task(\"t0\", MyApp::compute, in, out)\n"
                                + "    .transferToHost(DataTransferMode.EVERY_EXECUTION, out);")
                        .tasks(tasks).docs(DOCS + "programming.html"));
            }
        }
    }

    /** Attach: a recording that was mostly idle; no GC. */
    static void attachRecording(Ctx ctx, List<Finding> findings) {
        Session session = ctx.session;
        JsonNode jfr = ctx.jfr;
        // attach: recording mostly idle; no GC
        JsonNode idleShare = jfr.get("idle_share");
        if (session.kind().equals("attach") && idleShare != null && !idleShare.isNull() && idleShare.asDouble() > 0.9) {
            findings.add(new Finding("idle-recording", "The JVM was mostly idle during the recording", "info", null,
                    PyFormat.pct0(idleShare.asDouble()) + " of the samples are threads waiting (for connections, locks or sleep). There was "
                            + "little work to measure.",
                    "Send the application work while recording (for a server: requests in a loop), or record for longer during a busy period.")
                    .ev("samples", jfr.has("samples") ? (Object) jfr.get("samples").asLong() : null).ev("idle share", idleShare.asDouble()));
        }
        if (session.kind().equals("attach") && jfr.isObject() && !jfr.isEmpty() && jfr.path("gc_count").asLong(0) == 0) {
            findings.add(new Finding("no-gc", "No garbage collection during the recording", "info", null,
                    "The heap was not under pressure. TornadoVM arrays (FloatArray, ...) and model data live off the Java heap, so "
                            + "accelerated applications often allocate little on the heap.",
                    "Nothing to do.").ev("GC count", 0));
        }
    }

    /** 15. Noisy measurements; a single measurement. */
    static void measurementNoise(Ctx ctx, List<Finding> findings) {
        Map<String, Double> th = ctx.th;
        Session session = ctx.session;
        // 15. noisy measurements; single measurement
        Double cv = session.wallTimeCv();
        if (cv != null && cv > th.get("noise_cv")) {
            findings.add(new Finding("noisy", "Measurements vary a lot between runs", "low", null,
                    "Wall time varies by " + PyFormat.pct0(cv) + " between repetitions, so small improvements cannot be distinguished from noise.",
                    "Use more repetitions and warm-up launches, close other GPU users, and check power/thermal settings.")
                    .ev("coefficient of variation", cv).ev("runs", session.wallTimes().size()).tryIt("repetitions", "Re-run with more repetitions"));
        } else if (cv == null && session.kind().equals("run") && session.status().equals(Session.COMPLETED) && session.wallTimes().size() < 2) {
            findings.add(new Finding("single-run", "Single measurement", "info", null,
                    "This run was measured once; the variation between runs is unknown.",
                    "Use 3–5 repetitions to get a median and see the noise.").tryIt("repetitions", "Re-run with 5 repetitions"));
        }
    }

    static Map<String, String> ref(String task, String method, String device) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("task", task);
        m.put("method", method);
        m.put("device", device);
        return m;
    }

    /** Findings for a run, or for every run of a comparison (each with its siblings as context). */
    public static ObjectNode adviseSession(SessionStore store, String sessionId, Map<String, Double> thresholds) throws IOException {
        Session session = store.get(sessionId);
        ObjectNode result = Json.object();
        result.put("session", sessionId);
        ArrayNode runs = result.putArray("runs");
        if (session.kind().equals("comparison")) {
            List<Session> children = new ArrayList<>();
            for (String c : store.validIds(session.children())) children.add(store.get(c));
            Set<String> seen = new HashSet<>();
            for (Session child : children) {
                List<Session> others = children.stream().filter(c -> !c.id().equals(child.id())).toList();
                ArrayNode items = Json.array();
                for (Finding f : advise(child, store, others, thresholds)) {  // comparison-level findings appear once
                    String key = List.of("wrong-default-device", "java-faster", "energy").contains(f.id) ? f.id : child.id() + "\u0000" + f.id;
                    if (!seen.add(key)) continue;
                    items.add(f.toJson());
                }
                ObjectNode r = runs.addObject();
                r.put("session", child.id()).put("target", Json.text(child.target(), "label"));
                r.set("findings", items);
            }
            return result;
        }
        List<Session> siblings = new ArrayList<>();
        if (!session.parent().isEmpty()) {
            try {
                for (String c : store.validIds(store.get(session.parent()).children())) if (!c.equals(sessionId)) siblings.add(store.get(c));
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // the group was deleted
            }
        }
        ObjectNode r = runs.addObject();
        r.put("session", sessionId).put("target", Json.text(session.target(), "label"));
        ArrayNode items = r.putArray("findings");
        advise(session, store, siblings, thresholds).forEach(f -> items.add(f.toJson()));
        return result;
    }
}
