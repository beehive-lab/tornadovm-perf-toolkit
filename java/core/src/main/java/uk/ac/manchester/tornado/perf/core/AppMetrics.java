// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import uk.ac.manchester.tornado.perf.pulse.ProfileData;

/**
 * What happens inside an app run: its own metrics and its TornadoVM executions as steps. Port of appmetrics.py.
 *
 * <p>TornadoVM's profiler writes one entry per task-graph execution, in order. A step is one pass over the app's task
 * graphs: it ends when a graph runs a second time, or where the recipe says a pass starts (for an LLM, one token).
 */
public final class AppMetrics {
    static final String[][] TIME_COLUMNS = {{"time_ns", "TOTAL_TASK_GRAPH_TIME"}, {"kernel_ns", "TOTAL_KERNEL_TIME"},
        {"copy_in_ns", "COPY_IN_TIME"}, {"copy_out_ns", "COPY_OUT_TIME"}, {"dispatch_ns", "TOTAL_DISPATCH_KERNEL_TIME"}};
    static final int MAX_SEQUENCE = 4000;  // steps sent to the UI
    private static final Pattern DECIMAL_COMMA = Pattern.compile(":\\s*(-?\\d+),(\\d+)");

    private AppMetrics() {}

    /** The last JSON object in the file; numbers written with a decimal comma (some locales) are read as decimals. */
    public static JsonNode readMetricsJson(String text) throws JsonProcessingException {
        text = text.strip();
        int start = text.lastIndexOf("\n{");
        String chunk = start >= 0 ? text.substring(start + 1) : text;
        try {
            return Json.MAPPER.readTree(chunk);
        } catch (JsonProcessingException e) {
            return Json.MAPPER.readTree(DECIMAL_COMMA.matcher(chunk).replaceAll(": $1.$2"));
        }
    }

    private static double ms(JsonNode v) {
        return v == null || !v.isNumber() ? 0 : v.asDouble() / 1e6;
    }

    private static ObjectNode row(String metric, JsonNode value, String unit, String detail) {
        ObjectNode r = Json.object();
        r.put("metric", metric).set("value", value == null ? NullNode.getInstance() : value);
        r.put("unit", unit).put("detail", detail);
        return r;
    }

    private static String count(JsonNode data, String key) {
        JsonNode n = data.get(key);
        return n == null || n.isNull() ? "0" : n.asText();
    }

    /** jitLLM's metrics (durations in ns, rates in tokens/s) in the toolkit's words. */
    public static ObjectNode jitllmMetrics(JsonNode data) {
        JsonNode tornado = data.path("tornadovm").isObject() ? data.get("tornadovm") : Json.object();
        ArrayNode rows = Json.array();
        rows.add(row("Prefill", data.get("prompt_eval_rate"), "tok/s",
                count(data, "prompt_eval_count") + " tokens in " + PyFormat.fixed(ms(data.get("prompt_eval_duration")), 0) + " ms"));
        rows.add(row("Decode", data.get("eval_rate"), "tok/s",
                count(data, "eval_count") + " tokens in " + PyFormat.fixed(ms(data.get("eval_duration")), 0) + " ms"));
        rows.add(row("Total", data.get("total_rate"), "tok/s",
                count(data, "total_count") + " tokens in " + PyFormat.fixed(ms(data.get("total_duration")), 0) + " ms"));
        rows.add(row("Model load", Json.MAPPER.getNodeFactory().numberNode(ms(data.get("load_duration"))), "ms", ""));
        String[][] extra = {{"plan_creation_duration", "TornadoVM plan creation"}, {"jit_duration", "TornadoVM JIT"},
            {"read_only_weights_copy_in_duration", "Weights copied to the device"}};
        for (String[] e : extra) {
            if (tornado.has(e[0])) rows.add(row(e[1], Json.MAPPER.getNodeFactory().numberNode(ms(tornado.get(e[0]))), "ms", ""));
        }
        String path = data.path("execution_path").asText("");
        if (path.isEmpty() || data.path("execution_path").isNull()) path = data.path("execution_combination").isNull() ? "" : data.path("execution_combination").asText("");
        ObjectNode out = Json.object();
        out.set("rows", rows);
        out.put("execution_path", path);
        out.set("raw", data);
        return out;
    }

