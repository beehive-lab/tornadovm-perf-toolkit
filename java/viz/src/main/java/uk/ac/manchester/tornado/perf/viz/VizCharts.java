// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.viz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** TornadoViz's charts as Plotly JSON (the same figures as the Python edition). */
public final class VizCharts {
    private VizCharts() {}

    static final ObjectMapper M = new ObjectMapper();
    public static final String MEMORY_TIMELINE_HELP = "Memory operations across task graphs. Vertical lines separate task graphs; "
            + "green = allocation, blue = host-to-device, purple = device-to-host, red = deallocation, "
            + "orange = device buffer. Dot size is proportional to the amount of memory involved.";
    static final int MAX_BOUNDARY_LINES = 500, MAX_BOUNDARY_LABELS = 50, LABELS_SHOWN = 8;

    static ObjectNode fig() {
        ObjectNode f = M.createObjectNode();
        f.putArray("data");
        f.putObject("layout");
        return f;
    }

    static ArrayNode data(ObjectNode f) { return (ArrayNode) f.get("data"); }

    static ObjectNode layout(ObjectNode f) { return (ObjectNode) f.get("layout"); }

    static ArrayNode arr(List<?> v) { return M.valueToTree(v); }

    static String grouped(long v) { return String.format(java.util.Locale.ROOT, "%,d", v); }

    static ObjectNode title(ObjectNode layout, String text, int size) {
        ObjectNode t = layout.putObject("title");
        t.put("text", text).put("y", 0.95).put("x", 0.5).put("xanchor", "center").put("yanchor", "top");
        t.putObject("font").put("size", size);
        return t;
    }

    /**
     * Vertical lines with labels; above MAX_BOUNDARY_LINES none, above MAX_BOUNDARY_LABELS without labels
     * (the browser takes minutes for thousands of shapes). Returns a note naming what was left out, or null.
     */
    static String addVlines(ObjectNode f, List<Object[]> lines, String dash, String color, int fontSize, String position, String what) {
        if (lines.size() > MAX_BOUNDARY_LINES) return grouped(lines.size()) + " " + what + " boundaries not drawn";
        String note = lines.size() > MAX_BOUNDARY_LABELS ? grouped(lines.size()) + " " + what + " boundaries drawn without labels" : null;
        boolean top = position.equals("top");
        ObjectNode l = layout(f);
        ArrayNode shapes = l.has("shapes") ? (ArrayNode) l.get("shapes") : l.putArray("shapes");
        for (Object[] line : lines) {
            ObjectNode s = shapes.addObject();
            s.put("type", "line").put("xref", "x").put("yref", "paper");
            s.set("x0", M.valueToTree(line[0]));
            s.set("x1", M.valueToTree(line[0]));
            s.put("y0", 0).put("y1", 1);
            s.putObject("line").put("dash", dash).put("color", color).put("width", 2);
        }
        int step = Math.max(1, (lines.size() + LABELS_SHOWN - 1) / LABELS_SHOWN);
        int added = 0;
        if (note == null) {
            ArrayNode ann = l.has("annotations") ? (ArrayNode) l.get("annotations") : l.putArray("annotations");
            for (int i = 0; i < lines.size(); i++) {
                if (i % step != 0) continue;
                ObjectNode a = ann.addObject();
                a.set("x", M.valueToTree(lines.get(i)[0]));
                a.put("xref", "x").put("y", top ? 1 : 0).put("yref", "paper").put("text", String.valueOf(lines.get(i)[1])).put("showarrow", false)
                        .put("yanchor", top ? "bottom" : "top").put("xanchor", "left").put("textangle", -35);
                a.putObject("font").put("size", fontSize);
                added++;
            }
        }
        if (added > 0) {  // room for the slanted names, above the plot (under the title) or below it
            ObjectNode margin = l.has("margin") ? (ObjectNode) l.get("margin") : l.putObject("margin");
            if (top) {
                margin.put("t", Math.max(margin.path("t").asInt(0), 130));
                ObjectNode t = l.has("title") ? (ObjectNode) l.get("title") : l.putObject("title");
                t.put("y", 0.98).put("yanchor", "top");
            } else {
                margin.put("b", Math.max(margin.path("b").asInt(0), 110));
            }
        }
        return note;
    }

