// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.pulse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** TornadoPulse's figures as Plotly JSON (data + layout), the same charts as the Python edition. */
public final class Charts {
    private Charts() {}

    static final ObjectMapper M = new ObjectMapper();
    /** Kernel, Copy-In, Copy-Out, Dispatch, then the rest of a task graph's time, so a stacked bar adds up to its total. */
    public static final Map<String, String> COLORS = new LinkedHashMap<>();
    static {
        COLORS.put("Kernel", "#7A5CC0");
        COLORS.put("Copy-In", "#1F9E8F");
        COLORS.put("Copy-Out", "#B87A0A");
        COLORS.put("Dispatch", "#D0506A");
        COLORS.put("Compilation", "#3B7DD8");
        COLORS.put("Other", "#8C8696");
    }

    public static final Map<String, String> HELP = Map.of(
            "task_time", "Sum of kernel execution times per task over all executions and task-graph instances.",
            "memory", "Total and average copy-in bytes per task graph.",
            "power", "Average and maximum power usage reported by NVML (OpenCL/PTX) or Level Zero SYSMAN (SPIR-V).",
            "copy", "Time and number of host-to-device / device-to-host transfers and their share of total time.",
            "breakdown", "Total execution time per task graph: kernel, dispatch, copy-in, copy-out, compilation and the "
                    + "rest of TornadoVM's own work. Each bar adds up to the task graph's total; % are shares of it.",
            "task_graph", "Per-task time breakdown of one task graph.");

    public static final int TOP_TASKS = 25;

    static ObjectNode figure(String title) {
        ObjectNode fig = M.createObjectNode();
        fig.putArray("data");
        ObjectNode layout = fig.putObject("layout");
        if (title != null) layout.putObject("title").put("text", title);
        return fig;
    }

    static ArrayNode data(ObjectNode fig) { return (ArrayNode) fig.get("data"); }

    static ObjectNode layout(ObjectNode fig) { return (ObjectNode) fig.get("layout"); }

    static ArrayNode arr(List<?> values) { return M.valueToTree(values); }

    static ObjectNode bar(ObjectNode fig, String name, List<?> x, List<?> y) {
        ObjectNode t = data(fig).addObject();
        t.put("type", "bar");
        if (name != null) t.put("name", name);
        t.set("x", arr(x));
        t.set("y", arr(y));
        return t;
    }

    /** Few bars should not fill the whole width: one category takes about a third of it. */
    public static ObjectNode fitBars(ObjectNode fig) {
        Set<String> categories = new LinkedHashSet<>();
        for (var t : data(fig)) if ("bar".equals(t.path("type").asText()) && t.has("x")) t.get("x").forEach(v -> categories.add(v.asText()));
        int n = categories.size();
        if (n > 0 && !layout(fig).has("bargap")) layout(fig).put("bargap", n == 1 ? 0.7 : n <= 3 ? 0.55 : n <= 8 ? 0.35 : 0.2);
        return fig;
    }

    static List<Map<String, Object>> topTasks(ProfileData p, String unit, int top) {
        List<Map<String, Object>> rows = new ArrayList<>(p.perTaskKernelTime());
        rows.sort(Comparator.comparingDouble((Map<String, Object> r) -> (double) r.get("total_kernel_time")).reversed());
        rows.forEach(r -> r.put("time", ProfileData.convert((double) r.get("total_kernel_time"), unit)));
        if (rows.size() <= top) return rows;
        List<Map<String, Object>> rest = rows.subList(top, rows.size());
        Map<String, Object> other = new LinkedHashMap<>();
        other.put("Task Graph", "(other)");
        other.put("Task", rest.size() + " other tasks");
        other.put("total_kernel_time", rest.stream().mapToDouble(r -> (double) r.get("total_kernel_time")).sum());
        other.put("time", rest.stream().mapToDouble(r -> (double) r.get("time")).sum());
        other.put("_rest", rest.size());
        List<Map<String, Object>> out = new ArrayList<>(rows.subList(0, top));
        out.add(other);
        return out;
    }

