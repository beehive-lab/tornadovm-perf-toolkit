// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.pulse.Charts;
import uk.ac.manchester.tornado.perf.pulse.ProfileData;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The TornadoPulse page: pulse_view and pulse_csv, as in the Python edition. */
final class Pulse {
    private Pulse() {}

    private static final Map<String, Object[]> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object[]> e) { return size() > 8; }
    };

    /** A parsed profile, cached by path and modification time. */
    static synchronized ProfileData profile(Path path) throws IOException {
        long mtime = Files.getLastModifiedTime(path).toMillis();
        Object[] hit = CACHE.get(path.toString());
        if (hit != null && (long) hit[0] == mtime) return (ProfileData) hit[1];
        ProfileData p = ProfileData.fromFile(path);
        CACHE.put(path.toString(), new Object[]{mtime, p});
        return p;
    }

    static Path sessionFile(Api api, String sessionId, String kind) throws IOException {
        Session s = api.store().get(sessionId);
        for (JsonNode a : s.artifacts()) {
            if (Json.text(a, "kind").equals(kind)) return api.store().artifactPath(sessionId, Json.text(a, "path"));
        }
        throw new IllegalArgumentException("Session has no " + kind + " data");
    }

    static String arg(JsonNode args, int i, String fallback) {
        JsonNode n = args.get(i);
        return n == null || n.isNull() || n.asText().isEmpty() ? fallback : n.asText();
    }

    static ObjectNode view(Api api, JsonNode a) throws IOException {
        String unit = arg(a, 2, "ms"), theme = arg(a, 4, "light");
        Path path = a.get(0) != null && !a.get(0).asText("").isEmpty() ? Path.of(a.get(0).asText()) : sessionFile(api, arg(a, 1, ""), "profile");
        ProfileData p = profile(path);
        ObjectNode figs = Json.object();
        Charts.all(p, unit).forEach((k, f) -> figs.set(k, Charts.themed(f, theme)));
        List<String> graphs = p.taskGraphs();
        String graph = graphs.contains(arg(a, 3, "")) ? arg(a, 3, "") : graphs.isEmpty() ? "" : graphs.get(0);
        if (!graph.isEmpty()) figs.set("task_graph", Charts.themed(Charts.taskGraph(p, graph, unit), theme));
        ObjectNode totals = Json.object();
        p.totals().forEach((k, v) -> totals.put(k, k.endsWith("_time") ? ProfileData.convert(v, unit) : v));
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> r : p.copyAnalysis()) {
            Map<String, Object> c = new LinkedHashMap<>();
            r.forEach((k, v) -> { if (!k.equals("Total Time (ns)")) c.put(k, v); });
            c.put("Total Time (" + unit + ")", ProfileData.convert((double) r.get("Total Time (ns)"), unit));
            copy.add(c);
        }
        List<Map<String, Object>> breakdown = new ArrayList<>();
        for (Map<String, Object> r : p.executionBreakdown()) {
            Map<String, Object> c = new LinkedHashMap<>();
            r.forEach((k, v) -> c.put(k, k.endsWith("Time") ? ProfileData.convert((double) v, unit) : v));
            breakdown.add(c);
        }
        List<Map<String, Object>> fw = new ArrayList<>();
        for (Map<String, Object> r : p.firstVsWarm()) {
            Map<String, Object> c = new LinkedHashMap<>(r);
            c.put("first", ProfileData.convert((double) r.get("first"), unit));
            c.put("warm_mean", ProfileData.convert((double) r.get("warm_mean"), unit));
            fw.add(c);
        }
        ObjectNode o = Json.object();
        o.put("path", path.toString()).put("unit", unit);
        o.set("graphs", Json.toArray(graphs));
        o.put("graph", graph);
        o.set("figures", figs);
        o.set("totals", totals);
        o.set("devices", Json.toArray(p.devices()));
        o.set("backends", Json.toArray(p.backends()));
        ObjectNode help = o.putObject("help");
        Charts.HELP.forEach(help::put);
        ObjectNode tables = o.putObject("tables");
        tables.set("copy", records(copy));
        tables.set("breakdown", records(breakdown));
        tables.set("first_vs_warm", records(fw));
        tables.set("summary", records(describe(p.summary())));
        return o;
    }

    /** Rows as JSON records; NaN becomes null (as pandas' to_json does). */
    static ArrayNode records(List<Map<String, Object>> rows) {
        ArrayNode out = Json.array();
        for (Map<String, Object> r : rows) {
            ObjectNode o = out.addObject();
            r.forEach((k, v) -> {
                if (v instanceof Double d && (d.isNaN() || d.isInfinite())) o.putNull(k);
                else o.set(k, Json.MAPPER.valueToTree(v));
            });
        }
        return out;
    }

    /** pandas' DataFrame.describe() of the numeric columns, with the statistic in "index". */
    static List<Map<String, Object>> describe(List<Map<String, Object>> rows) {
        List<String> cols = new ArrayList<>();
        if (!rows.isEmpty()) rows.get(0).forEach((k, v) -> { if (v instanceof Number) cols.add(k); });
        List<Map<String, Object>> out = new ArrayList<>();
        String[] stats = {"count", "mean", "std", "min", "25%", "50%", "75%", "max"};
        for (String stat : stats) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("index", stat);
            for (String c : cols) {
                double[] v = rows.stream().mapToDouble(x -> ((Number) x.get(c)).doubleValue()).sorted().toArray();
                int n = v.length;
                double mean = Arrays.stream(v).average().orElse(Double.NaN);
                double value = switch (stat) {
                    case "count" -> n;
                    case "mean" -> mean;
                    case "std" -> n < 2 ? Double.NaN : Math.sqrt(Arrays.stream(v).map(x -> (x - mean) * (x - mean)).sum() / (n - 1));
                    case "min" -> n == 0 ? Double.NaN : v[0];
                    case "max" -> n == 0 ? Double.NaN : v[n - 1];
                    default -> quantile(v, Integer.parseInt(stat.replace("%", "")) / 100.0);
                };
                r.put(c, value);
            }
            out.add(r);
        }
        return out;
    }

    static double quantile(double[] sorted, double q) {
        if (sorted.length == 0) return Double.NaN;
        double pos = q * (sorted.length - 1);
        int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    }

    static ObjectNode csv(Api api, JsonNode a) throws IOException {
        Path dest = Path.of(arg(a, 1, ""));
        Files.writeString(dest, profile(Path.of(arg(a, 0, ""))).toCsv(), StandardCharsets.UTF_8);
        ObjectNode o = Json.object();
        o.put("path", dest.toString());
        return o;
    }
}
