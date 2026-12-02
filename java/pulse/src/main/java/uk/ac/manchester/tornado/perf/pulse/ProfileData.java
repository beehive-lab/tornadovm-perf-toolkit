// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.pulse;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * TornadoVM profiler output (--dumpProfiler: one JSON object per task-graph execution), as
 * statistics per (task graph, task, metric), task metadata and one record per execution.
 * All times are in nanoseconds. A port of TornadoPulse's ProfileData.
 */
public final class ProfileData {
    public static final Map<String, Double> TIME_FACTORS = Map.of("ns", 1.0, "us", 1e-3, "ms", 1e-6, "sec", 1e-9);
    public static final String TOTAL_TASK_GRAPH_TIME = "TOTAL_TASK_GRAPH_TIME", TOTAL_KERNEL_TIME = "TOTAL_KERNEL_TIME",
            TOTAL_DISPATCH_KERNEL_TIME = "TOTAL_DISPATCH_KERNEL_TIME", COPY_IN_TIME = "COPY_IN_TIME",
            COPY_OUT_TIME = "COPY_OUT_TIME", TOTAL_COPY_IN_SIZE_BYTES = "TOTAL_COPY_IN_SIZE_BYTES",
            TASK_KERNEL_TIME = "TASK_KERNEL_TIME", DISPATCH_KERNEL_TIME = "DISPATCH_KERNEL_TIME", POWER_USAGE_MW = "POWER_USAGE_mW";
    public static final List<String> COMPILE_METRICS = List.of("TOTAL_GRAAL_COMPILE_TIME", "TOTAL_DRIVER_COMPILE_TIME",
            "TOTAL_BYTE_CODE_GENERATION");
    public static final List<String> TASK_META_KEYS = List.of("BACKEND", "METHOD", "DEVICE_ID", "DEVICE");
    public static final List<String> CSV_COLUMNS = List.of("Task Graph", "Task", "Metric", "Count", "Mean", "GeoMean",
            "Median", "CV(%)", "Min", "Max");

    public record Stat(String graph, String task, String metric, int count, double mean, double geomean, double median,
                       double cv, double min, double max) {
        double total() { return mean * count; }
    }

    /** One task-graph execution: graph name, its iteration, numeric top-level metrics. */
    public record Execution(String graph, int iteration, Map<String, Double> metrics) {}

    public final List<Stat> stats;
    public final List<Map<String, String>> tasks;  // Task Graph, Task, BACKEND, METHOD, DEVICE_ID, DEVICE
    public final List<Execution> records;
    public final int instances;

    ProfileData(List<Stat> stats, List<Map<String, String>> tasks, List<Execution> records, int instances) {
        this.stats = stats;
        this.tasks = tasks;
        this.records = records;
        this.instances = instances;
    }

    // -- loading -------------------------------------------------------------------------------------