    public static ObjectNode taskTimeBar(ProfileData p, String unit) {
        List<Map<String, Object>> rows = topTasks(p, unit, TOP_TASKS);
        int rest = rows.stream().mapToInt(r -> (int) r.getOrDefault("_rest", 0)).sum();
        ObjectNode fig = figure("Task Time Distribution" + (rest > 0 ? " (top " + TOP_TASKS + "; " + rest + " more as 'other')" : ""));
        Map<String, List<Map<String, Object>>> byGraph = new LinkedHashMap<>();
        rows.forEach(r -> byGraph.computeIfAbsent((String) r.get("Task Graph"), k -> new ArrayList<>()).add(r));
        byGraph.forEach((g, rs) -> {
            ObjectNode t = bar(fig, g, rs.stream().map(r -> r.get("Task")).toList(), rs.stream().map(r -> r.get("time")).toList());
            t.put("legendgroup", g).put("showlegend", true)
                    .put("hovertemplate", "Task Graph=" + g.replace("%", "%%") + "<br>Task=%{x}<br>Kernel time (" + unit + ")=%{y}<extra></extra>");
        });
        ObjectNode l = layout(fig);
        l.put("barmode", "relative");
        l.putObject("xaxis").put("categoryorder", "total descending").putObject("title").put("text", "Task");
        l.putObject("yaxis").putObject("title").put("text", "Kernel time (" + unit + ")");
        l.putObject("legend").putObject("title").put("text", "Task Graph");
        if (byGraph.size() > 12) l.put("showlegend", false);  // the task names on the axis say enough
        return fig;
    }

    public static ObjectNode taskTimePie(ProfileData p, String unit) {
        List<Map<String, Object>> rows = topTasks(p, unit, 12);
        ObjectNode fig = figure("Task Time Distribution (" + unit + ")");
        ObjectNode t = data(fig).addObject();
        t.put("type", "pie");
        t.set("labels", arr(rows.stream().map(r -> r.get("Task")).toList()));
        t.set("values", arr(rows.stream().map(r -> r.get("time")).toList()));
        t.put("textposition", "inside").put("textinfo", "percent");
        return fig;
    }

    public static ObjectNode memory(ProfileData p) {
        List<Map<String, Object>> summary = p.summary();
        ObjectNode fig = figure("Memory Usage Analysis");
        if (summary.isEmpty()) return fig;
        double total = summary.stream().mapToDouble(r -> (double) r.get("copy_in_bytes")).sum() / (1024 * 1024);
        bar(fig, "Total Memory", List.of("Memory Usage"), List.of(total));
        bar(fig, "Average Memory", List.of("Memory Usage"), List.of(total / summary.size()));
        layout(fig).put("barmode", "group").put("showlegend", true).putObject("yaxis").putObject("title").put("text", "Memory (MB)");
        return fig;
    }

    public static ObjectNode power(ProfileData p) {
        List<Map<String, Object>> summary = p.summary();
        ObjectNode fig = figure("Power Usage Analysis");
        if (summary.isEmpty()) return fig;
        double avg = summary.stream().mapToDouble(r -> (double) r.get("power_usage")).average().orElse(0);
        double max = summary.stream().mapToDouble(r -> (double) r.get("power_usage")).max().orElse(0);
        bar(fig, "Average Power", List.of("Power Usage"), List.of(avg));
        bar(fig, "Max Power", List.of("Power Usage"), List.of(max));
        layout(fig).put("barmode", "group").put("showlegend", true).putObject("yaxis").putObject("title").put("text", "Power (mW)");
        return fig;
    }

    public static ObjectNode copy(ProfileData p, String unit) {
        List<Map<String, Object>> rows = p.copyAnalysis();
        ObjectNode fig = figure("Copy-In/Copy-Out Time and Operations");
        List<Object> types = rows.stream().map(r -> r.get("Type")).toList();
        bar(fig, "Total Time", types, rows.stream().map(r -> (Object) ProfileData.convert((double) r.get("Total Time (ns)"), unit)).toList());
        bar(fig, "Num Operations", types, rows.stream().map(r -> r.get("Num Operations")).toList()).put("yaxis", "y2");
        ObjectNode l = layout(fig);
        l.put("barmode", "group");
        l.putObject("yaxis").putObject("title").put("text", "Time (" + unit + ")");
        ObjectNode y2 = l.putObject("yaxis2");
        y2.putObject("title").put("text", "Num Operations");
        y2.put("overlaying", "y").put("side", "right");
        return fig;
    }

    static String label(String component) { return component.equals("Other") ? "Other TornadoVM" : component; }

    public static ObjectNode breakdownStacked(ProfileData p, String unit) {
        List<Map<String, Object>> rows = p.executionBreakdown();
        ObjectNode fig = figure("Task Graph Execution Time Breakdown (" + unit + "): the bar is the total");
        List<Object> graphs = rows.stream().map(r -> r.get("Task Graph")).toList();
        COLORS.forEach((name, color) -> {
            List<Double> values = rows.stream().map(r -> (double) r.get(name + " Time")).toList();
            if (values.stream().noneMatch(v -> v > 0)) return;
            ObjectNode t = bar(fig, label(name), graphs, values.stream().map(v -> (Object) ProfileData.convert(v, unit)).toList());
            t.putObject("marker").put("color", color);
            t.put("hovertemplate", "<b>%{x}</b><br>" + label(name) + ": %{y:,.3f} " + unit + "<extra></extra>");
        });
        ObjectNode l = layout(fig);
        l.put("barmode", "stack");
        l.putObject("yaxis").putObject("title").put("text", "Time (" + unit + ")");
        l.putObject("xaxis").putObject("title").put("text", "Task Graph");
        return fitBars(fig);
    }

