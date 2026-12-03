// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sweeps: the same application over a list of parameter values (and devices); a port of sweeps.py.
 *
 * <ul>
 * <li><b>Input-size sweep</b>: the app arguments contain {@code {size}}; each size runs on every selected
 * device and the result shows the crossover point: the first size from which an accelerator beats plain
 * Java, and from which the GPU beats the multi-core CPU.</li>
 * <li><b>Parameter sweep</b>: any other placeholder in the app arguments (e.g. {@code {wg}}), a JVM option
 * template ({@code -Dmy.option={value}}), or a run setting (warmup_runs, repetitions). The result shows the
 * best value per device.</li>
 * </ul>
 */
public final class Sweeps {
    private Sweeps() {}

    static final List<String> WHERE = List.of("arg", "jvm", "setting");
    static final List<String> SETTINGS = List.of("warmup_runs", "repetitions");

    /** What a sweep varies, and its values. */
    public record Spec(String parameter, List<String> values, String where, String template) {
        public Spec {
            parameter = parameter == null || parameter.isEmpty() ? "size" : parameter;
            where = where == null || where.isEmpty() ? "arg" : where;
            template = template == null ? "" : template;
            values = values.stream().map(String::strip).filter(v -> !v.isEmpty()).toList();
            if (!WHERE.contains(where)) throw new IllegalArgumentException("where must be one of ('arg', 'jvm', 'setting')");
            if (values.isEmpty()) throw new IllegalArgumentException("A sweep needs at least one value.");
            if (where.equals("jvm") && !template.contains("{value}")) {
                throw new IllegalArgumentException("The JVM option template must contain {value}, e.g. -Dmy.option={value}");
            }
            if (where.equals("setting") && !SETTINGS.contains(template)) {
                throw new IllegalArgumentException("Sweepable settings: " + String.join(", ", SETTINGS));
            }
        }

        /** From the page's or session.json's form: values as a list, or as text ("128, 256" or "128..2048x2"). */
        public static Spec fromJson(JsonNode n) {
            JsonNode v = n.path("values");
            List<String> values = v.isArray() ? new ArrayList<>() : parseValues(v.asText(""));
            if (v.isArray()) v.forEach(x -> values.add(x.isNumber() ? x.asText() : x.asText()));
            return new Spec(n.path("parameter").asText(""), values, n.path("where").asText(""), n.path("template").asText(""));
        }

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("parameter", parameter);
            o.set("values", Json.toArray(values));
            o.put("where", where).put("template", template);
            return o;
        }