    static final Map<String, java.util.function.Function<JsonNode, ObjectNode>> PARSERS = Map.of("jitllm", AppMetrics::jitllmMetrics);

    private static double get(ProfileData.Execution r, String col) {
        Double v = r.metrics().get(col);
        return v == null || v.isNaN() ? 0 : v;
    }

    /** Group executions into steps and name them. */
    public static ObjectNode stepsAnalysis(List<ProfileData.Execution> records, JsonNode rules, JsonNode dflt) {
        if (dflt == null || !dflt.isObject()) dflt = Json.object();
        String unit = dflt.path("unit").asText("step");
        ObjectNode out = Json.object();
        if (records == null || records.isEmpty()) {
            out.putArray("steps");
            out.putArray("phases");
            out.putArray("graphs");
            out.put("unit", unit);
            return out;
        }
        Set<String> present = new LinkedHashSet<>();
        for (ProfileData.Execution r : records) present.addAll(r.metrics().keySet());
        List<String> compiles = ProfileData.COMPILE_METRICS.stream().filter(present::contains).toList();
        List<ObjectNode> steps = new ArrayList<>();
        String defaultPhase = dflt.path("phase").asText("run");
        List<Object[]> compiledRules = new ArrayList<>();
        if (rules != null) for (JsonNode rule : rules) compiledRules.add(new Object[]{Pattern.compile(rule.path("contains").asText()), rule.path("phase").asText()});

        List<ProfileData.Execution> current = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        Pattern starts = dflt.path("start").asText("").isEmpty() ? null : Pattern.compile(dflt.path("start").asText());
        Runnable close = () -> {
            if (current.isEmpty()) return;
            List<String> names = current.stream().map(ProfileData.Execution::graph).toList();
            String phase = defaultPhase;
            for (Object[] rule : compiledRules) {
                Pattern p = (Pattern) rule[0];
                if (names.stream().anyMatch(n -> p.matcher(n).find())) {
                    phase = (String) rule[1];
                    break;
                }
            }
            ObjectNode step = Json.object();
            step.put("index", steps.size()).put("phase", phase).put("graphs", current.size()).put("first", names.get(0));
            for (String[] c : TIME_COLUMNS) {
                double sum = 0;
                for (ProfileData.Execution r : current) sum += get(r, c[1]);
                step.put(c[0], sum);
            }
            double compile = 0;
            for (ProfileData.Execution r : current) for (String c : compiles) compile += get(r, c);
            step.put("compile_ns", compile);
            steps.add(step);
        };
        for (ProfileData.Execution row : records) {
            String name = row.graph();
            if (seen.contains(name) || (starts != null && !current.isEmpty() && starts.matcher(name).find())) {
                close.run();
                current.clear();
                seen.clear();
            }
            current.add(row);
            seen.add(name);
        }
        close.run();

        double start = 0;
        for (ObjectNode step : steps) {
            step.put("start_ns", start);
            start += step.get("time_ns").asDouble();
        }

        ArrayNode phases = Json.array();
        Set<String> order = new LinkedHashSet<>();
        steps.forEach(s -> order.add(s.get("phase").asText()));
        for (String phase : order) {
            List<ObjectNode> own = steps.stream().filter(s -> s.get("phase").asText().equals(phase)).toList();
            List<Double> times = own.stream().map(s -> s.get("time_ns").asDouble()).toList();
            List<Double> warm = times.size() > 1 ? times.subList(1, times.size()) : times;
            ObjectNode p = phases.addObject();
            p.put("phase", phase).put("steps", own.size()).put("total_ns", sum(times)).put("first_ns", times.get(0))
                    .put("median_ns", median(warm)).put("p90_ns", percentile(warm, 0.9))
                    .put("kernel_ns", sum(own, "kernel_ns")).put("copy_ns", sum(own, "copy_in_ns") + sum(own, "copy_out_ns"))
                    .put("dispatch_ns", sum(own, "dispatch_ns")).put("compile_ns", sum(own, "compile_ns"));
        }

        // task graphs, numbered ones folded together (layer_0 ... layer_31 -> layer_*)
        Map<String, double[]> times = new LinkedHashMap<>();
        Map<String, Integer> executions = new LinkedHashMap<>();
        Map<String, Set<String>> names = new LinkedHashMap<>();
        for (ProfileData.Execution row : records) {
            String family = row.graph().replaceAll("\\d+", "*");
            double[] t = times.computeIfAbsent(family, k -> new double[TIME_COLUMNS.length]);
            executions.merge(family, 1, Integer::sum);
            names.computeIfAbsent(family, k -> new java.util.HashSet<>()).add(row.graph());
            for (int i = 0; i < TIME_COLUMNS.length; i++) t[i] += get(row, TIME_COLUMNS[i][1]);
        }
        double total = 0;
        for (double[] t : times.values()) total += t[0];
        if (total == 0) total = 1;
        List<String> families = new ArrayList<>(times.keySet());
        families.sort((a, b) -> Double.compare(times.get(b)[0], times.get(a)[0]));
        ArrayNode graphs = Json.array();
        for (String f : families) {
            ObjectNode g = graphs.addObject();
            g.put("graph", f).put("executions", executions.get(f));
            double[] t = times.get(f);
            for (int i = 0; i < TIME_COLUMNS.length; i++) g.put(TIME_COLUMNS[i][0], t[i]);
            g.put("instances", names.get(f).size()).put("share", t[0] / total).put("avg_ns", t[0] / executions.get(f));
        }
        ArrayNode stepArr = out.putArray("steps");
        steps.stream().limit(MAX_SEQUENCE).forEach(stepArr::add);
        out.put("step_count", steps.size());
        out.set("phases", phases);
        out.set("graphs", graphs);
        out.put("unit", unit);
        return out;
    }