    public static ProfileData fromFile(Path path) throws IOException {
        return fromText(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static ProfileData fromText(String text) {
        if (text.stripLeading().startsWith("Task Graph,")) return fromCsv(text);
        List<JsonNode> objects = parseJsonText(text);
        if (objects.isEmpty()) throw new IllegalArgumentException("No TornadoVM profiler records found in the input");
        List<Stat> stats = new ArrayList<>();
        // per graph, in order of first appearance: overall metric -> values; task -> metric -> values
        Map<String, Map<String, List<Double>>> overall = new LinkedHashMap<>();
        Map<String, Map<String, Map<String, List<Double>>>> perTask = new LinkedHashMap<>();
        Map<String, Map<String, String>> meta = new LinkedHashMap<>();
        Map<String, Integer> iterations = new LinkedHashMap<>();
        List<Execution> records = new ArrayList<>();
        int instances = 0;
        for (JsonNode obj : objects) {
            Iterator<Map.Entry<String, JsonNode>> graphs = obj.fields();
            while (graphs.hasNext()) {
                Map.Entry<String, JsonNode> g = graphs.next();
                instances++;
                String graph = g.getKey();
                Map<String, List<Double>> top = overall.computeIfAbsent(graph, k -> new LinkedHashMap<>());
                Map<String, Map<String, List<Double>>> tasks = perTask.computeIfAbsent(graph, k -> new LinkedHashMap<>());
                Map<String, Double> numeric = new LinkedHashMap<>();
                Iterator<Map.Entry<String, JsonNode>> fields = g.getValue().fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> f = fields.next();
                    JsonNode v = f.getValue();
                    if (v.isObject()) {
                        String task = f.getKey();
                        Map<String, List<Double>> tm = tasks.computeIfAbsent(task, k -> new LinkedHashMap<>());
                        Map<String, String> m = meta.computeIfAbsent(graph + "\u0000" + task, k -> {
                            Map<String, String> row = new LinkedHashMap<>();
                            row.put("Task Graph", graph);
                            row.put("Task", task);
                            for (String key : TASK_META_KEYS) row.put(key, v.has(key) ? v.get(key).asText() : "");
                            return row;
                        });
                        Iterator<Map.Entry<String, JsonNode>> tf = v.fields();
                        while (tf.hasNext()) {
                            Map.Entry<String, JsonNode> e = tf.next();
                            if (TASK_META_KEYS.contains(e.getKey())) continue;
                            Double d = number(e.getValue());
                            if (d != null) tm.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(d);
                        }
                        if (m.isEmpty()) meta.remove(graph + "\u0000" + task);
                    } else {
                        Double d = number(v);
                        if (d != null) {
                            top.computeIfAbsent(f.getKey(), k -> new ArrayList<>()).add(d);
                            numeric.put(f.getKey(), d);
                        }
                    }
                }
                int it = iterations.getOrDefault(graph, 0);
                iterations.put(graph, it + 1);
                records.add(new Execution(graph, it, numeric));
            }
        }
        for (String graph : overall.keySet()) {
            overall.get(graph).forEach((metric, values) -> stats.add(stat(graph, "OVERALL", metric, values)));
            perTask.get(graph).forEach((task, metrics) -> metrics.forEach((metric, values) -> stats.add(stat(graph, task, metric, values))));
        }
        return new ProfileData(stats, new ArrayList<>(meta.values()), records, instances);
    }

    /** float(value) as in Python: numbers and numeric strings; other values (method names) are not metrics. */
    static Double number(JsonNode v) {
        if (v.isNumber()) return v.asDouble();
        if (v.isTextual()) {
            try {
                return Double.valueOf(v.asText().strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (v.isBoolean()) return v.asBoolean() ? 1.0 : 0.0;
        return null;
    }

    /** JSON objects one after another (blank lines between them optional); trailing commas tolerated. */
    static List<JsonNode> parseJsonText(String content) {
        String text = content.replace("\r\n", "\n").replace(",\n}", "\n}").replace(",\n]", "\n]")
                .replace(",}", "}").replace(",]", "]");
        ObjectMapper mapper = new ObjectMapper();
        JsonFactory factory = mapper.getFactory();
        List<JsonNode> out = new ArrayList<>();
        int idx = 0, n = text.length();
        while (idx < n) {
            while (idx < n && text.charAt(idx) != '{' && text.charAt(idx) != '[') idx++;
            if (idx >= n) break;
            try (JsonParser p = factory.createParser(text.substring(idx))) {
                JsonNode node = mapper.readTree(p);
                long end = p.currentLocation().getCharOffset();
                if (node != null && node.isObject()) out.add(node);
                idx += (int) Math.max(1, end);
            } catch (IOException e) {
                int next = text.indexOf("\n{", idx + 1);  // skip to the next object
                if (next < 0) break;
                idx = next + 1;
            }
        }
        return out;
    }

    static Stat stat(String graph, String task, String metric, List<Double> values) {
        int count = values.size();
        double[] v = values.stream().mapToDouble(Double::doubleValue).toArray();
        double mean = Arrays.stream(v).average().orElse(Double.NaN);
        double[] sorted = v.clone();
        Arrays.sort(sorted);
        double median = count == 0 ? Double.NaN : count % 2 == 1 ? sorted[count / 2] : (sorted[count / 2 - 1] + sorted[count / 2]) / 2;
        double var = 0;
        for (double x : v) var += (x - mean) * (x - mean);
        double std = count == 0 ? Double.NaN : Math.sqrt(var / count);  // population (numpy.std)
        double cv = mean != 0 ? std / mean * 100 : Double.NaN;
        double logSum = 0;
        int positive = 0;
        for (double x : v) if (x > 0) { logSum += Math.log(x); positive++; }
        double geomean = positive == 0 ? Double.NaN : Math.exp(logSum / positive);
        return new Stat(graph, task, metric, count, mean, geomean, median, cv,
                count == 0 ? Double.NaN : sorted[0], count == 0 ? Double.NaN : sorted[count - 1]);
    }

    public static ProfileData fromCsv(String text) {
        String[] lines = text.strip().split("\\R");
        List<String> header = splitCsv(lines[0]);
        for (String need : List.of("Task Graph", "Task", "Metric", "Count", "Mean")) {
            if (!header.contains(need)) throw new IllegalArgumentException("CSV is missing column: " + need);
        }
        List<Stat> stats = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            List<String> c = splitCsv(lines[i]);
            java.util.function.Function<String, Double> num = name -> {
                int j = header.indexOf(name);
                if (j < 0 || j >= c.size() || c.get(j).isBlank()) return Double.NaN;
                return Double.parseDouble(c.get(j));
            };
            stats.add(new Stat(c.get(header.indexOf("Task Graph")), c.get(header.indexOf("Task")), c.get(header.indexOf("Metric")),
                    (int) Math.round(num.apply("Count")), num.apply("Mean"), num.apply("GeoMean"), num.apply("Median"),
                    num.apply("CV(%)"), num.apply("Min"), num.apply("Max")));
        }
        return new ProfileData(stats, List.of(), List.of(), 0);
    }

    static List<String> splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                else if (ch == '"') quoted = false;
                else cur.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out;
    }

    public String toCsv() {
        StringBuilder sb = new StringBuilder(String.join(",", CSV_COLUMNS)).append('\n');
        for (Stat s : stats) {
            sb.append(csv(s.graph())).append(',').append(csv(s.task())).append(',').append(csv(s.metric())).append(',')
                    .append(s.count()).append(',').append(num(s.mean())).append(',').append(num(s.geomean())).append(',')
                    .append(num(s.median())).append(',').append(num(s.cv())).append(',').append(num(s.min())).append(',')
                    .append(num(s.max())).append('\n');
        }
        return sb.toString();
    }

    private static String csv(String v) {
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    private static String num(double v) { return Double.isNaN(v) ? "" : String.valueOf(v); }

    // -- helpers -------------------------------------------------------------------------------------

    double total(String metric, boolean overallOnly, String graph) {
        double sum = 0;
        for (Stat s : stats) {
            if (!s.metric().equals(metric)) continue;
            if (overallOnly && !s.task().equals("OVERALL")) continue;
            if (graph != null && !s.graph().equals(graph)) continue;
            if (!Double.isNaN(s.mean())) sum += s.total();
        }
        return sum;
    }

    double total(String metric) { return total(metric, true, null); }

    public List<String> taskGraphs() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        stats.forEach(s -> out.add(s.graph()));
        return new ArrayList<>(out);
    }

    private List<String> metaValues(String key) {
        TreeSet<String> out = new TreeSet<>();
        tasks.forEach(t -> { String v = t.getOrDefault(key, ""); if (!v.isEmpty()) out.add(v); });
        return new ArrayList<>(out);
    }

    public List<String> devices() { return metaValues("DEVICE"); }

    public List<String> backends() { return metaValues("BACKEND"); }

    // -- analyses (ns) -------------------------------------------------------------------------------

    public Map<String, Double> totals() {
        Map<String, Double> t = new LinkedHashMap<>();
        t.put("task_graph_time", total(TOTAL_TASK_GRAPH_TIME));
        t.put("kernel_time", total(TOTAL_KERNEL_TIME));
        t.put("dispatch_time", total(TOTAL_DISPATCH_KERNEL_TIME));
        t.put("copy_in_time", total(COPY_IN_TIME));
        t.put("copy_out_time", total(COPY_OUT_TIME));
        t.put("compile_time", COMPILE_METRICS.stream().mapToDouble(this::total).sum());
        t.put("copy_in_bytes", total(TOTAL_COPY_IN_SIZE_BYTES));
        return t;
    }

    /** One row per task graph. */
    public List<Map<String, Object>> summary() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String g : taskGraphs()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("task_graph", g);
            r.put("total_task_graph_time", total(TOTAL_TASK_GRAPH_TIME, true, g));
            r.put("total_kernel_time", total(TOTAL_KERNEL_TIME, true, g));
            r.put("total_dispatch_time", total(TOTAL_DISPATCH_KERNEL_TIME, true, g));
            r.put("copy_in_bytes", total(TOTAL_COPY_IN_SIZE_BYTES, true, g));
            double[] power = stats.stream().filter(s -> s.graph().equals(g) && s.metric().equals(POWER_USAGE_MW))
                    .mapToDouble(Stat::mean).toArray();
            r.put("power_usage", power.length == 0 ? 0.0 : Arrays.stream(power).average().orElse(0));
            rows.add(r);
        }
        return rows;
    }

