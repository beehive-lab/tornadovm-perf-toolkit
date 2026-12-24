// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Device comparison (the same application on several targets), its hints, and before/after. */
public final class Comparison {
    private Comparison() {}

    static final List<String> COMPONENTS = List.of("kernel_time", "copy_in_time", "copy_out_time", "dispatch_time", "compile_time");
    static final Map<String, String> DEVICE_TOOLS = Map.of("nvidia", "nsight-systems", "intel", "vtune", "amd", "rgp");

    static void putNum(ObjectNode o, String k, Double v) { if (v == null) o.putNull(k); else o.put(k, v); }

    static Double opt(JsonNode n, String f) { JsonNode v = n.get(f); return v == null || v.isNull() || !v.isNumber() ? null : v.asDouble(); }

    static ObjectNode row(Session s) {
        JsonNode target = s.target(), pulse = s.summaries().path("tornado-profiler"), totals = pulse.path("metrics");
        JsonNode jfr = s.summaries().path("jfr").path("metrics");
        double first = 0, warm = 0;
        for (JsonNode r : pulse.path("first_vs_warm")) {
            first += Advisor.num(r, "first");
            if (r.path("executions").asInt(0) > 1) warm += Advisor.num(r, "warm_mean");
        }
        double tg = Advisor.num(totals, "task_graph_time"), known = 0;
        for (String c : COMPONENTS) known += Advisor.num(totals, c);
        ObjectNode o = Json.object();
        o.put("session", s.id()).put("label", target.has("label") ? Json.text(target, "label") : s.name())
                .put("backend", Json.text(target, "backend")).put("vendor", Json.text(target, "vendor"))
                .put("device_type", Json.text(target, "device_type")).put("status", s.status());
        putNum(o, "wall_time_s", s.wallTime());
        putNum(o, "wall_time_cv", s.wallTimeCv());
        o.put("repetitions", s.wallTimes().size()).put("task_graph_time_ns", tg);
        for (String c : COMPONENTS) o.put(c + "_ns", Advisor.num(totals, c));
        o.put("other_time_ns", Math.max(tg - known, 0.0));
        putNum(o, "first_to_warm", warm > 0 ? first / warm : null);
        putNum(o, "gc_time_ms", opt(jfr, "gc_time_ms"));
        putNum(o, "power_mw", opt(totals, "power_mw"));
        putNum(o, "energy_j", opt(totals, "energy_j"));
        putNum(o, "jit_time_ms", opt(jfr, "jit_time_ms"));
        return o;
    }

    static double d(JsonNode r, String k) { return r.path(k).asDouble(0); }

    static boolean truthy(JsonNode r, String k) { JsonNode v = r.get(k); return v != null && !v.isNull() && v.asDouble() != 0; }

    public static ObjectNode compare(List<Session> sessions) {
        List<ObjectNode> rows = sessions.stream().map(Comparison::row).toList();
        ObjectNode baseline = rows.stream().filter(r -> Json.text(r, "backend").equals("java") && truthy(r, "wall_time_s")).findFirst().orElse(null);
        for (ObjectNode r : rows) {
            if (baseline != null && truthy(r, "wall_time_s")) r.put("speedup", d(baseline, "wall_time_s") / d(r, "wall_time_s"));
            else r.putNull("speedup");
        }
        ObjectNode o = Json.object();
        ArrayNode arr = o.putArray("rows");
        rows.forEach(arr::add);
        if (baseline == null) o.putNull("baseline"); else o.put("baseline", Json.text(baseline, "session"));
        o.set("hints", hints(rows));
        return o;
    }

    static final String ENERGY_BASIS = "TornadoVM's power reading x device time (kernels, transfers, dispatch; one-time compilation excluded)";

    static ObjectNode hint(String level, String target, String text) {
        ObjectNode h = Json.object();
        h.put("level", level).put("target", target).put("text", text);
        return h;
    }