    private static double sum(List<Double> v) {
        double s = 0;
        for (double x : v) s += x;
        return s;
    }

    private static double sum(List<ObjectNode> steps, String key) {
        double s = 0;
        for (ObjectNode x : steps) s += x.get(key).asDouble();
        return s;
    }

    /** statistics.median */
    static double median(List<Double> v) {
        List<Double> s = new ArrayList<>(v);
        s.sort(Double::compare);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    static double percentile(List<Double> values, double q) {
        if (values.isEmpty()) return 0;
        List<Double> s = new ArrayList<>(values);
        s.sort(Double::compare);
        return s.get(Math.min(s.size() - 1, (int) (q * (s.size() - 1) + 0.5)));
    }

    /** Summary of an app recording: its own metrics and its TornadoVM steps. */
    public static ObjectNode appSummary(Path sessionDir, Session session) throws IOException {
        ObjectNode out = Json.object();
        String appId = session.config().path("app").asText("");
        out.set("app", session.config().has("app") ? session.config().get("app") : NullNode.getInstance());
        out.set("depth", session.config().has("app_depth") ? session.config().get("app_depth") : NullNode.getInstance());
        out.set("values", session.config().path("app_values").isObject() ? session.config().get("app_values") : Json.object());
        Apps.Recipe recipe = Apps.loadRecipes(sessionDir.getParent()).get(appId);
        if (recipe != null) out.put("name", recipe.name());
        JsonNode metricsArt = null, profileArt = null;
        for (JsonNode a : session.artifacts()) {
            if (metricsArt == null && Json.text(a, "tool").equals("app") && Json.text(a, "kind").equals("metrics")) metricsArt = a;
            if (profileArt == null && Json.text(a, "kind").equals("profile")) profileArt = a;
        }
        if (metricsArt != null && recipe != null && PARSERS.containsKey(recipe.metrics())) {
            try {
                byte[] bytes = Files.readAllBytes(sessionDir.resolve(Json.text(metricsArt, "path")));
                out.set("metrics", PARSERS.get(recipe.metrics()).apply(readMetricsJson(new String(bytes, StandardCharsets.UTF_8))));
            } catch (IOException | RuntimeException e) {
                out.putArray("notes").add("Could not read the app's metrics: " + e.getMessage());
            }
        }
        if (profileArt != null) {
            ProfileData profile = ProfileData.fromFile(sessionDir.resolve(Json.text(profileArt, "path")));
            out.set("steps", stepsAnalysis(profile.records, recipe != null ? recipe.steps() : null, recipe != null ? recipe.stepsDefault() : null));
        }
        return out;
    }
}