    /** Total kernel time per (task graph, task), in order of appearance. */
    public List<Map<String, Object>> perTaskKernelTime() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Stat s : stats) {
            if (!s.metric().equals(TASK_KERNEL_TIME)) continue;
            Map<String, Object> r = rows.computeIfAbsent(s.graph() + "\u0000" + s.task(), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("Task Graph", s.graph());
                m.put("Task", s.task());
                m.put("total_kernel_time", 0.0);
                return m;
            });
            r.put("total_kernel_time", (double) r.get("total_kernel_time") + s.total());
        }
        return new ArrayList<>(rows.values());
    }

    public List<Map<String, Object>> copyAnalysis() {
        double total = total(TOTAL_TASK_GRAPH_TIME);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String[] lm : new String[][]{{"Copy-In", COPY_IN_TIME}, {"Copy-Out", COPY_OUT_TIME}}) {
            double time = 0;
            long ops = 0;
            for (Stat s : stats) if (s.metric().equals(lm[1])) { time += s.total(); ops += s.count(); }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("Type", lm[0]);
            r.put("Total Time (ns)", time);
            r.put("Num Operations", ops);
            r.put("% of Total Exec Time", total > 0 ? Math.round(time / total * 100 * 100) / 100.0 : 0.0);
            rows.add(r);
        }
        return rows;
    }

    public static final List<String> COMPONENTS = List.of("Kernel", "Dispatch", "Copy-In", "Copy-Out", "Compilation", "Other");

    public List<Map<String, Object>> executionBreakdown() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String g : taskGraphs()) {
            double total = total(TOTAL_TASK_GRAPH_TIME, true, g);
            Map<String, Double> parts = new LinkedHashMap<>();
            parts.put("Kernel", total(TOTAL_KERNEL_TIME, true, g));
            parts.put("Dispatch", total(TOTAL_DISPATCH_KERNEL_TIME, true, g));
            parts.put("Copy-In", total(COPY_IN_TIME, true, g));
            parts.put("Copy-Out", total(COPY_OUT_TIME, true, g));
            parts.put("Compilation", COMPILE_METRICS.stream().mapToDouble(m -> total(m, true, g)).sum());
            double known = parts.values().stream().mapToDouble(Double::doubleValue).sum();
            parts.put("Other", Math.max(0, total - known));  // TornadoVM's own work: interpreter, waiting, ...
            double denominator = total > 0 ? total : parts.values().stream().mapToDouble(Double::doubleValue).sum();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("Task Graph", g);
            r.put("Total Time", total);
            parts.forEach((name, v) -> {
                r.put(name + " Time", v);
                r.put(name + " %", denominator > 0 ? Math.round(v / denominator * 100 * 100) / 100.0 : 0.0);
            });
            rows.add(r);
        }
        return rows;
    }

    public static final List<String> TASK_GRAPH_METRICS = List.of(TASK_KERNEL_TIME, COPY_IN_TIME, COPY_OUT_TIME, DISPATCH_KERNEL_TIME);

    /** Per task of one graph: metric -> total time (ns), and "Total". */
    public Map<String, Map<String, Double>> taskGraphBreakdown(String graph) {
        Map<String, Map<String, Double>> out = new LinkedHashMap<>();
        for (Stat s : stats) {
            if (!s.graph().equals(graph) || s.task().equals("OVERALL") || !TASK_GRAPH_METRICS.contains(s.metric())) continue;
            out.computeIfAbsent(s.task(), k -> new LinkedHashMap<>()).merge(s.metric(), s.total(), Double::sum);
        }
        // pandas' pivot_table sorts the index
        Map<String, Map<String, Double>> sorted = new java.util.TreeMap<>(out);
        sorted.values().forEach(m -> m.put("Total", TASK_GRAPH_METRICS.stream().mapToDouble(k -> m.getOrDefault(k, 0.0)).sum()));
        return sorted;
    }

    /** Per task graph: first execution vs. the mean of later ones (the first includes the JIT compilation). */
    public List<Map<String, Object>> firstVsWarm() {
        Map<String, List<Double>> byGraph = new LinkedHashMap<>();
        boolean any = records.stream().anyMatch(r -> r.metrics().containsKey(TOTAL_TASK_GRAPH_TIME));
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!any) return rows;
        for (Execution e : records) {
            Double v = e.metrics().get(TOTAL_TASK_GRAPH_TIME);
            byGraph.computeIfAbsent(e.graph(), k -> new ArrayList<>()).add(v == null || v.isNaN() ? 0.0 : v);
        }
        byGraph.forEach((g, values) -> {
            List<Double> warm = values.subList(1, values.size());
            double warmMean = warm.isEmpty() ? Double.NaN : warm.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("Task Graph", g);
            r.put("executions", values.size());
            r.put("first", values.get(0));
            r.put("warm_mean", warmMean);
            r.put("first_to_warm", !warm.isEmpty() && warmMean > 0 ? values.get(0) / warmMean : Double.NaN);
            rows.add(r);
        });
        return rows;
    }

    /** Per task: Java method, device, backend and total kernel time (for correlation). */
    public List<Map<String, Object>> kernels() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> k : perTaskKernelTime()) {
            Map<String, Object> r = new LinkedHashMap<>(k);
            Map<String, String> meta = tasks.stream().filter(t -> t.get("Task Graph").equals(k.get("Task Graph"))
                    && t.get("Task").equals(k.get("Task"))).findFirst().orElse(Map.of());
            for (String key : TASK_META_KEYS) r.put(key, meta.getOrDefault(key, ""));
            out.add(r);
        }
        return out;
    }

    public static double convert(double ns, String unit) {
        return ns * TIME_FACTORS.getOrDefault(unit.toLowerCase(Locale.ROOT), 1e-6);
    }
}
