// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * One session (run, import, comparison, sweep, trace, attach), backed by the JSON of its
 * session.json so that fields this edition does not know yet survive a save.
 */
public final class Session {
    public static final String PENDING = "pending", RUNNING = "running", COMPLETED = "completed", FAILED = "failed",
            CANCELLED = "cancelled", IMPORTED = "imported";

    private final ObjectNode data;

    public Session(ObjectNode data) {
        this.data = data;
        for (String f : List.of("tools", "passes", "artifacts", "children")) if (!data.path(f).isArray()) data.putArray(f);
        for (String f : List.of("target", "config", "environment", "summaries")) if (!data.path(f).isObject()) data.putObject(f);
        for (String f : List.of("kind", "created", "status", "parent", "message", "project", "origin")) {
            if (!data.path(f).isTextual()) data.put(f, f.equals("kind") ? "run" : f.equals("status") ? PENDING : "");
        }
        // the Python edition's field order, so session.json and --json documents read the same; other keys follow
        ObjectNode ordered = Json.object();
        for (String f : FIELDS) if (data.has(f)) ordered.set(f, data.get(f));
        data.fields().forEachRemaining(e -> { if (!ordered.has(e.getKey())) ordered.set(e.getKey(), e.getValue()); });
        data.removeAll();
        data.setAll(ordered);
    }

    static final List<String> FIELDS = List.of("id", "name", "kind", "created", "status", "target", "tools", "config", "environment",
            "passes", "artifacts", "summaries", "children", "parent", "message", "project", "origin");

    public ObjectNode json() { return data; }

    public String id() { return Json.text(data, "id"); }
    public String name() { return Json.text(data, "name"); }
    public String kind() { return Json.text(data, "kind"); }
    public String created() { return Json.text(data, "created"); }
    public String status() { return Json.text(data, "status"); }
    public String parent() { return Json.text(data, "parent"); }
    public String project() { return Json.text(data, "project"); }
    public String origin() { return Json.text(data, "origin"); }
    public String message() { return Json.text(data, "message"); }
    public ObjectNode target() { return (ObjectNode) data.get("target"); }
    public ObjectNode config() { return (ObjectNode) data.get("config"); }
    public ObjectNode summaries() { return (ObjectNode) data.get("summaries"); }
    public ArrayNode artifacts() { return (ArrayNode) data.get("artifacts"); }
    public ArrayNode passes() { return (ArrayNode) data.get("passes"); }
    public List<String> tools() { return Json.strings(data.get("tools")); }
    public List<String> children() { return Json.strings(data.get("children")); }

    public Session status(String s) { data.put("status", s); return this; }
    public Session message(String m) { data.put("message", m); return this; }
    public Session origin(String o) { data.put("origin", o); return this; }
    public Session children(List<String> ids) { data.set("children", Json.toArray(ids)); return this; }

    public void addTool(String tool) {
        if (!tools().contains(tool)) ((ArrayNode) data.get("tools")).add(tool);
    }

    public void addArtifact(String tool, String kind, String path, String label) {
        artifacts().addObject().put("tool", tool).put("kind", kind).put("path", path).put("label", label);
    }

    /** Measured wall times of the reference pass (warm-up launches excluded). */
    public List<Double> wallTimes() {
        List<Double> out = new ArrayList<>();
        for (JsonNode p : passes()) {
            if (p.path("exit_code").asInt(-1) == 0 && p.path("exit_code").isNumber()) {
                JsonNode times = p.get("wall_times");
                if (times != null && times.isArray() && !times.isEmpty()) times.forEach(t -> { if (t.isNumber()) out.add(t.asDouble()); });
                else if (p.path("wall_time_s").isNumber()) out.add(p.get("wall_time_s").asDouble());
                return out;
            }
        }
        return out;
    }

    /** Coefficient of variation of the measured wall times (null for fewer than 2). */
    public Double wallTimeCv() {
        List<Double> t = wallTimes();
        if (t.size() < 2) return null;
        double mean = t.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = t.stream().mapToDouble(x -> (x - mean) * (x - mean)).sum() / (t.size() - 1);
        return mean > 0 ? Math.sqrt(var) / mean : null;
    }

    /** Median wall time of the reference pass, or null. */
    public Double wallTime() {
        List<Double> t = new ArrayList<>(wallTimes());
        if (t.isEmpty()) return null;
        t.sort(Double::compare);
        int n = t.size();
        return n % 2 == 1 ? t.get(n / 2) : (t.get(n / 2 - 1) + t.get(n / 2)) / 2;
    }
}
