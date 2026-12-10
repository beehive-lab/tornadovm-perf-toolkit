// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Joins TornadoVM tasks (Pulse), bytecode tasks (Viz), device kernels (vendor tools) and Java host
 * methods (JFR, async-profiler) into one view per task, as correlation.py.
 */
public final class Correlation {
    public static final List<String> DEVICE_KERNEL_TOOLS = List.of("nsight-systems", "vtune", "rocprofv3");
    public static final List<String> HOST_TOOLS = List.of("jfr", "async-profiler", "vtune", "uprof", "perf");

    private Correlation() {
    }

    /** {@code pkg.Class.method} or {@code Class::method(args)} → {@code method}. */
    public static String simpleName(String method) {
        String m = method == null ? "" : method.replaceFirst("\\(.*$", "");
        if (m.isEmpty()) return "";
        String[] parts = m.split("[.:$]+", -1);
        return parts[parts.length - 1];
    }

    static boolean matches(String kernelName, String method, String task) {
        String low = kernelName.toLowerCase(Locale.ROOT);
        String last = task.substring(task.lastIndexOf('.') + 1);
        for (String c : List.of(simpleName(method), last)) {
            if (c.length() > 2 && Pattern.compile("(^|[^a-z0-9])" + Pattern.quote(c.toLowerCase(Locale.ROOT)) + "([^a-z0-9]|$)").matcher(low).find()) {
                return true;
            }
        }
        return false;
    }

    public static ObjectNode correlate(Session session) {
        ObjectNode summaries = session.summaries();
        JsonNode pulse = summaries.path("tornado-profiler");
        Set<String> vizTasks = new HashSet<>(Json.strings(summaries.path("tornado-bytecodes").path("tasks")));
        List<ObjectNode> device = new ArrayList<>();
        for (String tool : DEVICE_KERNEL_TOOLS) {
            for (JsonNode k : summaries.path(tool).path("kernels")) device.add(((ObjectNode) k.deepCopy()).put("tool", tool));
        }
        List<ObjectNode> host = new ArrayList<>();
        for (String tool : HOST_TOOLS) {
            for (JsonNode m : summaries.path(tool).path("hot_methods")) host.add(((ObjectNode) m.deepCopy()).put("tool", tool));
        }
        Set<Integer> used = new HashSet<>();
        ObjectNode out = Json.object();
        ArrayNode rows = out.putArray("rows");
        JsonNode tasks = pulse.path("kernels");
        for (JsonNode task : tasks) {
            String name = task.path("name").asText();
            String methodFull = task.path("method").asText("");
            List<Integer> matched = new ArrayList<>();
            for (int i = 0; i < device.size(); i++) {
                if (matches(device.get(i).path("name").asText(), methodFull, name)) matched.add(i);
            }
            used.addAll(matched);
            String method = simpleName(methodFull);
            ObjectNode r = rows.addObject();
            r.put("task", name).put("method", methodFull).put("device", task.path("device").asText(""));
            if (task.has("time_ns")) r.set("tornado_kernel_ns", task.get("time_ns")); else r.put("tornado_kernel_ns", 0.0);
            if (vizTasks.isEmpty()) r.putNull("in_bytecode_log"); else r.put("in_bytecode_log", vizTasks.contains(name));
            ArrayNode dk = r.putArray("device_kernels");
            List<JsonNode> times = new ArrayList<>();
            for (int i : matched) {
                dk.add(device.get(i));
                times.add(device.get(i).get("time_ns"));
            }
            r.set("device_kernel_ns", sumOrNull(times));
            List<JsonNode> shares = new ArrayList<>();
            for (ObjectNode h : host) {
                if (!method.isEmpty() && simpleName(h.path("method").asText("")).equals(method)) shares.add(h.get("share"));
            }
            r.set("host_samples_share", sumOrNull(shares));
        }
        ArrayNode unmatched = out.putArray("unmatched_device_kernels");
        for (int i = 0; i < device.size(); i++) if (!used.contains(i)) unmatched.add(device.get(i));
        ArrayNode hot = out.putArray("host_hot_methods");
        for (ObjectNode h : host.subList(0, Math.min(30, host.size()))) hot.add(h);
        out.put("has_device_data", !device.isEmpty()).put("has_tornado_data", !tasks.isEmpty());
        return out;
    }

    /** Python's {@code sum(values) or None}: integers stay integers; zero is None. */
    static JsonNode sumOrNull(List<JsonNode> values) {
        boolean ints = true;
        long l = 0;
        double d = 0;
        for (JsonNode v : values) {
            if (v == null || v.isNull()) continue;
            if (!v.isIntegralNumber()) ints = false;
            l += v.asLong();
            d += v.asDouble();
        }
        if (ints ? l == 0 : d == 0) return Json.object().nullNode();
        return ints ? Json.object().numberNode(l) : Json.object().numberNode(d);
    }
}