    static String withNotes(String title, List<String> notes) {
        List<String> n = notes.stream().filter(x -> x != null && !x.isEmpty()).toList();
        return title + (n.isEmpty() ? "" : "<br><sup>" + String.join("; ", n) + "</sup>");
    }

    /** Task graphs and the objects they share: nodes are task graphs, edges point from producer to consumer. */
    public static ObjectNode dependencies(TornadoViz v) {
        ObjectNode f = fig();
        if (v.nodes.isEmpty()) {
            layout(f).putObject("title").put("text", "No task-graph dependencies found");
            return f;
        }
        Map<String, double[]> pos = springLayout(new ArrayList<>(v.nodes.keySet()), new ArrayList<>(v.edges.values()));
        List<Object> ex = new ArrayList<>(), ey = new ArrayList<>(), mx = new ArrayList<>(), my = new ArrayList<>();
        List<String> mt = new ArrayList<>();
        ArrayNode ann = layout(f).putArray("annotations");
        for (String[] e : v.edges.values()) {
            double[] a = pos.get(e[0]), b = pos.get(e[1]);
            ex.add(a[0]); ex.add(b[0]); ex.add(null);
            ey.add(a[1]); ey.add(b[1]); ey.add(null);
            mx.add((a[0] + b[0]) / 2);
            my.add((a[1] + b[1]) / 2);
            mt.add(e[0] + " → " + e[1] + "<br>" + e[2].replace("\n", "<br>"));
            ObjectNode n = ann.addObject();
            n.put("x", b[0]).put("y", b[1]).put("ax", a[0]).put("ay", a[1]).put("xref", "x").put("yref", "y").put("axref", "x").put("ayref", "y")
                    .put("showarrow", true).put("arrowhead", 3).put("arrowsize", 1.5).put("arrowwidth", 1.5)
                    .put("arrowcolor", "rgba(150,150,150,0.8)").put("standoff", 14);
        }
        ObjectNode lines = data(f).addObject();
        lines.put("type", "scatter").put("mode", "lines").put("hoverinfo", "skip").put("showlegend", false);
        lines.set("x", arr(ex));
        lines.set("y", arr(ey));
        lines.putObject("line").put("width", 1.5).put("color", "rgba(150,150,150,0.6)");
        ObjectNode mids = data(f).addObject();
        mids.put("type", "scatter").put("mode", "markers").put("hoverinfo", "text").put("showlegend", false);
        mids.set("x", arr(mx));
        mids.set("y", arr(my));
        mids.set("hovertext", arr(mt));
        mids.putObject("marker").put("size", 8).put("color", "rgba(150,150,150,0.4)");
        ObjectNode nodes = data(f).addObject();
        nodes.put("type", "scatter").put("mode", "markers+text").put("textposition", "top center").put("hoverinfo", "text").put("showlegend", false);
        List<Object> nx = new ArrayList<>(), ny = new ArrayList<>();
        List<String> text = new ArrayList<>(), hover = new ArrayList<>();
        v.nodes.forEach((id, d) -> {
            nx.add(pos.get(id)[0]);
            ny.add(pos.get(id)[1]);
            text.add(id);
            hover.add("<b>" + id + "</b><br>" + d[1] + " operations<br>tasks: " + d[0]);
        });
        nodes.set("x", arr(nx));
        nodes.set("y", arr(ny));
        nodes.set("text", arr(text));
        nodes.set("hovertext", arr(hover));
        ObjectNode marker = nodes.putObject("marker");
        marker.put("size", 22).put("color", "#3b82f6");
        marker.putObject("line").put("width", 2).put("color", "#1e3a8a");
        ObjectNode l = layout(f);
        l.putObject("title").put("text", "Task Graph Dependencies");
        l.putObject("xaxis").put("visible", false);
        l.putObject("yaxis").put("visible", false);
        l.putObject("margin").put("l", 10).put("r", 10).put("t", 50).put("b", 10);
        return f;
    }