    static List<ObjectNode> energyHint(List<ObjectNode> rows) {
        List<ObjectNode> rated = rows.stream().filter(r -> truthy(r, "energy_j")).toList();
        List<String> unrated = rows.stream().filter(r -> Json.text(r, "status").equals(Session.COMPLETED) && !truthy(r, "energy_j"))
                .map(r -> Json.text(r, "label")).toList();
        if (rated.isEmpty()) return List.of();
        String why = unrated.isEmpty() ? "" : " No power reading for " + String.join(", ", unrated) + ": TornadoVM reports power only for NVIDIA "
                + "GPUs (NVML) and Intel GPUs (Level Zero), not for plain Java or CPUs, so their energy cannot be compared.";
        if (rated.size() == 1) {
            ObjectNode r = rated.get(0);
            return List.of(hint("info", Json.text(r, "label"), "Energy: " + PyFormat.fixed(d(r, "energy_j"), 3) + " J at "
                    + PyFormat.fixed(d(r, "power_mw") / 1000, 1) + " W (estimate: " + ENERGY_BASIS + ")." + why));
        }
        ObjectNode best = rated.stream().min(Comparator.comparingDouble(r -> d(r, "energy_j"))).get();
        List<String> others = new ArrayList<>();
        for (ObjectNode r : rated) if (r != best) others.add(Json.text(r, "label") + " " + PyFormat.fixed(d(r, "energy_j"), 3) + " J");
        return List.of(hint("info", Json.text(best, "label"), "Most energy-efficient: " + Json.text(best, "label") + " ("
                + PyFormat.fixed(d(best, "energy_j"), 3) + " J; " + String.join(", ", others) + "; estimate: " + ENERGY_BASIS + ")." + why));
    }

    /** Hints that repeat a finding shown next to them (e.g. the first-run cost) are left out. */
    public static ArrayNode dropCovered(JsonNode hints, JsonNode advice) {
        ArrayNode out = Json.array();
        Set<String> found = new HashSet<>();
        if (advice != null) for (JsonNode run : advice.path("runs")) for (JsonNode f : run.path("findings")) found.add(Json.text(f, "id"));
        for (JsonNode h : hints) if (advice == null || !found.contains(Json.text(h, "finding"))) out.add(h);
        return out;
    }

    static double share(JsonNode r, String... components) {
        double total = d(r, "task_graph_time_ns");
        if (total <= 0) return 0;
        double s = 0;
        for (String c : components) s += d(r, c + "_ns");
        return s / total;
    }

    /** Rule-based observations: {level, target, text, action?, finding?}. */
    static ArrayNode hints(List<ObjectNode> rows) {
        ArrayNode out = Json.array();
        energyHint(rows).forEach(out::add);
        List<ObjectNode> timed = rows.stream().filter(r -> truthy(r, "wall_time_s")).toList();
        List<ObjectNode> accel = timed.stream().filter(r -> !Json.text(r, "backend").equals("java")).toList();
        ObjectNode baseline = timed.stream().filter(r -> Json.text(r, "backend").equals("java")).findFirst().orElse(null);
        if (!accel.isEmpty()) {
            ObjectNode best = accel.stream().min(Comparator.comparingDouble(r -> d(r, "wall_time_s"))).get();
            out.add(hint("info", Json.text(best, "label"), "Fastest target: " + Json.text(best, "label") + " (" + PyFormat.fixed(d(best, "wall_time_s"), 2) + " s)."));
            List<ObjectNode> gpus = accel.stream().filter(r -> Json.text(r, "device_type").equals("gpu")).toList();
            List<ObjectNode> cpus = accel.stream().filter(r -> Json.text(r, "device_type").equals("cpu")).toList();
            if (!gpus.isEmpty() && !cpus.isEmpty() && cpus.stream().mapToDouble(r -> d(r, "wall_time_s")).min().getAsDouble()
                    < gpus.stream().mapToDouble(r -> d(r, "wall_time_s")).min().getAsDouble()) {
                out.add(hint("warn", "", "The multi-core CPU beats every GPU at this input size: transfers and launch overheads outweigh GPU "
                        + "throughput. Try larger inputs or keep data on the device across iterations."));
            }
            if (baseline != null && accel.stream().allMatch(r -> d(r, "wall_time_s") >= d(baseline, "wall_time_s"))) {
                out.add(hint("warn", "", "Plain Java is faster than every accelerated run. Check the first-vs-warm ratio: short runs are "
                        + "dominated by JIT compilation of kernels."));
            }
        }
        for (ObjectNode r : rows) {
            if (!truthy(r, "task_graph_time_ns")) continue;
            String label = Json.text(r, "label");
            double transfer = share(r, "copy_in_time", "copy_out_time"), kernel = share(r, "kernel_time"), dispatch = share(r, "dispatch_time");
            if (transfer > 0.4) out.add(hint("warn", label, "Data transfers take " + PyFormat.pct0(transfer) + " of TornadoVM time. Transfer "
                    + "read-only data once (DataTransferMode.FIRST_EXECUTION), keep intermediate buffers on the device, or batch work into "
                    + "fewer task-graph executions."));
            if (kernel > 0.6) {
                String vendor = Json.text(r, "vendor");
                String tool = Json.text(r, "device_type").equals("gpu") ? DEVICE_TOOLS.get(vendor) : vendor.equals("intel") ? "vtune" : "uprof";
                ObjectNode h = hint("info", label, "Kernels take " + PyFormat.pct0(kernel) + " of TornadoVM time: optimize the kernels themselves.");
                if (tool == null) h.putNull("action"); else h.put("action", tool);
                out.add(h);
            }
            if (dispatch > 0.2) out.add(hint("warn", label, "Kernel dispatch takes " + PyFormat.pct0(dispatch) + ": many small kernels. Merge "
                    + "tasks or increase the work per kernel."));
            Double ftw = opt(r, "first_to_warm");
            if (ftw != null && !ftw.isNaN() && ftw > 5) {
                ObjectNode h = Json.object();
                h.put("level", "info").put("target", label).put("finding", "first-run-cost").put("text", "The first execution is "
                        + PyFormat.fixed(ftw, 0) + "x slower than warm executions (JIT compilation and first transfers). Compare steady-state "
                        + "numbers or warm up before measuring.");
                out.add(h);
            }
            Double gc = opt(r, "gc_time_ms");
            if (gc != null && gc != 0 && truthy(r, "wall_time_s") && gc / 1000 > 0.1 * d(r, "wall_time_s")) {
                out.add(hint("warn", label, "GC takes " + PyFormat.fixed(gc / 1000, 2) + " s: reduce host allocation (reuse TornadoVM arrays, avoid boxing)."));
            }
        }
        return out;
    }