    public static ObjectNode breakdownSunburst(ProfileData p, String unit) {
        List<Map<String, Object>> rows = p.executionBreakdown();
        List<String> ids = new ArrayList<>(), labels = new ArrayList<>(), parents = new ArrayList<>(), colors = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String g = (String) r.get("Task Graph");
            double sum = 0;
            int start = ids.size();
            ids.add(g);
            labels.add(g);
            parents.add("");
            colors.add("#B3A9BF");
            values.add(0.0);
            for (Map.Entry<String, String> c : COLORS.entrySet()) {
                double v = (double) r.get(c.getKey() + " Time");
                if (v <= 0) continue;
                double t = ProfileData.convert(v, unit);
                ids.add(g + "/" + label(c.getKey()));
                labels.add(label(c.getKey()));
                parents.add(g);
                colors.add(c.getValue());
                values.add(t);
                sum += t;
            }
            if (sum <= 0) {
                for (int i = ids.size() - 1; i >= start; i--) { ids.remove(i); labels.remove(i); parents.remove(i); colors.remove(i); values.remove(i); }
            } else {
                values.set(start, sum);
            }
        }
        if (ids.isEmpty()) return figure("No execution-time components found");
        ObjectNode fig = figure("Total Execution Time Breakdown by Task Graph and Component");
        ObjectNode t = data(fig).addObject();
        t.put("type", "sunburst").put("branchvalues", "total");
        t.set("ids", arr(ids));
        t.set("labels", arr(labels));
        t.set("parents", arr(parents));
        t.set("values", arr(values));
        t.putObject("marker").set("colors", arr(colors));
        t.put("hovertemplate", "<b>%{label}</b><br>Time: %{value:,.2f} " + unit + "<br>% of Total: %{percentRoot:.1%}<extra></extra>")
                .put("textinfo", "label+percent entry");
        layout(fig).putObject("margin").put("t", 60).put("l", 0).put("r", 0).put("b", 0);
        return fig;
    }

    public static ObjectNode taskGraph(ProfileData p, String graph, String unit) {
        Map<String, Map<String, Double>> pivot = p.taskGraphBreakdown(graph);
        ObjectNode fig = figure(graph + ": time per task (" + unit + ")");
        List<Object> taskNames = new ArrayList<>(pivot.keySet());
        String[][] series = {{ProfileData.TASK_KERNEL_TIME, "Kernel", "Kernel Time"}, {ProfileData.COPY_IN_TIME, "Copy-In", "Copy-In Time"},
                {ProfileData.COPY_OUT_TIME, "Copy-Out", "Copy-Out Time"}, {ProfileData.DISPATCH_KERNEL_TIME, "Dispatch", "Dispatch Time"}};
        for (String[] s : series) {
            if (pivot.values().stream().noneMatch(m -> m.containsKey(s[0]))) continue;
            List<Object> y = new ArrayList<>();
            ArrayNode custom = M.createArrayNode();
            for (Map<String, Double> m : pivot.values()) {
                double v = m.getOrDefault(s[0], 0.0), tot = m.getOrDefault("Total", 0.0);
                y.add(ProfileData.convert(v, unit));
                custom.addArray().add(tot > 0 ? 100 * v / tot : 0);
            }
            ObjectNode t = bar(fig, s[2], taskNames, y);
            t.putObject("marker").put("color", COLORS.get(s[1]));
            t.set("customdata", custom);
            t.put("hovertemplate", "<b>%{x}</b><br>" + s[2] + ": %{y:,.2f} " + unit + "<br>% of Task: %{customdata[0]:.1f}%<extra></extra>");
        }
        ObjectNode l = layout(fig);
        l.put("barmode", "stack");
        l.putObject("yaxis").putObject("title").put("text", "Time (" + unit + ")");
        l.putObject("xaxis").putObject("title").put("text", "Task");
        return fitBars(fig);
    }

    /** Every whole-profile figure, keyed by view id. */
    public static Map<String, ObjectNode> all(ProfileData p, String unit) {
        Map<String, ObjectNode> f = new LinkedHashMap<>();
        f.put("task_time_bar", taskTimeBar(p, unit));
        f.put("task_time_pie", taskTimePie(p, unit));
        f.put("memory", memory(p));
        f.put("power", power(p));
        f.put("copy", copy(p, unit));
        f.put("breakdown_stacked", breakdownStacked(p, unit));
        f.put("breakdown_sunburst", breakdownSunburst(p, unit));
        f.values().forEach(Charts::fitBars);
        return f;
    }

    static final Map<String, Map<String, String>> THEME = Map.of(
            "light", Map.of("text", "#17151A", "muted", "#5E5866", "grid", "#E6E5E7"),
            "dark", Map.of("text", "#F1EFF3", "muted", "#B3A9BF", "grid", "#3A3442"));
    public static final List<String> COLORWAY = List.of("#7A5CC0", "#1F9E8F", "#B87A0A", "#D0506A", "#3B7DD8", "#5E9C2E");

    /** The app's look: transparent background, theme text and grid colours, the series palette. */
    public static ObjectNode themed(ObjectNode fig, String theme) {
        Map<String, String> t = THEME.get("dark".equals(theme) ? "dark" : "light");
        ObjectNode l = layout(fig);
        l.put("paper_bgcolor", "rgba(0,0,0,0)").put("plot_bgcolor", "rgba(0,0,0,0)").put("autosize", true);
        l.set("colorway", arr(COLORWAY));
        l.putObject("font").put("family", "system-ui, -apple-system, Segoe UI, Roboto, sans-serif").put("color", t.get("text"));
        ObjectNode own = l.has("margin") ? (ObjectNode) l.get("margin") : l.putObject("margin");
        for (Object[] side : new Object[][]{{"l", 50}, {"r", 20}, {"t", 50}, {"b", 50}}) {
            own.put((String) side[0], Math.max(own.path((String) side[0]).asInt(0), (int) side[1]));
        }
        fitBars(fig);
        for (String axis : List.of("xaxis", "yaxis", "yaxis2")) {
            if (axis.equals("yaxis2") && !l.has(axis)) continue;
            ObjectNode a = l.has(axis) ? (ObjectNode) l.get(axis) : l.putObject(axis);
            a.put("gridcolor", t.get("grid")).put("linecolor", t.get("grid")).put("zerolinecolor", t.get("grid"));
            if (!a.has("automargin")) a.put("automargin", true);  // as plotly_white/plotly_dark: long labels get room
        }
        ObjectNode hover = l.putObject("hoverlabel");
        hover.put("bgcolor", "dark".equals(theme) ? "#2B2731" : "#FFFFFF");
        hover.putObject("font").put("color", t.get("text"));
        if (l.has("title") && l.get("title").isObject()) ((ObjectNode) l.get("title")).putObject("font").put("color", t.get("text"));
        if (!l.has("legend")) l.putObject("legend");
        ((ObjectNode) l.get("legend")).putObject("font").put("color", t.get("text"));
        return fig;
    }

    /** Flame graph (icicle) from async-profiler collapsed stacks, limited to the heaviest frames (api.py _icicle). */
    public static ObjectNode icicle(String collapsed, int maxNodes) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String line : collapsed.split("\\r?\\n|\\r")) {
            int sp = line.lastIndexOf(' ');
            if (sp <= 0) continue;
            String stack = line.substring(0, sp), n = line.substring(sp + 1);
            if (n.isEmpty() || !n.chars().allMatch(Character::isDigit)) continue;
            long v = Long.parseLong(n);
            String[] frames = stack.split(";", -1);
            StringBuilder prefix = new StringBuilder();
            for (int depth = 0; depth < frames.length; depth++) {
                if (depth > 0) prefix.append(';');
                prefix.append(frames[depth]);
                counts.merge(prefix.toString(), v, Long::sum);
            }
        }
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort(Map.Entry.<String, Long>comparingByValue().reversed());  // stable: ties in first-seen order, as Counter.most_common
        Map<String, Long> keep = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : sorted.subList(0, Math.min(maxNodes, sorted.size()))) keep.put(e.getKey(), e.getValue());
        List<String> ids = new ArrayList<>(), labels = new ArrayList<>(), parents = new ArrayList<>();
        List<Long> values = new ArrayList<>();
        for (String k : keep.keySet()) {
            int cut = k.lastIndexOf(';');
            if (cut >= 0 && !keep.containsKey(k.substring(0, cut))) continue;
            ids.add(k);
            labels.add(k.substring(cut + 1));
            parents.add(cut >= 0 ? k.substring(0, cut) : "");
            values.add(keep.get(k));
        }
        ObjectNode fig = figure("async-profiler flame graph (heaviest frames)");
        ObjectNode t = data(fig).addObject();
        t.put("type", "icicle");
        t.set("ids", arr(ids));
        t.set("labels", arr(labels));
        t.set("parents", arr(parents));
        t.set("values", arr(values));
        t.put("branchvalues", "total");
        t.putObject("tiling").put("orientation", "v");
        t.put("hovertemplate", "%{label}<br>%{value} samples<extra></extra>");
        layout(fig).put("height", 600);
        return fig;
    }
}
