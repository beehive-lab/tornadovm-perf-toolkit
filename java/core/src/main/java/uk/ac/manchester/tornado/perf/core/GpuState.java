// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The state of NVIDIA GPUs around a measurement (a port of env/gpu_state.py): performance state, SM clock, power,
 * temperature and the throttle counters, from {@code nvidia-smi -q}. Laptop GPUs in particular run at a fraction of their
 * clock on battery, in a quiet power mode, or hot; kernel times then change by tens of percent with nothing changed in the
 * program. A session records the state just before and after its launches, and how long each throttle reason was active
 * in between; diff says so.
 */
public final class GpuState {
    private GpuState() {}

    /** Throttle ("clocks event") reasons whose counters say the GPU was held back. */
    static final Map<String, String> THROTTLE_COUNTERS = Map.of("SW Power Capping", "sw_power_cap", "SW Thermal Slowdown", "sw_thermal",
            "HW Thermal Slowdown", "hw_thermal", "HW Power Braking", "hw_power_brake");
    public static final Map<String, String> THROTTLE_NAMES = Map.of("sw_power_cap", "power cap", "sw_thermal", "thermal slowdown",
            "hw_thermal", "hardware thermal slowdown", "hw_power_brake", "power brake");
    /** Seconds of a throttle reason in a run that diff mentions. */
    public static final double THROTTLED_S = 0.5;
    static final Pattern LINE = Pattern.compile("^(\\s*)(.+?)\\s*:\\s*(.*?)\\s*$");
    static final Pattern GPU = Pattern.compile("^GPU [0-9A-Fa-f]+:[0-9A-Fa-f:.]+\\s*$");
    static final Pattern NUMBER = Pattern.compile("^(-?\\d+(?:\\.\\d+)?)");

    /** One entry per GPU of {@code nvidia-smi -q -d PERFORMANCE,CLOCK,POWER,TEMPERATURE} (older drivers' names too). */
    public static ArrayNode parse(String text) {
        ArrayNode gpus = Json.array();
        ObjectNode gpu = null;
        String section = "";
        for (String raw : text.split("\\R")) {
            if (GPU.matcher(raw).matches()) {
                gpu = gpus.addObject();
                gpu.put("bus_id", raw.substring(4).strip());
                gpu.putObject("throttle_counters_s");
                section = "";
                continue;
            }
            if (gpu == null || raw.isBlank()) continue;
            Matcher m = LINE.matcher(raw);
            if (!m.matches()) { // a section header
                if (raw.length() - raw.stripLeading().length() <= 4) section = raw.strip();
                continue;
            }
            String key = m.group(2), value = m.group(3);
            Matcher n = NUMBER.matcher(value);
            Double num = n.find() ? Double.valueOf(n.group(1)) : null;
            if (key.equals("Product Name")) gpu.put("name", value);
            else if (key.equals("Performance State")) gpu.put("pstate", value);
            else if (key.equals("SM") && section.equals("Clocks") && num != null) gpu.put("sm_clock_mhz", num);
            else if (key.equals("SM") && section.equals("Max Clocks") && num != null) gpu.put("sm_clock_max_mhz", num);
            else if ((key.equals("Instantaneous Power Draw") || key.equals("Power Draw")) && num != null && !gpu.has("power_w")) gpu.put("power_w", num);
            else if ((key.equals("Current Power Limit") || key.equals("Power Limit") || key.equals("Enforced Power Limit")) && num != null
                    && !gpu.has("power_limit_w")) gpu.put("power_limit_w", num);
            else if (key.equals("GPU Current Temp") && num != null) gpu.put("temperature_c", num);
            else if (section.startsWith("Clocks") && section.contains("Counters") && THROTTLE_COUNTERS.containsKey(key) && num != null) {
                ((ObjectNode) gpu.get("throttle_counters_s")).put(THROTTLE_COUNTERS.get(key), Math.round(num / 1e6 * 1000) / 1000.0);
            } else if ((section.equals("Clocks Event Reasons") || section.equals("Clocks Throttle Reasons")) && value.equals("Active")
                    && !key.equals("Idle")) {
                (gpu.has("active_reasons") ? (ArrayNode) gpu.get("active_reasons") : gpu.putArray("active_reasons")).add(key);
            }
        }
        return gpus;
    }

    /** nvidia-smi: the system property tornado.perf.nvidiaSmi (tests), else the one on PATH. */
    static Optional<Path> smi() {
        String given = System.getProperty("tornado.perf.nvidiaSmi");
        if (given != null) return given.isBlank() ? Optional.empty() : Optional.of(Path.of(given));
        return Command.which("nvidia-smi");
    }

    /** The NVIDIA GPUs' state now, or null without nvidia-smi. */
    public static ArrayNode nvidiaState() {
        Optional<Path> smi = smi();
        if (smi.isEmpty()) return null;
        Command.Result r = Command.run(List.of(smi.get().toString(), "-q", "-d", "PERFORMANCE,CLOCK,POWER,TEMPERATURE"), Duration.ofSeconds(10), null, null);
        return r.ok() ? parse(r.output()) : null;
    }

    /** Seconds each throttle reason was active between two states ({reason: s}, positive only), summed over the GPUs seen both times. */
    public static ObjectNode throttled(JsonNode before, JsonNode after) {
        TreeMap<String, Double> out = new TreeMap<>();
        for (JsonNode b : before) {
            JsonNode a = null;
            for (JsonNode x : after) if (x.path("bus_id").asText().equals(b.path("bus_id").asText())) a = x;
            if (a == null) continue;
            var it = a.path("throttle_counters_s").fields();
            while (it.hasNext()) {
                var f = it.next();
                double delta = f.getValue().asDouble() - b.path("throttle_counters_s").path(f.getKey()).asDouble(f.getValue().asDouble());
                if (delta > 0) out.merge(f.getKey(), delta, Double::sum);
            }
        }
        ObjectNode o = Json.object();
        out.forEach((k, v) -> o.put(k, Math.round(v * 1000) / 1000.0));
        return o;
    }

    public static boolean isNvidia(JsonNode target) {
        String backend = target == null ? "" : target.path("backend").asText("");
        return backend.equals("ptx") || backend.equals("cuda") || (target != null && target.path("vendor").asText("").equals("nvidia"));
    }
}
