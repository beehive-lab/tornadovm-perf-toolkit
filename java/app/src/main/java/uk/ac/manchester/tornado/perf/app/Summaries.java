// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.pulse.ProfileData;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Session summaries of the tools ported so far (the same JSON as the Python adapters). */
final class Summaries {
    private Summaries() {}

    static void register() {
        SessionStore.SUMMARIZERS.putIfAbsent("tornado-profiler", Summaries::tornadoProfiler);
    }

    static JsonNode tornadoProfiler(Path sessionDir, List<JsonNode> artifacts) {
        JsonNode art = artifacts.stream().filter(a -> "profile".equals(Json.text(a, "kind"))).findFirst().orElse(null);
        ObjectNode out = Json.object();
        if (art == null) {
            out.putArray("notes").add("No profiler output was written.");
            return out;
        }
        ProfileData p;
        try {
            p = ProfileData.fromFile(sessionDir.resolve(Json.text(art, "path")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, Double> totals = p.totals();
        ObjectNode metrics = out.putObject("metrics");
        totals.forEach(metrics::put);
        double[] power = p.stats.stream().filter(s -> s.metric().equals(ProfileData.POWER_USAGE_MW)).mapToDouble(ProfileData.Stat::mean).toArray();
        if (power.length > 0) {
            // energy over the time the device works (not the whole task-graph time: its first execution
            // includes the JIT compilation on the CPU)
            double mw = java.util.Arrays.stream(power).average().orElse(0);
            double device = totals.get("kernel_time") + totals.get("copy_in_time") + totals.get("copy_out_time") + totals.get("dispatch_time");
            metrics.put("power_mw", mw).put("device_time", device).put("energy_j", mw / 1000 * device / 1e9);
        }
        out.put("executions", p.records.size());
        long compileExecs = p.records.stream().filter(r -> ProfileData.COMPILE_METRICS.stream()
                .mapToDouble(m -> { Double v = r.metrics().get(m); return v == null || v.isNaN() ? 0 : v; }).sum() > 0).count();
        out.put("compile_executions", compileExecs);
        out.set("task_graphs", Json.toArray(p.taskGraphs()));
        ArrayNode kernels = out.putArray("kernels");
        for (Map<String, Object> k : p.kernels()) {
            kernels.addObject().put("name", (String) k.get("Task")).put("method", (String) k.get("METHOD"))
                    .put("time_ns", (double) k.get("total_kernel_time")).put("device", (String) k.get("DEVICE"));
        }
        ArrayNode fw = out.putArray("first_vs_warm");
        for (Map<String, Object> r : p.firstVsWarm()) {
            ObjectNode o = fw.addObject();
            r.forEach((k, v) -> {
                if (v instanceof Double d) o.put(k, d.isNaN() ? 0 : d);
                else o.set(k, Json.MAPPER.valueToTree(v));
            });
        }
        out.set("devices", Json.toArray(p.devices()));
        out.set("backends", Json.toArray(p.backends()));
        return out;
    }
}