        /** The run settings for one value on one target. */
        public RunConfig apply(RunConfig config, String value, Target target) {
            RunConfig cfg = config.copy();
            cfg.sweepValue = value;
            switch (where) {
                case "arg" -> {
                    String token = "{" + parameter + "}";
                    boolean present = false;
                    for (List<String> l : List.of(cfg.appArgs, cfg.baselineArgs, cfg.jvmOptions)) for (String a : l) if (a.contains(token)) present = true;
                    if (!present) throw new IllegalArgumentException("Add " + token + " to the application arguments, e.g. `" + token + " 20`.");
                    cfg.appArgs = replace(cfg.appArgs, token, value);
                    cfg.baselineArgs = replace(cfg.baselineArgs, token, value);
                    cfg.jvmOptions = replace(cfg.jvmOptions, token, value);
                }
                case "jvm" -> {
                    if (!target.backend.equals("java")) {  // TornadoVM options mean nothing to the plain-Java baseline
                        cfg.jvmOptions = new ArrayList<>(cfg.jvmOptions);
                        cfg.jvmOptions.add(template.replace("{value}", value));
                    }
                }
                default -> {
                    int n = Math.max(0, Integer.parseInt(value.strip()));
                    if (template.equals("warmup_runs")) cfg.warmupRuns = n; else cfg.repetitions = n;
                }
            }
            return cfg;
        }
    }

    static List<String> replace(List<String> args, String token, String value) {
        return new ArrayList<>(args.stream().map(a -> a.replace(token, value)).toList());
    }

    /** {@code "128, 256 512"} or {@code "128..2048x2"} (a geometric range). */
    public static List<String> parseValues(String text) {
        text = text.strip();
        Matcher m = Pattern.compile("(\\d+)\\s*\\.\\.\\s*(\\d+)\\s*x\\s*(\\d+)").matcher(text);
        if (m.matches()) {
            long start = Long.parseLong(m.group(1)), stop = Long.parseLong(m.group(2)), factor = Long.parseLong(m.group(3));
            if (factor < 2 || start < 1) throw new IllegalArgumentException("Use a factor of 2 or more and a positive start, e.g. 128..4096x2");
            List<String> out = new ArrayList<>();
            for (long v = start; v <= stop && out.size() < 50; v *= factor) out.add(String.valueOf(v));
            return out;
        }
        List<String> out = new ArrayList<>();
        for (String v : text.split("[,\\s]+")) if (!v.isEmpty()) out.add(v);
        return out;
    }

    /** Numbers first, in numeric order, then the rest by name (as Python's _sort_key). */
    static final Comparator<String> VALUE_ORDER = (a, b) -> {
        Double x = number(a), y = number(b);
        if (x != null && y != null) return x.equals(y) ? a.compareTo(b) : Double.compare(x, y);
        if (x != null) return -1;
        if (y != null) return 1;
        return a.compareTo(b);
    };

    static Double number(String s) {
        try {
            String t = s.strip().toLowerCase(Locale.ROOT);
            if (t.matches("[+-]?(inf|infinity|nan)")) return t.contains("nan") ? Double.NaN : t.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            if (!t.matches("[+-]?(\\d[\\d_]*\\.?[\\d_]*|\\.\\d[\\d_]*)(e[+-]?\\d+)?")) return null;
            return Double.parseDouble(t.replace("_", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The table, crossover points, best values and a summary of a sweep (sweep_result). */
    public static ObjectNode result(Session parent, List<Session> children) {
        JsonNode specJson = parent.config().get("sweep");
        Spec spec = specJson != null && specJson.isObject() ? Spec.fromJson(specJson) : new Spec("?", List.of("?"), "arg", "");
        LinkedHashSet<String> valueSet = new LinkedHashSet<>();
        for (Session c : children) valueSet.add(Json.text(c.config(), "sweep_value"));
        List<String> values = new ArrayList<>(valueSet);
        values.sort(VALUE_ORDER);
        Map<String, JsonNode> targets = new LinkedHashMap<>();
        Map<String, Session> cells = new LinkedHashMap<>();
        for (Session c : children) {
            String key = Json.text(c.target(), "key");
            targets.putIfAbsent(key, c.target());
            cells.put(Json.text(c.config(), "sweep_value") + "\u0000" + key, c);
        }
        List<ObjectNode> rows = new ArrayList<>();
        for (String v : values) {
            ObjectNode row = Json.object();
            row.put("value", v);
            ObjectNode times = row.putObject("times"), cv = row.putObject("cv"), status = row.putObject("status");
            for (String key : targets.keySet()) {
                Session s = cells.get(v + "\u0000" + key);
                Double t = s != null && s.status().equals(Session.COMPLETED) ? s.wallTime() : null;
                if (t == null) times.putNull(key); else times.put(key, t);
                Double c = s == null ? null : s.wallTimeCv();
                if (c == null) cv.putNull(key); else cv.put(key, c);
                status.put(key, s == null ? "missing" : s.status());
            }
            rows.add(row);
        }
        Map<String, String> kinds = new LinkedHashMap<>();
        targets.forEach((k, t) -> kinds.put(k, Json.text(t, "backend").equals("java") ? "java"
                : t.has("device_type") ? t.get("device_type").asText() : "other"));
        List<String> java = keys(kinds, "java", true), accel = keys(kinds, "java", false), gpus = keys(kinds, "gpu", true),
                cpus = keys(kinds, "cpu", true);

        ObjectNode crossover = Json.object();
        for (ObjectNode row : rows) {
            Object[] b = best(row, accel), j = best(row, java);
            if (b[1] == null) row.putNull("best"); else row.put("best", (String) b[1]);
            if (j[0] != null && b[0] != null) row.put("speedup_vs_java", (double) j[0] / (double) b[0]); else row.putNull("speedup_vs_java");
            if (j[0] != null && b[0] != null && (double) b[0] < (double) j[0] && !crossover.has("accelerator_beats_java")) {
                crossover.putObject("accelerator_beats_java").put("value", row.get("value").asText()).put("target", label(targets.get((String) b[1])));
            }
            Object[] g = best(row, gpus), c = best(row, cpus);
            if (g[0] != null && c[0] != null && (double) g[0] < (double) c[0] && !crossover.has("gpu_beats_cpu")) {
                crossover.putObject("gpu_beats_cpu").put("value", row.get("value").asText()).put("target", label(targets.get((String) g[1])));
            }
        }
        ObjectNode bestValue = Json.object();
        for (String key : targets.keySet()) {
            Double bestT = null;
            String bestV = null;
            for (ObjectNode r : rows) {
                double t = r.get("times").path(key).asDouble(0);
                String v = r.get("value").asText();
                if (t == 0) continue;
                if (bestT == null || t < bestT || (t == bestT && v.compareTo(bestV) < 0)) {
                    bestT = t;
                    bestV = v;
                }
            }
            if (bestV != null) bestValue.put(key, bestV);
        }
        List<String> summary = new ArrayList<>();
        String p = spec.parameter();
        if (p.equals("size") || (spec.where().equals("arg") && List.of("size", "n", "length").contains(p.toLowerCase(Locale.ROOT)))) {
            if (crossover.has("accelerator_beats_java")) {
                JsonNode x = crossover.get("accelerator_beats_java");
                summary.add("From " + p + " = " + x.get("value").asText() + ", " + x.get("target").asText() + " is faster than plain Java.");
            } else if (!java.isEmpty() && !accel.isEmpty()) {
                summary.add("No accelerator beats plain Java at any of these sizes; try larger inputs.");
            }
            if (crossover.has("gpu_beats_cpu")) {
                JsonNode x = crossover.get("gpu_beats_cpu");
                summary.add("From " + p + " = " + x.get("value").asText() + ", the GPU (" + x.get("target").asText() + ") beats the multi-core CPU.");
            } else if (!gpus.isEmpty() && !cpus.isEmpty()) {
                summary.add("The multi-core CPU is faster than the GPU at every size tried.");
            }
        } else {
            bestValue.fields().forEachRemaining(e -> summary.add(label(targets.get(e.getKey())) + ": best " + p + " = " + e.getValue().asText() + "."));
        }
        ObjectNode out = Json.object();
        out.set("spec", spec.toJson());
        out.set("values", Json.toArray(values));
        ArrayNode ts = out.putArray("targets");
        targets.forEach((k, t) -> ts.addObject().put("key", k).put("label", t.has("label") ? t.get("label").asText() : k).put("kind", kinds.get(k)));
        ArrayNode rs = out.putArray("rows");
        rows.forEach(rs::add);
        out.set("crossover", crossover);
        out.set("best_value", bestValue);
        out.set("summary", Json.toArray(summary));
        return out;
    }

    static String label(JsonNode target) {
        return target == null || !target.has("label") || target.get("label").isNull() ? null : target.get("label").asText();
    }

    static List<String> keys(Map<String, String> kinds, String kind, boolean equal) {
        return kinds.entrySet().stream().filter(e -> e.getValue().equals(kind) == equal).map(Map.Entry::getKey).toList();
    }

    /** {time, key} of the fastest of {@code keys} in a row (ties: the smaller key), or {null, null}. */
    static Object[] best(ObjectNode row, List<String> keys) {
        Double bt = null;
        String bk = null;
        for (String k : keys) {
            double t = row.get("times").path(k).asDouble(0);
            if (t == 0) continue;
            if (bt == null || t < bt || (t == bt && k.compareTo(bk) < 0)) {
                bt = t;
                bk = k;
            }
        }
        return new Object[]{bt, bk};
    }

    /** Every (value, target) combination of a sweep, one after the other, as children of one session. */
    public static Session start(Runner runner, Environment env, RunConfig config, List<Target> targets, List<String> tools, Spec spec,
                                boolean wait) throws java.io.IOException {
        List<Object[]> plan = new ArrayList<>();
        for (String value : spec.values()) {
            for (Target t : targets) plan.add(new Object[]{spec.apply(config, value, t), t, Runner.usableTools(env, tools, t)});
        }
        Session parent = runner.newSession(config.name + " · " + spec.parameter() + " sweep", "sweep", Session.RUNNING, config, env, tools);
        parent.config().set("sweep", spec.toJson());
        runner.store.save(parent);
        return runner.runGroup(env, parent, plan, wait);
    }
}