    /** Fruchterman-Reingold, as networkx' spring_layout(k=2, iterations=50, seed=42) in spirit; positions in [-1, 1]. */
    static Map<String, double[]> springLayout(List<String> ids, List<String[]> edges) {
        Map<String, double[]> pos = new LinkedHashMap<>();
        int n = ids.size();
        Random r = new Random(42);
        for (String id : ids) pos.put(id, new double[]{r.nextDouble(), r.nextDouble()});
        if (n == 1) {
            pos.put(ids.get(0), new double[]{0, 0});
            return pos;
        }
        if (n >= 500) {  // circular, as the Python edition above 500 nodes
            for (int i = 0; i < n; i++) pos.put(ids.get(i), new double[]{Math.cos(2 * Math.PI * i / n), Math.sin(2 * Math.PI * i / n)});
            return pos;
        }
        double k = 2.0, t = 0.1, dt = t / 51;
        for (int it = 0; it < 50; it++) {
            Map<String, double[]> disp = new LinkedHashMap<>();
            for (String id : ids) disp.put(id, new double[2]);
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (i == j) continue;
                    double[] a = pos.get(ids.get(i)), b = pos.get(ids.get(j));
                    double dx = a[0] - b[0], dy = a[1] - b[1], d = Math.max(Math.hypot(dx, dy), 0.01);
                    double force = k * k / d;
                    disp.get(ids.get(i))[0] += dx / d * force;
                    disp.get(ids.get(i))[1] += dy / d * force;
                }
            }
            for (String[] e : edges) {
                double[] a = pos.get(e[0]), b = pos.get(e[1]);
                double dx = a[0] - b[0], dy = a[1] - b[1], d = Math.max(Math.hypot(dx, dy), 0.01), force = d * d / k;
                disp.get(e[0])[0] -= dx / d * force;
                disp.get(e[0])[1] -= dy / d * force;
                disp.get(e[1])[0] += dx / d * force;
                disp.get(e[1])[1] += dy / d * force;
            }
            for (String id : ids) {
                double[] d = disp.get(id), p = pos.get(id);
                double len = Math.max(Math.hypot(d[0], d[1]), 0.01);
                p[0] += d[0] / len * Math.min(len, t);
                p[1] += d[1] / len * Math.min(len, t);
            }
            t -= dt;
        }
        // rescale to [-1, 1] around the centre
        double cx = 0, cy = 0;
        for (double[] p : pos.values()) { cx += p[0] / n; cy += p[1] / n; }
        double lim = 0;
        for (double[] p : pos.values()) { p[0] -= cx; p[1] -= cy; lim = Math.max(lim, Math.max(Math.abs(p[0]), Math.abs(p[1]))); }
        if (lim > 0) for (double[] p : pos.values()) { p[0] /= lim; p[1] /= lim; }
        return pos;
    }

    static final Map<String, String> TIMELINE_COLORS = new LinkedHashMap<>();
    static {
        TIMELINE_COLORS.put("ALLOC", "#22c55e");
        TIMELINE_COLORS.put("TRANSFER_HOST_TO_DEVICE_ONCE", "#3b82f6");
        TIMELINE_COLORS.put("TRANSFER_HOST_TO_DEVICE_ALWAYS", "#1d4ed8");
        TIMELINE_COLORS.put("TRANSFER_DEVICE_TO_HOST_ALWAYS", "#8b5cf6");
        TIMELINE_COLORS.put("DEALLOC", "#ef4444");
        TIMELINE_COLORS.put("ON_DEVICE", "#f97316");
        TIMELINE_COLORS.put("ON_DEVICE_BUFFER", "#fb923c");
    }

    record TimelinePoint(String graph, String op, String object, long size, int index, String status) {}

    /** Every memory operation on every object, across task-graph executions. */
    public static ObjectNode memoryTimeline(TornadoViz v) {
        List<TimelinePoint> points = new ArrayList<>();
        List<Object[]> boundaries = new ArrayList<>();  // id, start, end
        int index = 0;
        for (TornadoViz.TaskGraph g : v.taskGraphs) {
            int start = index;
            for (TornadoViz.Operation op : g.operations) {
                if (TIMELINE_COLORS.containsKey(op.operation)) {
                    for (String ref : op.objects) {
                        String h = TornadoViz.hash(ref);
                        TornadoViz.MemoryObject obj = v.memoryObjects.get(h);
                        String type = obj != null ? TornadoViz.type(obj.objectType) : TornadoViz.type(ref);
                        points.add(new TimelinePoint(g.graphId, op.operation, type + "@" + TornadoViz.head(h, 8), op.size, index, op.status));
                    }
                }
                index++;
            }
            boundaries.add(new Object[]{g.graphId, start, index - 1});
        }
        ObjectNode f = fig();
        if (points.isEmpty()) return f;
        List<TimelinePoint> sorted = new ArrayList<>(points);
        sorted.sort(Comparator.comparing((TimelinePoint p) -> p.object.split("@", -1)[0]).thenComparing(p -> p.object.split("@", -1)[1]));
        List<Object[]> lines = new ArrayList<>();
        boundaries.forEach(b -> lines.add(new Object[]{b[1], b[0]}));
        String note = addVlines(f, lines, "dash", "rgba(255, 255, 255, 0.3)", 16, "top", "task-graph");
        for (Map.Entry<String, String> c : TIMELINE_COLORS.entrySet()) {
            List<TimelinePoint> pts = sorted.stream().filter(p -> p.op.equals(c.getKey())).toList();
            if (pts.isEmpty()) continue;
            long ref = pts.stream().mapToLong(TimelinePoint::size).max().orElse(0);
            if (ref == 0) ref = 1;
            final long sizeRef = ref;
            ObjectNode t = data(f).addObject();
            t.put("type", "scatter").put("mode", "markers").put("name", c.getKey()).put("hoverinfo", "text");
            t.set("x", arr(pts.stream().map(TimelinePoint::index).toList()));
            t.set("y", arr(pts.stream().map(TimelinePoint::object).toList()));
            ObjectNode marker = t.putObject("marker");
            marker.put("color", c.getValue());
            marker.set("size", arr(pts.stream().map(p -> Math.max(10, Math.min(25, 10 + ((double) p.size / sizeRef) * 15))).toList()));
            marker.putObject("line").put("width", 1).put("color", "DarkSlateGrey");
            t.set("text", arr(pts.stream().map(p -> "<b>" + p.op + "</b> in " + p.graph + "<br>Object: " + p.object + "<br>Size: " + grouped(p.size)
                    + " bytes" + (p.status.isEmpty() ? "" : "<br>Status: " + p.status)).toList()));
        }
        ObjectNode l = layout(f);
        ObjectNode t = title(l, withNotes("Memory Objects Lifecycle", java.util.Arrays.asList(note)), 30);
        if (l.path("margin").path("t").asInt(0) >= 130) t.put("y", 0.98);
        ObjectNode xa = l.putObject("xaxis");
        xa.putObject("title").put("text", "TaskGraph Sequence").putObject("font").put("size", 22);
        xa.put("gridcolor", "rgba(128,128,128,0.2)").put("zerolinecolor", "rgba(128,128,128,0.2)").put("showticklabels", true)
                .put("tickmode", "array").put("tickangle", 0);
        xa.set("ticktext", arr(boundaries.stream().map(b -> b[0]).toList()));
        xa.set("tickvals", arr(boundaries.stream().map(b -> ((int) b[1] + (int) b[2]) / 2.0).toList()));
        xa.putObject("tickfont").put("size", 18);
        ObjectNode ya = l.putObject("yaxis");
        ya.putObject("title").put("text", "Memory Objects").putObject("font").put("size", 22);
        ya.put("gridcolor", "rgba(128,128,128,0.2)").put("zerolinecolor", "rgba(128,128,128,0.2)");
        ya.putObject("tickfont").put("size", 18);
        l.put("height", 600).put("showlegend", true);
        l.putObject("font").put("size", 18);
        ObjectNode legend = l.putObject("legend");
        legend.put("yanchor", "top").put("y", 0.99).put("xanchor", "left").put("x", 1.05).put("bgcolor", "rgba(0,0,0,0)");
        legend.putObject("font").put("size", 18);
        l.putObject("hoverlabel").putObject("font").put("size", 18);
        return f;
    }

    /** The life of one object (the first one by default) through the task graphs. */
    public static ObjectNode objectFlow(TornadoViz v, String selected) {
        ObjectNode f = fig();
        if ((selected == null || selected.isEmpty()) && !v.memoryObjects.isEmpty()) selected = v.memoryObjects.keySet().iterator().next();
        TornadoViz.MemoryObject obj = selected == null ? null : v.memoryObjects.get(selected);
        if (obj == null) return f;
        String shortId = TornadoViz.type(obj.objectType) + "@" + TornadoViz.head(obj.objectId, 8);
        List<Object[]> events = new ArrayList<>();  // graph, event, size
        events.add(new Object[]{obj.allocatedInGraph, "Allocated", obj.size});
        for (Object[] t : obj.transferHistory) events.add(new Object[]{t[1], t[0], obj.size});
        if (obj.deallocationOpIndex >= 0) {
            String dealloc = null;
            outer:
            for (TornadoViz.TaskGraph g : v.taskGraphs) {
                for (TornadoViz.Operation op : g.operations) {
                    if (!op.operation.equals("DEALLOC")) continue;
                    for (String ref : op.objects) if (TornadoViz.hash(ref).equals(obj.objectId)) { dealloc = g.graphId; break outer; }
                }
            }
            if (dealloc != null) events.add(new Object[]{dealloc, "Deallocated (" + obj.currentStatus + ")", obj.size});
        }
        Map<String, String> colors = Map.of("Allocated", "#22c55e", "TRANSFER_HOST_TO_DEVICE_ONCE", "#3b82f6",
                "TRANSFER_HOST_TO_DEVICE_ALWAYS", "#1d4ed8", "TRANSFER_DEVICE_TO_HOST_ALWAYS", "#8b5cf6");
        ObjectNode line = data(f).addObject();
        line.put("type", "scatter").put("mode", "lines").put("hoverinfo", "none").put("showlegend", false);
        line.set("x", arr(events.stream().map(e -> e[0]).toList()));
        line.set("y", arr(events.stream().map(e -> 1).toList()));
        line.putObject("line").put("color", "rgba(255,255,255,0.3)").put("width", 3);
        for (Object[] e : events) {
            String event = (String) e[1];
            boolean dealloc = event.startsWith("Deallocated");
            ObjectNode t = data(f).addObject();
            t.put("type", "scatter").put("mode", "markers").put("name", event).put("hoverinfo", "text")
                    .put("text", "<b>" + event + "</b> in " + e[0] + "<br>Size: " + grouped((long) e[2]) + " bytes");
            t.set("x", arr(List.of(e[0])));
            t.set("y", arr(List.of(1)));
            ObjectNode marker = t.putObject("marker");
            marker.put("color", dealloc ? "#ef4444" : colors.getOrDefault(event, "gray")).put("size", 20).put("symbol", dealloc ? "x" : "circle");
            marker.putObject("line").put("width", 2).put("color", "black");
        }
        ObjectNode l = layout(f);
        title(l, "Object Flow: " + shortId, 20);
        LinkedHashSet<Object> unique = new LinkedHashSet<>();
        events.forEach(e -> unique.add(e[0]));
        ObjectNode xa = l.putObject("xaxis");
        xa.putObject("title").put("text", "Task Graph");
        xa.put("showgrid", true).put("gridcolor", "rgba(128,128,128,0.2)").put("tickangle", -45).put("tickmode", "array");
        xa.putObject("tickfont").put("size", 14);
        xa.set("ticktext", arr(new ArrayList<>(unique)));
        xa.set("tickvals", arr(new ArrayList<>(unique)));
        ObjectNode ya = l.putObject("yaxis");
        ya.put("showticklabels", false).put("zeroline", false).put("showgrid", false);
        ya.set("range", arr(List.of(0.5, 1.5)));
        l.put("hovermode", "closest").put("height", 200).put("showlegend", true);
        l.putObject("margin").put("l", 50).put("r", 150).put("t", 80).put("b", 120);
        ObjectNode legend = l.putObject("legend");
        legend.put("yanchor", "top").put("y", 0.99).put("xanchor", "right").put("x", 1.1).put("bgcolor", "rgba(0,0,0,0)");
        legend.putObject("font").put("size", 14);
        l.putObject("font").put("size", 14);
        return f;
    }

    record MemEvent(int index, String graph, String task, String op, long size, String object) {}

    /** Allocated device memory over the operation sequence, with task-graph and task boundaries. */
    public static ObjectNode memoryUsage(TornadoViz v) {
        List<MemEvent> events = new ArrayList<>();
        List<Object[]> graphBounds = new ArrayList<>(), taskBounds = new ArrayList<>();
        int current = 0;
        for (TornadoViz.TaskGraph g : v.taskGraphs) {
            graphBounds.add(new Object[]{current, g.graphId});
            String task = null;
            for (int j = 0; j < g.operations.size(); j++) {
                TornadoViz.Operation op = g.operations.get(j);
                if (op.operation.equals("LAUNCH") && !op.taskName.isEmpty()) {
                    task = op.taskName;
                    taskBounds.add(new Object[]{current + j, op.taskName});
                }
                if (op.operation.equals("ALLOC")) {
                    for (String ref : op.objects) events.add(new MemEvent(current + j, g.graphId, task, "Allocation", op.size, TornadoViz.hash(ref)));
                } else if (op.operation.equals("DEALLOC") && op.status.contains("Freed")) {
                    for (String ref : op.objects) {
                        TornadoViz.MemoryObject o = v.memoryObjects.get(TornadoViz.hash(ref));
                        events.add(new MemEvent(current + j, g.graphId, task, "Deallocation", -(o == null ? 0 : o.size), TornadoViz.hash(ref)));
                    }
                }
            }
            current += g.operations.size();
        }
        ObjectNode f = fig();
        ObjectNode l = layout(f);
        if (events.isEmpty()) {
            l.putObject("title").put("text", "Memory Usage Over Time (No Data)");
            l.putObject("xaxis").putObject("title").put("text", "Operation Sequence");
            l.putObject("yaxis").putObject("title").put("text", "Memory Usage (bytes)");
            return f;
        }
        List<MemEvent> sorted = new ArrayList<>(events);
        sorted.sort(Comparator.comparingInt(MemEvent::index));
        List<Long> cumulative = new ArrayList<>();
        long sum = 0;
        for (MemEvent e : sorted) cumulative.add(sum += e.size);
        ObjectNode usage = data(f).addObject();
        usage.put("type", "scatter").put("mode", "lines").put("name", "Memory Usage").put("fill", "tozeroy").put("fillcolor", "rgba(52, 152, 219, 0.2)");
        usage.set("x", arr(sorted.stream().map(MemEvent::index).toList()));
        usage.set("y", arr(cumulative));
        usage.putObject("line").put("color", "rgba(52, 152, 219, 1)").put("width", 3);
        for (String kind : List.of("Allocation", "Deallocation")) {
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < sorted.size(); i++) if (sorted.get(i).op.equals(kind)) idx.add(i);
            if (idx.isEmpty()) continue;
            boolean alloc = kind.equals("Allocation");
            ObjectNode t = data(f).addObject();
            t.put("type", "scatter").put("mode", "markers").put("name", alloc ? "Allocations" : "Deallocations").put("hoverinfo", "text");
            t.set("x", arr(idx.stream().map(i -> sorted.get(i).index).toList()));
            t.set("y", arr(idx.stream().map(cumulative::get).toList()));
            t.putObject("marker").put("color", alloc ? "green" : "red").put("size", 8).put("symbol", alloc ? "circle" : "x");
            t.set("text", arr(idx.stream().map(i -> {
                MemEvent e = sorted.get(i);
                return (alloc ? "Allocated " : "Deallocated ") + grouped(Math.abs(e.size)) + " bytes<br>Object: " + e.object + "<br>In " + e.graph
                        + (e.task != null && !e.task.isEmpty() ? "<br>Task: " + e.task : "");
            }).toList()));
        }
        List<String> notes = new ArrayList<>();
        notes.add(addVlines(f, graphBounds.subList(Math.min(1, graphBounds.size()), graphBounds.size()), "dash", "rgba(255, 255, 255, 0.3)", 16, "top", "task-graph"));
        notes.add(addVlines(f, taskBounds, "dot", "rgba(255, 255, 255, 0.2)", 14, "bottom", "task"));
        ObjectNode t = title(l, withNotes("Memory Usage Over Time", notes), 20);
        if (l.path("margin").path("t").asInt(0) >= 130) t.put("y", 0.98);
        ObjectNode xa = l.putObject("xaxis");
        xa.put("showticklabels", false).put("showgrid", true).put("gridcolor", "rgba(128,128,128,0.2)").put("zeroline", false);
        l.putObject("yaxis").putObject("title").put("text", "Memory Usage (bytes)").putObject("font").put("size", 16);
        l.put("hovermode", "closest").put("height", 400).put("showlegend", true);
        l.putObject("font").put("size", 14);
        ObjectNode legend = l.putObject("legend");
        legend.put("yanchor", "top").put("y", 0.99).put("xanchor", "right").put("x", 1).put("bgcolor", "rgba(0,0,0,0)");
        legend.putObject("font").put("size", 14);
        return f;
    }

    static ObjectNode pie(String title, int titleSize, List<String> labels, List<Long> values, boolean legend, int fontSize) {
        ObjectNode f = fig();
        ObjectNode t = data(f).addObject();
        t.put("type", "pie").put("hole", 0.4).put("textinfo", "label+percent").put("hoverinfo", "label+value+percent");
        t.set("labels", arr(labels));
        t.set("values", arr(values));
        ObjectNode l = layout(f);
        title(l, title, titleSize);
        l.put("height", 400).put("showlegend", legend);
        if (fontSize > 0) l.putObject("font").put("size", fontSize);
        return f;
    }

    public static ObjectNode persistence(TornadoViz v) {
        Map<String, Long> counts = new LinkedHashMap<>();
        v.memoryObjects.values().forEach(o -> counts.merge(o.currentStatus, 1L, Long::sum));
        if (counts.isEmpty()) {
            ObjectNode f = fig();
            layout(f).put("height", 400).putObject("title").put("text", "Object Persistence Analysis (No Data)");
            return f;
        }
        return pie("Object Persistence Analysis", 20, new ArrayList<>(counts.keySet()), new ArrayList<>(counts.values()), true, 18);
    }

    public static ObjectNode bytecodeDistribution(TornadoViz v) {
        Map<String, Long> counts = new LinkedHashMap<>();
        v.bytecodeDetails.forEach(b -> counts.merge((String) b.get("Operation"), 1L, Long::sum));
        if (counts.isEmpty()) {
            ObjectNode f = fig();
            layout(f).put("height", 400).putObject("title").put("text", "Bytecode Operation Distribution (No Data)");
            return f;
        }
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));  // stable for ties, by first appearance
        return pie("Bytecode Operation Distribution", 18, sorted.stream().map(Map.Entry::getKey).toList(),
                sorted.stream().map(Map.Entry::getValue).toList(), false, 0);
    }

    /** All of TornadoViz's figures, keyed as in the Python edition. */
    public static Map<String, ObjectNode> all(TornadoViz v) {
        Map<String, ObjectNode> out = new LinkedHashMap<>();
        out.put("dependencies", dependencies(v));
        out.put("memory_timeline", memoryTimeline(v));
        out.put("object_flow", objectFlow(v, null));
        out.put("memory_usage", memoryUsage(v));
        out.put("object_persistence", persistence(v));
        out.put("bytecode_distribution", bytecodeDistribution(v));
        return out;
    }
}