    static final String[][] DIFF_METRICS = {{"wall_time_s", "Wall time (median)", "s"}, {"task_graph_time_ns", "TornadoVM task-graph time", "ns"},
            {"kernel_time_ns", "Kernel time", "ns"}, {"copy_in_time_ns", "Copy-in time", "ns"}, {"copy_out_time_ns", "Copy-out time", "ns"},
            {"dispatch_time_ns", "Dispatch time", "ns"}, {"compile_time_ns", "Compilation time", "ns"}, {"gc_time_ms", "GC time", "ms"}};

    /** Before/after comparison of two runs (lower is better for every metric). */
    public static ObjectNode diff(Session before, Session after) {
        ObjectNode b = row(before), a = row(after);
        ArrayNode rows = Json.array();
        ObjectNode wall = null;
        for (String[] m : DIFF_METRICS) {
            Double oldV = opt(b, m[0]), newV = opt(a, m[0]);
            if (m[0].endsWith("_ns")) {  // without TornadoVM's profiler its times are missing, not zero
                if (!before.summaries().has("tornado-profiler")) oldV = null;
                if (!after.summaries().has("tornado-profiler")) newV = null;
            }
            if ((oldV == null || oldV == 0) && (newV == null || newV == 0)) continue;
            Double change = oldV != null && oldV != 0 && newV != null ? (newV - oldV) / oldV : null;
            ObjectNode r = rows.addObject();
            r.put("metric", m[1]).put("unit", m[2]);
            putNum(r, "before", oldV);
            putNum(r, "after", newV);
            putNum(r, "change", change);
            if (change == null || Math.abs(change) < 0.03) r.putNull("verdict"); else r.put("verdict", change < 0 ? "better" : "worse");
            if (wall == null && m[1].startsWith("Wall")) wall = r;
        }
        Map<String, Double> tb = new LinkedHashMap<>(), ta = new LinkedHashMap<>();
        before.summaries().path("tornado-profiler").path("kernels").forEach(k -> tb.put(Json.text(k, "name"), k.path("time_ns").asDouble()));
        after.summaries().path("tornado-profiler").path("kernels").forEach(k -> ta.put(Json.text(k, "name"), k.path("time_ns").asDouble()));
        LinkedHashSet<String> names = new LinkedHashSet<>(tb.keySet());
        names.addAll(ta.keySet());
        ArrayNode tasks = Json.array();
        for (String t : names) {
            ObjectNode r = tasks.addObject();
            r.put("task", t);
            putNum(r, "before", tb.get(t));
            putNum(r, "after", ta.get(t));
            putNum(r, "change", tb.get(t) != null && tb.get(t) != 0 && ta.containsKey(t) ? (ta.get(t) - tb.get(t)) / tb.get(t) : null);
        }
        double noise = Math.max(before.wallTimeCv() == null ? 0 : before.wallTimeCv(), after.wallTimeCv() == null ? 0 : after.wallTimeCv());
        ObjectNode test = AgentStats.compareTimes(before.wallTimes(), after.wallTimes(), 0.03, 0.05);
        String summary = "Not enough data to compare.";
        if (wall != null && !wall.get("change").isNull()) {
            double change = wall.get("change").asDouble(), pct = Math.abs(change) * 100;
            String direction = change < 0 ? "improved" : "regressed";
            if (!test.get("significant").isNull()) { // 2 or more launches on each side: Welch's t-test
                double p = test.get("p_value").asDouble();
                String pv = p < 0.001 ? "p < 0.001" : "p = " + PyFormat.fixed(p, 3);
                String lo = PyFormat.fixed(test.get("ci95").get(0).asDouble(), 3), hi = PyFormat.fixed(test.get("ci95").get(1).asDouble(), 3);
                if (test.get("significant").asBoolean()) {
                    summary = "Wall time " + direction + " by " + PyFormat.fixed(pct, 1) + "%, a real change (" + pv + "; after/before "
                            + PyFormat.fixed(test.get("ratio").asDouble(), 3) + ", 95% interval " + lo + " to " + hi + ").";
                } else if (p < 0.05) {
                    summary = "Wall time changed by " + PyFormat.fixed(pct, 1) + "%: real (" + pv + ") but under 3%.";
                } else {
                    summary = "Wall time changed by " + PyFormat.fixed(pct, 1) + "%, not distinguishable from noise (" + pv
                            + "; 95% interval of after/before " + lo + " to " + hi + "); repeat with more repetitions.";
                }
            } else if (noise != 0 && pct / 100 < 2 * noise) {
                summary = "Wall time changed by " + PyFormat.fixed(pct, 1) + "%, within measurement noise (variation " + PyFormat.pct0(noise)
                        + "); repeat with more repetitions.";
            } else {
                summary = "Wall time " + direction + " by " + PyFormat.fixed(pct, 1) + "%.";
            }
        }
        ObjectNode o = Json.object();
        o.put("before", before.id()).put("after", after.id());
        o.set("rows", rows);
        o.set("tasks", tasks);
        // a failed or cancelled side: say so, rather than explain differences that are not measurements
        ObjectNode unfinished = Json.object();
        List<String> said = new ArrayList<>();
        for (Object[] side : new Object[][]{{"before", before}, {"after", after}}) {
            Session x = (Session) side[1];
            if (!x.status().equals("failed") && !x.status().equals("cancelled")) continue;
            String cause = x.message().split(" Last output:", 2)[0].strip(); // the cause, not the program's output
            unfinished.putObject((String) side[0]).put("status", x.status()).put("message", cause);
            said.add("The " + side[0] + " session " + x.id() + " " + x.status() + (cause.isEmpty() ? "." : ": " + cause));
        }
        if (!unfinished.isEmpty()) {
            o.set("rows", Json.array());
            o.set("tasks", Json.array());
            o.put("summary", String.join(" ", said) + " Nothing to compare: run it again.");
            o.set("test", test);
            o.set("unfinished", unfinished);
            return o;
        }
        // Different tools: each profiler adds its own overhead (Nsight's tracing, the bytecode log, JFR), so a change can come
        // from the tools rather than the program.
        List<String> toolsBefore = new ArrayList<>(before.tools()), toolsAfter = new ArrayList<>(after.tools());
        java.util.Collections.sort(toolsBefore);
        java.util.Collections.sort(toolsAfter);
        if (!toolsBefore.equals(toolsAfter)) {
            summary = summary + " The runs used different tools (before: " + (toolsBefore.isEmpty() ? "none" : String.join(", ", toolsBefore))
                    + "; after: " + (toolsAfter.isEmpty() ? "none" : String.join(", ", toolsAfter))
                    + "): profilers add their own overhead, so compare runs made with the same goal.";
        }
        o.put("summary", summary);
        o.set("test", test);
        if (!toolsBefore.equals(toolsAfter)) {
            ObjectNode tools = Json.object();
            tools.set("before", Json.toArray(toolsBefore));
            tools.set("after", Json.toArray(toolsAfter));
            o.set("tools", tools);
        }
        // Different tool options (--tool-option): they change what a profiler records and its overhead (Nsight's osrt trace took a
        // run from 17 s to 34 s), so a change can come from them
        List<String> optionsBefore = toolOptions(before), optionsAfter = toolOptions(after);
        if (!optionsBefore.equals(optionsAfter)) {
            ObjectNode opts = o.putObject("tool_options");
            opts.set("before", Json.toArray(optionsBefore));
            opts.set("after", Json.toArray(optionsAfter));
            summary = summary + " The runs used different tool options (before: " + (optionsBefore.isEmpty() ? "none" : String.join(", ", optionsBefore))
                    + "; after: " + (optionsAfter.isEmpty() ? "none" : String.join(", ", optionsAfter))
                    + "): they change what the profilers record and their overhead, so compare runs made with the same options.";
            o.put("summary", summary);
        }
        // NVIDIA GPUs (GpuState): kernel times follow the GPU's power and thermal state, so diff says so when the two runs worked in
        // different states. A laptop GPU at its power limit in both is the same state.
        ObjectNode condB = GpuState.condition(before.json().get("environment")), condA = GpuState.condition(after.json().get("environment"));
        if (condB != null && condA != null && GpuState.statesDiffer(condB, condA)) {
            ObjectNode held = Json.object();
            if (!condB.path("held").isEmpty()) held.set("before", condB.get("held"));
            if (!condA.path("held").isEmpty()) held.set("after", condA.get("held"));
            if (!held.isEmpty()) o.set("gpu_throttled_s", held);
            ObjectNode state = o.putObject("gpu_state");
            state.set("before", condB);
            state.set("after", condA);
            summary = summary + " The GPU worked in a different state in the two runs (before: " + GpuState.describe(condB) + "; after: "
                    + GpuState.describe(condA) + "): its clock follows its power and temperature limits, so compare runs made in the same "
                    + "state (on mains power, cool).";
            o.put("summary", summary);
        }
        // per-device locks (TORNADO_PERF_LOCK_SCOPE=device): measurements on other devices overlapped a side
        ObjectNode concurrent = Json.object();
        List<String> sides = new ArrayList<>();
        for (Object[] side : new Object[][]{{"before", before}, {"after", after}}) {
            JsonNode runs = ((Session) side[1]).json().path("environment").path("concurrent");
            if (!runs.isArray() || runs.isEmpty()) continue;
            concurrent.set((String) side[0], runs);
            java.util.TreeSet<String> devices = new java.util.TreeSet<>();
            runs.forEach(r -> devices.add(r.path("device").asText("?")));
            sides.add(side[0] + ": " + String.join(", ", devices));
        }
        if (!concurrent.isEmpty()) {
            o.set("concurrent", concurrent);
            o.put("summary", summary + " Measured while other devices were measuring (" + String.join("; ", sides)
                    + "): they share the CPU, memory and PCIe, so the numbers may be disturbed.");
        }
        return o;
    }

    /** A session's tool options as sorted {@code tool.key=value} strings. */
    static List<String> toolOptions(Session s) {
        JsonNode opts = s.json().path("config").path("tool_options");
        java.util.TreeMap<String, java.util.TreeMap<String, String>> sorted = new java.util.TreeMap<>();
        opts.fields().forEachRemaining(t -> t.getValue().fields().forEachRemaining(k ->
                sorted.computeIfAbsent(t.getKey(), x -> new java.util.TreeMap<>()).put(k.getKey(), k.getValue().asText())));
        List<String> out = new ArrayList<>();
        sorted.forEach((tool, keys) -> keys.forEach((k, v) -> out.add(tool + "." + k + "=" + v)));
        return out;
    }
}
